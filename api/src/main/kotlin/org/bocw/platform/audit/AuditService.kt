package org.bocw.platform.audit

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import java.net.InetAddress
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.RequestIdFilter
import org.bocw.platform.common.Role
import org.bocw.platform.common.WriteDelegation
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * Who did it. Normally derived from the security context; background jobs pass [SYSTEM]. [detail] is merged into the row's
 * `detail` (and therefore into the hash chain): under an emulation token the actor is the REAL admin and detail carries
 * `as_tech` and `emulation_session`.
 */
data class AuditActor(val type: String, val id: UUID?, val role: String?, val detail: Map<String, String> = emptyMap()) {
    companion object {
        val SYSTEM = AuditActor("system", null, Role.SYSTEM.wire)

        fun of(p: AuthenticatedPrincipal): AuditActor {
            p.impersonator?.let { admin ->
                return AuditActor(
                    type = "admin",
                    id = admin.subject,
                    role = admin.role.wire,
                    detail = mapOf("as_tech" to p.subject.toString(), "emulation_session" to p.emulationSessionId.toString()),
                )
            }
            return AuditActor(
                type = when (p.role) {
                    Role.WORKER -> "worker"
                    Role.FIELD_TECH -> "field_tech"
                    Role.SYSTEM -> "system"
                    else -> "admin"
                },
                id = p.subject,
                role = p.role.wire,
            )
        }
    }
}

data class AuditVerifyResult(val ok: Boolean, val rowsChecked: Long, val firstBrokenId: Long?, val reason: String?)

/**
 * Append-only audit log with a hash chain: row_hash = SHA-256(prev_hash || canonical(row fields)). The first row's
 * prev_hash is 32 zero bytes. Appends are serialised with a transaction-scoped advisory lock so the chain order equals
 * the id order. `detail` must hold non-personal metadata only (string values).
 */
