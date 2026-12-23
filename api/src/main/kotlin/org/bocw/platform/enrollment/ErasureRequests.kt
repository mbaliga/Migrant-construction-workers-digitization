package org.bocw.platform.enrollment

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.shared.id.Uuid7
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Whether the signed-in worker's record is about to be deleted for good")
data class MyErasure(
    @field:Schema(description = "False: nobody has asked for it") val open: Boolean,
    @field:Schema(description = "The worker has agreed") val youConfirmed: Boolean = false,
    @field:Schema(description = "A field tech has agreed; the admin comes last") val staffConfirmed: Boolean = false,
    val askedAt: Instant? = null, val expiresAt: Instant? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ErasureItem(
    val id: UUID, val workerId: UUID, @field:Schema(description = "In full for a field tech, initials for the office") val name: String, val district: String?,
    @field:Schema(allowableValues = ["worker", "field_tech", "admin"]) val askedBy: String, val reason: String?, val askedAt: Instant, val expiresAt: Instant,
    val workerConfirmed: Boolean, val techConfirmed: Boolean,
    @field:Schema(description = "Not yet given: `worker`, `field_tech`. Empty: an admin can finish it.") val missing: List<String>,
    @field:Schema(description = "The worker signed in with a code from staff around then, not with their own phone: worth a second look") val workerUsedStaffCode: Boolean,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ErasureAsk(val reason: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class HiddenWorker(val workerId: UUID, val name: String, val district: String?, val hiddenAt: Instant, val reason: String?, val hiddenBy: String?)

/**
 * Deleting a worker's record for good takes three checks, each from its own sign-in and each by a different person: the worker, a field
 * tech, and last an admin (POST /v1/admin/workers/{id}/erase). Anyone of the three may ask. A request runs out after [TTL], so that an old
 * yes is not used for a new question. The database holds the rule as well (V86): no worker's key is destroyed without all three.
 * When the worker cannot give their check there is no way round it: the record can be hidden, not deleted.
 */
@Service
class ErasureRequests(
    private val jdbc: JdbcTemplate, private val tx: RlsTransactions, private val columns: EncryptedColumns, private val audit: AuditService, private val clock: Clock,
) {
    private class Row(val id: UUID, val worker: UUID, val askedAt: Instant, val expiresAt: Instant, val workerAt: Instant?, val tech: UUID?)

    private fun now(): Timestamp = Timestamp.from(clock.instant())

    /** Inside a transaction. Closes what ran out, then gives the open request. */
    private fun open(worker: UUID, lock: Boolean = true): Row? {
        jdbc.update("UPDATE erase_request SET status = 'cancelled', reason = NULL, ended_at = ?, version = version + 1 WHERE worker_id = ? AND status = 'open' AND expires_at <= ?", now(), worker, now())
        return jdbc.query(
            "SELECT id, worker_id, created_at, expires_at, worker_confirmed_at, tech_id FROM erase_request WHERE worker_id = ? AND status = 'open'" + if (lock) " FOR UPDATE" else "",
            { rs, _ ->
                Row(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(), rs.getTimestamp(5)?.toInstant(), rs.getObject(6, UUID::class.java))
            }, worker,
        ).firstOrNull()
    }

    /** Inside a transaction: the worker's record as the caller may see it, not hidden. */
    private fun requireWorker(id: UUID) {
        val hidden = jdbc.query("SELECT deleted_at IS NOT NULL FROM worker WHERE id = ?", { rs, _ -> rs.getBoolean(1) }, id).firstOrNull() ?: throw NotFoundException("Worker not found", "worker_not_found")
        if (hidden) throw ConflictException("The record is hidden: bring it back first, so that the worker can sign in and agree", "worker_hidden")
    }

    private fun insert(worker: UUID, actor: AuthenticatedPrincipal, reason: String?): UUID {
        val id = UUID.fromString(Uuid7.generate())
        jdbc.update(
            "INSERT INTO erase_request (id, worker_id, asked_by, asked_by_role, reason, expires_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, worker, actor.subject, actor.role.wire, reason, Timestamp.from(clock.instant().plus(TTL)), now(),
        )
        audit.record("worker.erase_asked", "worker", worker, reason)
        return id
    }

    // ------------------------------------------------------------------ the worker

    private fun mine(r: Row?) = if (r == null) MyErasure(false) else MyErasure(true, r.workerAt != null, r.tech != null, r.askedAt, r.expiresAt)

    fun mine(): MyErasure = CurrentActor.require(Role.WORKER).let { a -> tx.runAsCurrent { mine(open(a.subject, lock = false)) } }

    /** The worker's own check: agrees to the open request, or asks for it. */
    fun confirmMine(): MyErasure {
        val a = CurrentActor.require(Role.WORKER)
        val out = tx.runAsCurrent {
            requireWorker(a.subject)
            if (open(a.subject) == null) insert(a.subject, a, null)
            jdbc.update("UPDATE erase_request SET worker_confirmed_at = coalesce(worker_confirmed_at, ?), version = version + 1 WHERE worker_id = ? AND status = 'open'", now(), a.subject)
            mine(open(a.subject))
        }
        audit.record("worker.erase_confirmed", "worker", a.subject, detail = mapOf("check" to "worker"))
        return out
    }

    /** The worker keeps the record after all, whoever asked. */
    fun withdrawMine(): MyErasure {
        val a = CurrentActor.require(Role.WORKER)
        tx.runAsCurrent { open(a.subject)?.let { end(it.id, "cancelled", null) } }
        audit.record("worker.erase_withdrawn", "worker", a.subject)
        return MyErasure(false)
    }

    // ------------------------------------------------------------------ staff

    private fun staff(): AuthenticatedPrincipal = CurrentActor.requireNotEmulated().let {
        when (it.role) {
            Role.FIELD_TECH -> CurrentActor.requirePerm(Perms.CONFIRM_ERASE)
            else -> CurrentActor.requireStaffPerm(Perms.MANAGE_USERS, Role.SUPER_ADMIN)
        }
    }

    /** A field tech or an admin asks. A field tech who asks has given the field tech's check with it. */
    fun ask(worker: UUID, reason: String?): ErasureItem {
        val a = staff()
        val why = PiiAccess.requireReason(reason)
        tx.runAsCurrent {
            requireWorker(worker)
            if (open(worker) != null) throw ConflictException("Somebody has asked for this already", "already_asked")
            if (a.role == Role.FIELD_TECH) differentPeople(worker, tech = a.subject, admin = null)
            insert(worker, a, why)
        }
        return if (a.role == Role.FIELD_TECH) confirmAsTech(worker) else list().first { it.workerId == worker }
    }

    fun confirmAsTech(worker: UUID): ErasureItem {
        val a = CurrentActor.requirePerm(Perms.CONFIRM_ERASE)
        CurrentActor.require(Role.FIELD_TECH); CurrentActor.requireNotEmulated()
        tx.runAsCurrent {
            val r = open(worker) ?: throw NotFoundException("Nobody has asked for this", "erasure_not_found")
            differentPeople(worker, tech = a.subject, admin = null)
            jdbc.update("UPDATE erase_request SET tech_id = coalesce(tech_id, ?), tech_confirmed_at = coalesce(tech_confirmed_at, ?), version = version + 1 WHERE id = ?", a.subject, now(), r.id)
        }
        audit.record("worker.erase_confirmed", "worker", worker, detail = mapOf("check" to "field_tech"))
        return list().first { it.workerId == worker }
    }

    fun cancel(worker: UUID) {
        staff()
        tx.runAsCurrent { end((open(worker) ?: throw NotFoundException("Nobody has asked for this", "erasure_not_found")).id, "cancelled", null) }
        audit.record("worker.erase_refused", "worker", worker)
    }

    fun list(): List<ErasureItem> {
        val a = staff()
        val full = a.role == Role.FIELD_TECH
        val out = tx.runAsCurrent {
            jdbc.query(
                """SELECT e.id, e.worker_id, w.full_name_enc, w.present_district, e.asked_by_role, e.reason, e.created_at, e.expires_at, e.worker_confirmed_at, e.tech_confirmed_at,
                          EXISTS (SELECT 1 FROM worker_signin_code c WHERE c.worker_id = w.id AND c.used_at > e.created_at - interval '30 days')
                     FROM erase_request e JOIN worker w ON w.id = e.worker_id WHERE e.status = 'open' AND e.expires_at > ? ORDER BY e.created_at LIMIT 200""",
                { rs, _ ->
                    val worker = rs.getObject(2, UUID::class.java)
                    val name = try { columns.forRow("worker", worker, worker).dec("full_name_enc", rs.getBytes(3)).orEmpty() } catch (e: CryptoException) { "" }
                    val byWorker = rs.getTimestamp(9) != null; val byTech = rs.getTimestamp(10) != null
                    ErasureItem(
                        rs.getObject(1, UUID::class.java), worker, if (full) name else Masking.name(name), rs.getString(4),
                        rs.getString(5).let { if (it == "worker" || it == "field_tech") it else "admin" }, rs.getString(6), rs.getTimestamp(7).toInstant(), rs.getTimestamp(8).toInstant(),
                        byWorker, byTech, listOfNotNull("worker".takeUnless { byWorker }, "field_tech".takeUnless { byTech }), rs.getBoolean(11),
                    )
                }, now(),
            )
        }
        audit.record("worker.erase_list", "worker", null, detail = mapOf("count" to out.size.toString()))
        return out
    }

    // ------------------------------------------------------------------ the admin, last

    /** Ends the request as done, committed before anything is destroyed. A repeat after a failure finds it done and goes on. */
    fun finish(worker: UUID, admin: AuthenticatedPrincipal) {
        tx.runAsCurrent {
            if (jdbc.queryForObject("SELECT count(*) FROM worker WHERE id = ?", Int::class.java, worker) == 0) throw NotFoundException("Worker not found", "worker_not_found")
            if (jdbc.queryForObject("SELECT count(*) FROM erase_request WHERE worker_id = ? AND status = 'done'", Int::class.java, worker)!! > 0) return@runAsCurrent
            val r = open(worker)
            val missing = listOfNotNull("worker".takeIf { r?.workerAt == null }, "field_tech".takeIf { r?.tech == null })
            if (missing.isNotEmpty()) throw ConflictException("The worker and a field tech have to agree first", "checks_missing", mapOf("missing" to missing))
            differentPeople(worker, tech = r!!.tech!!, admin = admin.subject)
            end(r.id, "done", admin.subject)
        }
    }

    private fun end(id: UUID, status: String, admin: UUID?) {
        jdbc.update("UPDATE erase_request SET status = ?, admin_id = ?, reason = NULL, ended_at = ?, version = version + 1 WHERE id = ?", status, admin, now(), id)
    }

    /**
     * Three checks by one person are one check. The same mobile behind two of them is refused, and so is a field tech who handed out the
     * code with which the worker signed in to agree. Runs in the caller's transaction, but looks at staff rows as the system.
     */
    private fun differentPeople(worker: UUID, tech: UUID, admin: UUID?) {
        val before = CurrentActor.require()
        tx.apply(RlsContext.system())
        val same = jdbc.queryForObject(
            """SELECT EXISTS (SELECT 1 FROM field_tech t JOIN worker w ON w.phone_bidx = t.phone_bidx WHERE t.id = ? AND w.id = ?)
                   OR EXISTS (SELECT 1 FROM admin_user a JOIN worker w ON w.phone_bidx = a.phone_bidx WHERE a.id = ?::uuid AND w.id = ?)
                   OR EXISTS (SELECT 1 FROM admin_user a JOIN field_tech t ON t.phone_bidx = a.phone_bidx WHERE a.id = ?::uuid AND t.id = ?)
                   OR EXISTS (SELECT 1 FROM worker_signin_code c WHERE c.worker_id = ? AND c.created_by IN (?, ?::uuid) AND c.used_at > ?)""",
            Boolean::class.java, tech, worker, admin, worker, admin, tech, worker, tech, admin, Timestamp.from(clock.instant().minus(CODE_DAYS)),
        )!!
        tx.apply(RlsContext.of(before))
        if (same) throw ConflictException("Each check has to come from a different person", "same_person")
    }

    companion object {
        val TTL: Duration = Duration.ofDays(30)
        val CODE_DAYS: Duration = Duration.ofDays(30)
    }
}

@RestController
@Tag(name = "Deleting a record", description = "Hiding can be undone. Deleting for good needs the worker, a field tech and an admin, each from their own sign-in.")
@SecurityRequirement(name = "bearerAuth")
class ErasureController(private val erasure: ErasureRequests, private val workers: WorkerService) {
    @GetMapping("/v1/me/erasure")
    @Operation(summary = "The worker: is my record about to be deleted?")
    fun mine(): MyErasure = erasure.mine()

    @PostMapping("/v1/me/erasure")
    @Operation(summary = "The worker: yes, delete my record for good", description = "Agrees to the open request, or makes one. A field tech and an admin still have to agree. Say clearly that it cannot be undone, and ask twice.")
    fun confirmMine(): MyErasure = erasure.confirmMine()

    @DeleteMapping("/v1/me/erasure")
    @Operation(summary = "The worker: keep my record", description = "Ends the request, whoever made it.")
    fun withdrawMine(): MyErasure = erasure.withdrawMine()

    @GetMapping("/v1/erasures")
    @Operation(summary = "Open requests in the caller's districts (field techs with `confirm_erase`, and admins)")
    fun list(): List<ErasureItem> = erasure.list()

    @PostMapping("/v1/workers/{id}/erasure")
    @Operation(
        summary = "Ask for a record to be deleted for good (field tech or admin)",
        description = "Needs a `reason`. A field tech who asks has agreed with it. 409 `already_asked`, `worker_hidden` (bring it back first, so that the worker can sign in and agree), `same_person`.",
    )
    fun ask(@PathVariable id: UUID, @RequestBody req: ErasureAsk): ErasureItem = erasure.ask(id, req.reason)

    @PostMapping("/v1/workers/{id}/erasure/confirm")
    @Operation(summary = "A field tech agrees", description = "404 `erasure_not_found` when nobody has asked, 409 `same_person` for a tech who shares the worker's mobile or gave them their sign-in code.")
    fun confirm(@PathVariable id: UUID): ErasureItem = erasure.confirmAsTech(id)

    @DeleteMapping("/v1/workers/{id}/erasure")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @Operation(summary = "A field tech or an admin says no: the request ends and the record stays")
    fun cancel(@PathVariable id: UUID) = erasure.cancel(id)

    @GetMapping("/v1/admin/workers/hidden")
    @Operation(summary = "Hidden records in the caller's districts (office staff with `hide_worker`), newest first, initials only")
    fun hidden(): List<HiddenWorker> = workers.hidden(200)

    @PostMapping("/v1/admin/workers/{id}/restore")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @Operation(summary = "Bring a hidden record back (office staff with `hide_worker`)", description = "The worker can sign in again. If somebody else has registered the mobile meanwhile, it becomes a shared number.")
    fun restore(@PathVariable id: UUID) = workers.restore(id)
}
