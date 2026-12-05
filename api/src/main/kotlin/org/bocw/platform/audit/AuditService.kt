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
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.RequestIdFilter
import org.bocw.platform.common.Role
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/** Who did it. Normally derived from the security context; background jobs pass [SYSTEM]. */
data class AuditActor(val type: String, val id: UUID?, val role: String?) {
    companion object {
        val SYSTEM = AuditActor("system", null, Role.SYSTEM.wire)

        fun of(p: AuthenticatedPrincipal) = AuditActor(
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
) {
    /** Audit rows commit independently of the caller: an access is recorded even if the caller's transaction rolls back. */
    private val newTx = TransactionTemplate(txManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
    private val readTx = TransactionTemplate(txManager).apply { isReadOnly = true }

    /** Actor, IP and request id are filled from the current request/security context. */
    fun record(action: String, entity: String, entityId: UUID? = null, reason: String? = null, detail: Map<String, String> = emptyMap()) =
        append(currentActor(), action, entity, entityId, reason, detail, currentIp(), RequestIdFilter.current())

    fun recordAs(actor: AuditActor, action: String, entity: String, entityId: UUID? = null, reason: String? = null, detail: Map<String, String> = emptyMap()) =
        append(actor, action, entity, entityId, reason, detail, currentIp(), RequestIdFilter.current())

    private fun append(
        actor: AuditActor, action: String, entity: String, entityId: UUID?, reason: String?,
        detail: Map<String, String>, ip: String?, requestId: String?,
    ) {
        val at = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        newTx.executeWithoutResult {
            jdbc.query("SELECT pg_advisory_xact_lock(?)", org.springframework.jdbc.core.RowCallbackHandler { }, LOCK_KEY)
            val prev = jdbc.query("SELECT row_hash FROM audit_log ORDER BY id DESC LIMIT 1", { rs, _ -> rs.getBytes(1) })
                .firstOrNull() ?: GENESIS
            val detailJson = canonicalDetail(detail)
            val hash = rowHash(prev, at, actor.type, actor.id?.toString(), actor.role, action, entity, entityId?.toString(), reason, ip, requestId, detailJson)
            jdbc.update(
                """INSERT INTO audit_log (at, actor_type, actor_id, actor_role, action, entity, entity_id, reason, ip, request_id, detail, prev_hash, row_hash)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::inet, ?, ?::jsonb, ?, ?)""",
                java.sql.Timestamp.from(at), actor.type, actor.id, actor.role, action, entity, entityId, reason, ip, requestId, detailJson, prev, hash,
            )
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
