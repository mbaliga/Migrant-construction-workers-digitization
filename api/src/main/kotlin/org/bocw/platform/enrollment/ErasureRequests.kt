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
    @field:Schema(description = "Not yet given: `worker`, `field_tech`, or `first_admin` on the family's way. Empty: an admin can finish it, and on the family's way it has to be another admin.") val missing: List<String>,
    @field:Schema(description = "The worker signed in with a code from staff around then, not with their own phone: worth a second look") val workerUsedStaffCode: Boolean,
    @field:Schema(allowableValues = ["worker", "family"], description = "`family`: the worker cannot answer, so the record is hidden, the family has confirmed, and two admins have to approve") val path: String = "worker",
    @field:Schema(description = "Only on the family's way") val family: FamilyYes? = null,
    @field:Schema(description = "Family's way: the caller is the admin who approved first, so somebody else has to finish it") val youApproved: Boolean = false,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FamilyYes(
    @field:Schema(allowableValues = ["died", "cannot_reach"], description = "Why the worker cannot answer") val cannot: String,
    @field:Schema(description = "In full for a field tech, initials for the office") val name: String,
    @field:Schema(allowableValues = ["spouse", "child", "parent", "sibling", "other"]) val relation: String,
    @field:Schema(description = "What the field tech has seen: `family_proof`, `death_certificate`") val papers: List<String>,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FamilyAsk(
    @field:Schema(allowableValues = ["died", "cannot_reach"]) val cannot: String = "",
    @field:Schema(description = "Who of the family said yes") val name: String = "",
    @field:Schema(allowableValues = ["spouse", "child", "parent", "sibling", "other"]) val relation: String = "",
    @field:Schema(description = "`family_proof` always, `death_certificate` too when the worker died") val papers: List<String> = emptyList(),
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class RestoreResponse(
    val workerId: UUID, val sharesPhone: Boolean,
    @field:io.swagger.v3.oas.annotations.media.Schema(description = "True when the number on their card is somebody else's now: look at the card and write the number down again") val numberTaken: Boolean = false,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ErasureAsk(val reason: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class HiddenWorker(
    val workerId: UUID, val name: String, val district: String?, val hiddenAt: Instant, val reason: String?, val hiddenBy: String?,
    @field:Schema(description = "There is an open request to delete it for good") val asked: Boolean = false,
)

/**
 * Deleting a worker's record for good takes three checks, each from its own sign-in and each by a different person: the worker, a field
 * tech, and last an admin (POST /v1/admin/workers/{id}/erase). Anyone of the three may ask. A request runs out after [TTL], so that an old
 * yes is not used for a new question. The database holds the rule as well (V86): no worker's key is destroyed without all three.
 * A worker who cannot answer any more (died, cannot be reached) is replaced by four steps in this order (V87): the record is hidden; somebody
 * of the family says yes and a field tech looks at their papers ([family]); one admin approves ([approve]); a second admin approves, which
 * deletes ([finish]). A missing step leaves the record hidden.
 */
@Service
class ErasureRequests(
    private val jdbc: JdbcTemplate, private val tx: RlsTransactions, private val columns: EncryptedColumns, private val audit: AuditService, private val clock: Clock,
) {
    private class Row(val id: UUID, val worker: UUID, val askedAt: Instant, val expiresAt: Instant, val workerAt: Instant?, val tech: UUID?, val family: Boolean, val firstAdmin: UUID?)

    private fun now(): Timestamp = Timestamp.from(clock.instant())

    /** Inside a transaction. Closes what ran out, then gives the open request. */
    private fun open(worker: UUID, lock: Boolean = true): Row? {
        jdbc.update("UPDATE erase_request SET status = 'cancelled', reason = NULL, family_name_enc = NULL, ended_at = ?, version = version + 1 WHERE worker_id = ? AND status = 'open' AND expires_at <= ?", now(), worker, now())
        return jdbc.query(
            "SELECT id, worker_id, created_at, expires_at, worker_confirmed_at, tech_id, path = 'family', first_admin_id FROM erase_request WHERE worker_id = ? AND status = 'open'" + if (lock) " FOR UPDATE" else "",
            { rs, _ ->
                Row(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(), rs.getTimestamp(5)?.toInstant(), rs.getObject(6, UUID::class.java),
                    rs.getBoolean(7), rs.getObject(8, UUID::class.java))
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
        audit.record("worker.erase_asked", "worker", worker)      // the reason is on the request, and goes with it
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
            if (a.role == Role.FIELD_TECH) differentPeople(worker, a.subject)
            insert(worker, a, why)
        }
        return if (a.role == Role.FIELD_TECH) confirmAsTech(worker) else list().first { it.workerId == worker }
    }

    fun confirmAsTech(worker: UUID): ErasureItem {
        val a = CurrentActor.requirePerm(Perms.CONFIRM_ERASE)
        CurrentActor.require(Role.FIELD_TECH); CurrentActor.requireNotEmulated()
        tx.runAsCurrent {
            val r = open(worker) ?: throw NotFoundException("Nobody has asked for this", "erasure_not_found")
            differentPeople(worker, a.subject)
            jdbc.update("UPDATE erase_request SET tech_id = coalesce(tech_id, ?), tech_confirmed_at = coalesce(tech_confirmed_at, ?), version = version + 1 WHERE id = ?", a.subject, now(), r.id)
        }
        audit.record("worker.erase_confirmed", "worker", worker, detail = mapOf("check" to "field_tech"))
        return list().first { it.workerId == worker }
    }

    /**
     * The worker cannot answer: a field tech has somebody of the family in front of them, has seen their papers, and records their yes. Both
     * checks are given with this one call. Only for a hidden record, and never against a yes the worker has given themselves.
     */
    fun family(worker: UUID, req: FamilyAsk): ErasureItem {
        val a = CurrentActor.requirePerm(Perms.CONFIRM_ERASE)
        CurrentActor.require(Role.FIELD_TECH); CurrentActor.requireNotEmulated()
        val name = req.name.trim(); val papers = req.papers.toSet()
        if (req.cannot !in CANNOT) throw PiiAccess.validation("cannot", "cannot.required")
        if (name.length !in 2..120) throw PiiAccess.validation("name", "name.required")
        if (req.relation !in RELATIONS) throw PiiAccess.validation("relation", "relation.required")
        if (!PAPERS.containsAll(papers) || "family_proof" !in papers || (req.cannot == "died" && "death_certificate" !in papers)) throw PiiAccess.validation("papers", "papers.required")
        tx.runAsCurrent {
            if (!hidden(worker)) throw ConflictException("Hide the record first", "not_hidden")
            open(worker)?.let {
                if (it.family || it.workerAt != null) throw ConflictException("Somebody has asked for this already", "already_asked")
                end(it.id, "cancelled", null)               // it waited for the worker, who will not answer
            }
            differentPeople(worker, a.subject)
            val id = UUID.fromString(Uuid7.generate())
            jdbc.update(
                """INSERT INTO erase_request (id, worker_id, asked_by, asked_by_role, path, cannot, family_name_enc, family_relation, family_papers, family_confirmed_at, tech_id, tech_confirmed_at,
                          expires_at, created_at) VALUES (?, ?, ?, ?, 'family', ?, ?, ?, string_to_array(?, ','), ?, ?, ?, ?, ?)""",
                id, worker, a.subject, a.role.wire, req.cannot, columns.forRow("erase_request", id, worker).enc("family_name_enc", name), req.relation, papers.sorted().joinToString(","),
                now(), a.subject, now(), Timestamp.from(clock.instant().plus(TTL)), now(),
            )
        }
        audit.record("worker.erase_asked", "worker", worker, detail = mapOf("path" to "family", "cannot" to req.cannot))
        audit.record("worker.erase_confirmed", "worker", worker, detail = mapOf("check" to "family_and_field_tech", "relation" to req.relation, "papers" to papers.sorted().joinToString(",")))
        return list().first { it.workerId == worker }
    }

    /** The first of the two admins on the family's way. Deletes nothing: the second one does, with [finish]. */
    fun approve(worker: UUID): ErasureItem {
        val a = CurrentActor.requireStaffPerm(Perms.MANAGE_USERS, Role.SUPER_ADMIN)
        CurrentActor.requireNotEmulated()
        tx.runAsCurrent {
            val r = open(worker) ?: throw NotFoundException("Nobody has asked for this", "erasure_not_found")
            if (!r.family) throw ConflictException("The worker answers for themselves here: finish it when they and a field tech have agreed", "not_family")
            if (r.firstAdmin != null && r.firstAdmin != a.subject) throw ConflictException("Another admin has approved already, so yours is the last one", "approved_already")
            differentPeople(worker, r.tech!!, a.subject)
            jdbc.update("UPDATE erase_request SET first_admin_id = ?, first_admin_at = coalesce(first_admin_at, ?), version = version + 1 WHERE id = ?", a.subject, now(), r.id)
        }
        audit.record("worker.erase_confirmed", "worker", worker, detail = mapOf("check" to "first_admin"))
        return list().first { it.workerId == worker }
    }

    /** Inside a transaction: the record comes back, so what the family said about it is over. */
    fun dropFamily(worker: UUID) { open(worker)?.takeIf { it.family }?.let { end(it.id, "cancelled", null) } }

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
                          EXISTS (SELECT 1 FROM worker_signin_code c WHERE c.worker_id = w.id AND c.used_at > e.created_at - interval '30 days'),
                          e.path = 'family', e.cannot, e.family_name_enc, e.family_relation, array_to_string(e.family_papers, ','), e.first_admin_id
                     FROM erase_request e JOIN worker w ON w.id = e.worker_id WHERE e.status = 'open' AND e.expires_at > ? ORDER BY e.created_at LIMIT 200""",
                { rs, _ ->
                    val worker = rs.getObject(2, UUID::class.java)
                    val id = rs.getObject(1, UUID::class.java)
                    fun plain(table: String, row: UUID, column: String, i: Int) = try { columns.forRow(table, row, worker).dec(column, rs.getBytes(i)).orEmpty() } catch (e: CryptoException) { "" }.let { if (full) it else Masking.name(it) }
                    val byFamily = rs.getBoolean(12); val first = rs.getObject(17, UUID::class.java)
                    val byWorker = rs.getTimestamp(9) != null; val byTech = rs.getTimestamp(10) != null
                    ErasureItem(
                        id, worker, plain("worker", worker, "full_name_enc", 3), rs.getString(4),
                        rs.getString(5).let { if (it == "worker" || it == "field_tech") it else "admin" }, rs.getString(6), rs.getTimestamp(7).toInstant(), rs.getTimestamp(8).toInstant(),
                        byWorker, byTech,
                        if (byFamily) listOfNotNull("first_admin".takeIf { first == null }) else listOfNotNull("worker".takeUnless { byWorker }, "field_tech".takeUnless { byTech }), rs.getBoolean(11),
                        if (byFamily) "family" else "worker",
                        if (byFamily) FamilyYes(rs.getString(13), plain("erase_request", id, "family_name_enc", 14), rs.getString(15), rs.getString(16).split(",")) else null,
                        first != null && first == a.subject,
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
            if (r?.family == true) {
                val first = r.firstAdmin ?: throw ConflictException("Another admin has to approve first", "checks_missing", mapOf("missing" to listOf("first_admin")))
                differentPeople(worker, r.tech!!, first, admin.subject)
                return@runAsCurrent end(r.id, "done", admin.subject)
            }
            val missing = listOfNotNull("worker".takeIf { r?.workerAt == null }, "field_tech".takeIf { r?.tech == null })
            if (missing.isNotEmpty()) throw ConflictException("The worker and a field tech have to agree first", "checks_missing", mapOf("missing" to missing))
            differentPeople(worker, r!!.tech!!, admin.subject)
            end(r.id, "done", admin.subject)
        }
    }

    private fun end(id: UUID, status: String, admin: UUID?) {
        jdbc.update("UPDATE erase_request SET status = ?, admin_id = ?, reason = NULL, family_name_enc = NULL, ended_at = ?, version = version + 1 WHERE id = ?", status, admin, now(), id)
    }

    /** Inside a transaction. A record that is gone or out of reach is not found; one deleted for good is not "hidden". */
    private fun hidden(worker: UUID): Boolean = jdbc.query(
        "SELECT w.deleted_at IS NOT NULL FROM worker w WHERE w.id = ? AND NOT EXISTS (SELECT 1 FROM erase_request e WHERE e.worker_id = w.id AND e.status = 'done')", { rs, _ -> rs.getBoolean(1) }, worker,
    ).firstOrNull() ?: throw NotFoundException("Worker not found", "worker_not_found")

    /**
     * Two checks by one person are one check. The same mobile behind two of them is refused, and so is a member of staff who handed out the
     * code with which the worker signed in to agree. A hidden record has given its mobile back (no index), so that is worked out from the
     * number itself. Runs in the caller's transaction, but looks at staff rows as the system.
     */
    private fun differentPeople(worker: UUID, tech: UUID, vararg admins: UUID) {
        val before = CurrentActor.require()
        val mobile = jdbc.query("SELECT phone_enc FROM worker WHERE id = ?", { rs, _ -> java.util.Optional.ofNullable(rs.getBytes(1)) }, worker).firstOrNull()?.orElse(null)
            ?.let { try { columns.forRow("worker", worker, worker).dec("phone_enc", it) } catch (e: CryptoException) { null } }?.let { columns.blind.phone(it) }
        tx.apply(RlsContext.system())
        val staff = listOf(tech) + admins
        val phones = listOf(jdbc.query("SELECT phone_bidx FROM field_tech WHERE id = ?", { rs, _ -> java.util.Optional.ofNullable(rs.getBytes(1)) }, tech)) +
            admins.map { jdbc.query("SELECT phone_bidx FROM admin_user WHERE id = ?", { rs, _ -> java.util.Optional.ofNullable(rs.getBytes(1)) }, it) }
        val numbers = (phones.mapNotNull { it.firstOrNull()?.orElse(null) } + listOfNotNull(mobile)).map { java.nio.ByteBuffer.wrap(it) }
        val gaveCode = staff.any {
            jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM worker_signin_code c WHERE c.worker_id = ? AND c.created_by = ? AND c.used_at > ?)", Boolean::class.java, worker, it, Timestamp.from(clock.instant().minus(CODE_DAYS)))!!
        }
        tx.apply(RlsContext.of(before))
        if (gaveCode || staff.toSet().size < staff.size || numbers.toSet().size < numbers.size) throw ConflictException("Each check has to come from a different person", "same_person")
    }

    companion object {
        val TTL: Duration = Duration.ofDays(30)
        val CODE_DAYS: Duration = Duration.ofDays(30)
        val CANNOT = setOf("died", "cannot_reach")
        val RELATIONS = setOf("spouse", "child", "parent", "sibling", "other")
        val PAPERS = setOf("death_certificate", "family_proof")
    }
}

@RestController
@Tag(name = "Deleting a record", description = "Hiding can be undone. Deleting for good needs the worker, a field tech and an admin, each from their own sign-in. For a worker who cannot answer: the record is hidden, the family confirms and a field tech checks their papers, then two admins approve.")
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

    @GetMapping("/v1/erasures/hidden")
    @Operation(summary = "Hidden records in the field tech's area (`confirm_erase`), newest first", description = "To find the record when the family comes. Names are in full, because the tech has to compare them with the papers. Audited.")
    fun hiddenForTech(): List<HiddenWorker> = workers.hiddenForTech(200)

    @PostMapping("/v1/workers/{id}/erasure/family")
    @Operation(
        summary = "The worker cannot answer: a field tech records the family's yes and the papers they have seen",
        description = "Only for a hidden record (409 `not_hidden`). `family_proof` is always needed, `death_certificate` when the worker died (422 `papers`). 409 `already_asked`, `same_person`. Two admins have to approve after it.",
    )
    fun family(@PathVariable id: UUID, @RequestBody req: FamilyAsk): ErasureItem = erasure.family(id, req)

    @PostMapping("/v1/admin/workers/{id}/erasure/approve")
    @Operation(
        summary = "The first of two admins approves, on the family's way",
        description = "Deletes nothing. A second admin finishes it with POST /v1/admin/workers/{id}/erase. 409 `approved_already` when another admin was first, `not_family` when the worker answers for themselves, `same_person`.",
    )
    fun approve(@PathVariable id: UUID): ErasureItem = erasure.approve(id)

    @DeleteMapping("/v1/workers/{id}/erasure")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @Operation(summary = "A field tech or an admin says no: the request ends and the record stays")
    fun cancel(@PathVariable id: UUID) = erasure.cancel(id)

    @GetMapping("/v1/admin/workers/hidden")
    @Operation(summary = "Hidden records in the caller's districts (office staff with `hide_worker`), newest first, initials only")
    fun hidden(): List<HiddenWorker> = workers.hidden(200)

    @PostMapping("/v1/admin/workers/{id}/restore")
    @Operation(summary = "Bring a hidden record back (office staff with `hide_worker`)", description = "The worker can sign in again. If somebody else has registered the mobile meanwhile, it becomes a shared number (`shares_phone`): the SMS code alone opens neither record then, and whoever has no PIN and no card number needs a code from staff.")
    fun restore(@PathVariable id: UUID): RestoreResponse = workers.restore(id)
}