@Service
class AuditService(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
    private val clock: Clock,
    /** Rows per commit; 1 = the original one-commit-per-row behaviour (kept switchable to reproduce docs/LOADTEST.md "before"). */
    @org.springframework.beans.factory.annotation.Value("\${bocw.audit.max-batch:200}") private val maxBatch: Int = 200,
) {
    /** Audit rows commit independently of the caller: an access is recorded even if the caller's transaction rolls back. */
    private val newTx = TransactionTemplate(txManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
    private val readTx = TransactionTemplate(txManager).apply { isReadOnly = true }

    /** Actor, IP and request id are filled from the current request/security context. */
    fun record(action: String, entity: String, entityId: UUID? = null, reason: String? = null, detail: Map<String, String> = emptyMap()) =
        append(currentActor(), action, entity, entityId, reason, detail, currentIp(), RequestIdFilter.current())

    fun recordAs(actor: AuditActor, action: String, entity: String, entityId: UUID? = null, reason: String? = null, detail: Map<String, String> = emptyMap()) =
        append(actor, action, entity, entityId, reason, detail, currentIp(), RequestIdFilter.current())

    /** One audit row waiting for its batch. Context (actor, ip, request id) is captured on the caller's thread. */
    private class Pending(
        val at: Instant, val actor: AuditActor, val action: String, val entity: String, val entityId: UUID?, val reason: String?,
        val ip: String?, val requestId: String?, val detailJson: String,
    ) {
        val done = CompletableFuture<Unit>()
    }

    private val held = ThreadLocal<MutableList<Pending>?>()

    /**
     * For a piece of work that is done completely or not at all ([block] is one transaction): its rows are written when it is done, and not at
     * all when it is undone. Otherwise the log would name records that never came to be. Reads are never held back; they are written before anything is shown.
     */
    fun <T> whenItHolds(block: () -> T): T {
        if (held.get() != null) return block()
        val rows = ArrayList<Pending>()
        held.set(rows)
        val result = try { block() } finally { held.remove() }
        rows.forEach(::write)
        return result
    }

    private val queue = ConcurrentLinkedQueue<Pending>()
    private val flushLock = ReentrantLock()

    /**
     * Group commit. Every append must be durable before the caller continues, but the chain is serialised by one advisory lock, so
     * one commit (fsync) per row capped the whole platform at a few hundred audited requests per second (see docs/LOADTEST.md).
     * Callers now enqueue their row and whoever gets [flushLock] first writes everything queued so far in ONE transaction (one lock
     * acquisition, one chain read, one commit); the others wait for their row's future. Semantics are unchanged: the call returns
     * only after its row committed, rows still commit independently of the caller's transaction, chain order equals id order, and a
     * failed batch fails every caller in it.
     */
    private fun append(
        actor: AuditActor, action: String, entity: String, entityId: UUID?, reason: String?,
        detail: Map<String, String>, ip: String?, requestId: String?,
    ) {
        // the actor's own detail (emulation ids) and an active write delegation cannot be overridden by the caller's detail
        val merged = detail + (WriteDelegation.current()?.let { mapOf("via" to it) } ?: emptyMap()) + actor.detail
        val p = Pending(Instant.now(clock).truncatedTo(ChronoUnit.MICROS), actor, action, entity, entityId, reason, ip, requestId, canonicalDetail(merged))
        held.get()?.let { it.add(p); return }
        write(p)
    }

    private fun write(p: Pending) {
        queue.add(p)
        while (!p.done.isDone) {
            if (flushLock.tryLock()) {
                try {
                    flushBatch()
                } finally {
                    flushLock.unlock()
                }
            } else {
                try {
                    p.done.get(2, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // the current leader is still committing: try to lead the next batch (or find our row done)
                } catch (_: ExecutionException) {
                    break
                }
            }
        }
        try {
            p.done.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun flushBatch() {
        val batch = ArrayList<Pending>()
        while (batch.size < maxBatch) batch.add(queue.poll() ?: break)
        if (batch.isEmpty()) return
        try {
            newTx.executeWithoutResult {
                jdbc.query("SELECT pg_advisory_xact_lock(?)", org.springframework.jdbc.core.RowCallbackHandler { }, LOCK_KEY)
                val initial = jdbc.query("SELECT row_hash FROM audit_log ORDER BY id DESC LIMIT 1", { rs, _ -> rs.getBytes(1) }).firstOrNull() ?: GENESIS
                val prevs = ArrayList<ByteArray>(batch.size)
                val hashes = ArrayList<ByteArray>(batch.size)
                var prev = initial
                for (p in batch) {
                    prevs += prev
                    prev = rowHash(prev, p.at, p.actor.type, p.actor.id?.toString(), p.actor.role, p.action, p.entity, p.entityId?.toString(), p.reason, p.ip, p.requestId, p.detailJson)
                    hashes += prev
                }
                jdbc.batchUpdate(
                    """INSERT INTO audit_log (at, actor_type, actor_id, actor_role, action, entity, entity_id, reason, ip, request_id, detail, prev_hash, row_hash)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::inet, ?, ?::jsonb, ?, ?)""",
                    batch.indices.toList(), maxBatch,
                ) { ps, i ->
                    val p = batch[i]
                    ps.setTimestamp(1, java.sql.Timestamp.from(p.at)); ps.setString(2, p.actor.type); ps.setObject(3, p.actor.id); ps.setString(4, p.actor.role)
                    ps.setString(5, p.action); ps.setString(6, p.entity); ps.setObject(7, p.entityId); ps.setString(8, p.reason); ps.setString(9, p.ip)
                    ps.setString(10, p.requestId); ps.setString(11, p.detailJson)
                    ps.setBytes(12, prevs[i]); ps.setBytes(13, hashes[i])
                }
            }
            batch.forEach { it.done.complete(Unit) }
        } catch (e: Throwable) {
            batch.forEach { it.done.completeExceptionally(e) }
        }
    }

    /** Re-computes every row hash in id order and checks the prev_hash links. */
    fun verifyChain(): AuditVerifyResult = readTx.execute {
        var prev = GENESIS
        var count = 0L
        var broken: Long? = null
        var reason: String? = null
        jdbc.query(
            { c -> c.prepareStatement(
                """SELECT id, at, actor_type, actor_id, actor_role, action, entity, entity_id, reason, host(ip), request_id, detail::text, prev_hash, row_hash
                   FROM audit_log ORDER BY id""",
            ).also { it.fetchSize = 1000 } },
        ) { rs ->
            if (broken != null) return@query
            count++
            val id = rs.getLong(1)
            val at = rs.getTimestamp(2).toInstant()
            val storedPrev = rs.getBytes(13)
            val storedHash = rs.getBytes(14)
            val detail = rs.getString(12)?.let { canonicalDetail(parseDetail(it)) } ?: "{}"
            val ip = rs.getString(10)?.let(::normaliseIp)
            when {
                storedPrev == null || !MessageDigest.isEqual(storedPrev, prev) -> { broken = id; reason = "prev_hash does not match the preceding row" }
                else -> {
                    val expected = rowHash(prev, at, rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getString(8), rs.getString(9), ip, rs.getString(11), detail)
                    if (storedHash == null || !MessageDigest.isEqual(storedHash, expected)) { broken = id; reason = "row_hash does not match the row contents" }
                }
            }
            prev = storedHash ?: ByteArray(0)
        }
        AuditVerifyResult(broken == null, count, broken, reason)
    }!!

    // ---- context ----

    private fun currentActor(): AuditActor {
        val p = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
        return p?.let(AuditActor::of) ?: AuditActor.SYSTEM
    }

    private fun currentIp(): String? {
        val raw = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.remoteAddr
        return raw?.let(::normaliseIp)
    }

    companion object {
        /** Arbitrary constant for pg_advisory_xact_lock; serialises all audit appends cluster-wide. */
        const val LOCK_KEY = 7_450_001L
        val GENESIS = ByteArray(32)

        private val mapper = ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)

        /** Literal IPs only (no DNS lookups); canonical text form, or null when [raw] is not an IP literal. */
        fun normaliseIp(raw: String): String? {
            val s = raw.substringBefore('%')
            if (s.isEmpty() || !s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == '.' || it == ':' }) return null
            return runCatching { InetAddress.getByName(s).hostAddress }.getOrNull()
        }

        fun canonicalDetail(detail: Map<String, String>): String = mapper.writeValueAsString(TreeMap(detail))

        @Suppress("UNCHECKED_CAST")
        private fun parseDetail(json: String): Map<String, String> =
            (mapper.readValue(json, Map::class.java) as Map<String, Any?>).mapValues { it.value.toString() }

        /** Length-prefixed fields so no field value can shift into another. */
        fun rowHash(prev: ByteArray, at: Instant, vararg fields: String?): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(prev)
            val sb = StringBuilder()
            sb.append(at.epochSecond).append('.').append(at.nano / 1000).append('|')
            for (f in fields) if (f == null) sb.append("~|") else sb.append(f.length).append(':').append(f).append('|')
            md.update(sb.toString().toByteArray(Charsets.UTF_8))
            return md.digest()
        }
    }
}
