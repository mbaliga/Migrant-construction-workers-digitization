package org.bocw.platform.enrollment

import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.WorkerWrites
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.shared.enums.ConsentMethod
import org.bocw.shared.id.Uuid7
import org.bocw.shared.validation.ValidationIssue.Companion.error
import org.bocw.shared.validation.hasErrors
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * Consent per purpose (enrollment, benefit_tracking, research, voice_assist). A worker becomes `active` only with their OWN `enrollment` and
 * `benefit_tracking` consents (checked here and again by a database trigger, V30). Consent for a dependant under 18 is given by a
 * guardian and recorded explicitly (`given_by = guardian_for_minor` + `dependant_id`); it never counts towards activation.
 */
@Service
class ConsentService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
    private val events: DomainEvents,
    private val family: FamilyService,
    private val withdrawalHooks: org.springframework.beans.factory.ObjectProvider<ConsentWithdrawalHook>,
    private val deletions: org.bocw.platform.capture.storage.ObjectDeletions,
) {
    companion object {
        /** `voice_assist` (V75): worker-scoped speech (free-text clips, spoken questions); optional, never needed for activation. */
        val PURPOSES = setOf("enrollment", "benefit_tracking", "research", "voice_assist")
        val REQUIRED = listOf("enrollment", "benefit_tracking")
        private val LANG = Regex("^[a-z]{2,3}$")
        /** Device clocks drift; a consent time further than this in the future is rejected. */
        private val FUTURE_TOLERANCE: Duration = Duration.ofMinutes(5)
    }

    private val select = "SELECT id, worker_id, purpose, notice_version, language, given_at, method, evidence_key, withdrawn_at, given_by, dependant_id, version FROM consent"

    private fun view(rs: ResultSet) = ConsentView(
        rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant(),
        rs.getString(7), rs.getString(8), rs.getTimestamp(9)?.toInstant(), rs.getString(10), rs.getObject(11, UUID::class.java), rs.getInt(12),
    )

    /** Purposes with an active consent of the worker themselves. Inside a transaction. */
    fun activePurposes(workerId: UUID): List<String> = named.query(
        "SELECT DISTINCT purpose FROM consent WHERE worker_id = :w AND given_by = 'self' AND withdrawn_at IS NULL AND deleted_at IS NULL ORDER BY purpose",
        mapOf("w" to workerId),
    ) { rs, _ -> rs.getString(1) }

    /** Inside a transaction: 422 `consent_required` listing the missing purposes. */
    fun requireForActivation(workerId: UUID) {
        val have = activePurposes(workerId).toSet()
        val missing = REQUIRED.filter { it !in have }
        if (missing.isNotEmpty()) throw consentRequired(missing)
    }

    fun list(workerId: UUID): List<ConsentView> {
        CurrentActor.require()
        val out = tx.runAsCurrent {
            requireWorker(workerId)
            named.query("$select WHERE worker_id = :w AND deleted_at IS NULL ORDER BY given_at, id", mapOf("w" to workerId)) { rs, _ -> view(rs) }
        }
        audit.record("consent.list", "worker", workerId, detail = mapOf("count" to out.size.toString()))
        return out
    }

    private fun requireWorker(id: UUID) {
        if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id), Int::class.java) == 0) throw NotFoundException("Worker not found", "worker_not_found")
    }

    /** @return the consent and whether it was newly recorded (false: the same consent already existed, nothing was written). */
    /** [clientId]: the id chosen offline (sync push create); a server UUIDv7 otherwise. */
    fun give(workerId: UUID, req: ConsentRequest, clientId: UUID? = null): Pair<ConsentView, Boolean> {
        val actor = WorkerWrites.require(allowWorker = true)
        val issues = mutableListOf<org.bocw.shared.validation.ValidationIssue>()
        val purpose = req.purpose
        if (purpose == null || purpose !in PURPOSES) issues += error("purpose", "purpose.invalid", "Purpose must be enrollment, benefit_tracking, research or voice_assist.")
        if (req.noticeVersion.isNullOrBlank() || req.noticeVersion.length > 40) issues += error("notice_version", "notice_version.invalid", "A notice version (up to 40 characters) is required.")
        if (req.language.isNullOrBlank() || !LANG.matches(req.language.trim().lowercase())) issues += error("language", "language.invalid", "Use an ISO 639 code such as te, hi, en.")
        val method = ConsentMethod.fromCode(req.method)
        if (method == null) issues += error("method", "method.invalid", "Method must be thumbprint_on_form, voice_recorded or app_tap.")
        if ((req.evidenceKey?.length ?: 0) > 300) issues += error("evidence_key", "too_long", "Value is too long.")
        val now = Instant.now(clock)
        val givenAt = req.givenAt ?: now
        if (givenAt.isAfter(now.plus(FUTURE_TOLERANCE))) issues += error("given_at", "given_at.future", "Consent time is in the future.")
        if (issues.hasErrors()) throw validationFailed(issues)

        val id = clientId ?: UUID.fromString(Uuid7.generate())
        val language = req.language!!.trim().lowercase()
        val result = tx.runAsCurrent {
            requireWorker(workerId)
            val guardian = req.dependantId != null
            if (guardian) {
                val minor = family.dependantIsMinor(workerId, req.dependantId!!)
                if (minor != true) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "dependant_not_minor", "Guardian consent is only recorded for a dependant known to be under 18",
                    mapOf("errors" to listOf(mapOf("field" to "dependant_id", "code" to "dependant.not_minor"))))
            }
            val existing = named.query(
                "$select WHERE worker_id = :w AND purpose = :p AND notice_version = :n AND withdrawn_at IS NULL AND deleted_at IS NULL AND dependant_id IS NOT DISTINCT FROM :d LIMIT 1",
                MapSqlParameterSource().addValue("w", workerId).addValue("p", purpose).addValue("n", req.noticeVersion!!.trim()).addValue("d", req.dependantId),
            ) { rs, _ -> view(rs) }.firstOrNull()
            if (existing != null) return@runAsCurrent existing to false
            named.update(
                """INSERT INTO consent (id, worker_id, purpose, notice_version, language, given_at, method, evidence_key, given_by, dependant_id, created_by)
                   VALUES (:id, :w, :p, :n, :l, :at, :m, :ev, :by, :d, :actor)""",
                MapSqlParameterSource().addValue("id", id).addValue("w", workerId).addValue("p", purpose).addValue("n", req.noticeVersion!!.trim()).addValue("l", language)
                    .addValue("at", java.sql.Timestamp.from(givenAt)).addValue("m", method!!.code).addValue("ev", req.evidenceKey?.trim()?.ifEmpty { null })
                    .addValue("by", if (guardian) "guardian_for_minor" else "self").addValue("d", req.dependantId).addValue("actor", actor.subject),
            )
            // somebody from the NGO's list has no language yet: the one they said yes in is the one they read, and their SMS come in it
            if (!guardian) named.update("UPDATE worker SET preferred_language = :l WHERE id = :w AND preferred_language IS NULL", mapOf("l" to language, "w" to workerId))
            if (purpose == "benefit_tracking") events.eligibilityRecompute(workerId, "consent.given")      // a yes after a stop starts it again
            named.query("$select WHERE id = :id", mapOf("id" to id)) { rs, _ -> view(rs) }.first() to true
        }
        if (result.second) audit.record("consent.given", "consent", id, detail = mapOf("worker_id" to workerId.toString(), "purpose" to purpose!!, "method" to method!!.code, "given_by" to result.first.givenBy))
        return result
    }

    /**
     * Withdrawal. `research` has no further effect: nothing uses it yet, and the figures count everybody without names, as the privacy page says. `benefit_tracking` withdrawn by the worker's own consent moves an ACTIVE worker back to
     * `draft` (no tracking, no eligibility; a new consent re-activates). `enrollment` cannot be withdrawn: it is the legal basis of the record,
     * the worker asks for erasure instead (409 `withdrawal_not_supported`). Idempotent.
     */
    fun withdraw(workerId: UUID, consentId: UUID): WithdrawResponse {
        WorkerWrites.require(allowWorker = true)
        var changed = false
        val response = tx.runAsCurrent {
            requireWorker(workerId)
            val c = named.query("$select WHERE id = :id AND worker_id = :w AND deleted_at IS NULL FOR UPDATE", mapOf("id" to consentId, "w" to workerId)) { rs, _ -> view(rs) }.firstOrNull()
                ?: throw NotFoundException("Consent not found", "consent_not_found")
            val status = named.queryForObject("SELECT status FROM worker WHERE id = :w", mapOf("w" to workerId), String::class.java)!!
            if (c.withdrawnAt != null) return@runAsCurrent WithdrawResponse(c, status)
            if (c.purpose == "enrollment") throw ConflictException(
                "The enrollment consent cannot be withdrawn; request erasure of the record instead", "withdrawal_not_supported",
            )
            var newStatus = status
            if (c.purpose == "benefit_tracking" && c.givenBy == "self") {
                if (status == "active") {
                    named.update("UPDATE worker SET status = 'draft', version = version + 1 WHERE id = :w", mapOf("w" to workerId))
                    newStatus = "draft"
                }
            }
            // a no is a no to the purpose: a second yes, given to another version of the notice, ends with it
            named.update(
                """UPDATE consent SET withdrawn_at = now(), version = version + 1 WHERE worker_id = :w AND purpose = :p AND given_by = :by AND dependant_id IS NOT DISTINCT FROM :d
                      AND withdrawn_at IS NULL AND deleted_at IS NULL""",
                MapSqlParameterSource().addValue("w", workerId).addValue("p", c.purpose).addValue("by", c.givenBy).addValue("d", c.dependantId),
            )
            // the last active consent for a purpose is gone: modules holding data under that purpose delete it in this transaction, and
            // their stored objects are queued for deletion (retried) with it
            val stillActive = named.queryForObject(
                "SELECT count(*) FROM consent WHERE worker_id = :w AND purpose = :p AND withdrawn_at IS NULL AND deleted_at IS NULL", mapOf("w" to workerId, "p" to c.purpose), Int::class.java,
            )!!
            if (stillActive == 0) {
                val keys = withdrawalHooks.orderedStream().toList().flatMap { it.onWithdrawn(workerId, c.purpose) }.filter { it.isNotBlank() }.distinct()
                if (keys.isNotEmpty()) deletions.enqueue(keys, "consent_withdrawn")
            }
            events.eligibilityRecompute(workerId, "consent.withdrawn")
            changed = true
            WithdrawResponse(named.query("$select WHERE id = :id", mapOf("id" to consentId)) { rs, _ -> view(rs) }.first(), newStatus)
        }
        if (changed) audit.record("consent.withdrawn", "consent", consentId, detail = mapOf("worker_id" to workerId.toString(), "purpose" to response.consent.purpose))
        return response
    }
}

/**
 * A module that keeps worker data only under a consent purpose (e.g. `voice_assist`). [onWithdrawn] runs in the withdrawal transaction, under
 * the caller's RLS context, when the worker has no active consent left for [purpose]; it deletes or clears its rows for that purpose and
 * returns storage object keys to delete (queued with their base and staging relatives).
 */
fun interface ConsentWithdrawalHook {
    fun onWithdrawn(workerId: UUID, purpose: String): List<String>
}
