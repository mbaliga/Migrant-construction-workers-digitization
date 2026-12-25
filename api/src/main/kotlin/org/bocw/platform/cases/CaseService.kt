/** The case of one worker as staff work it: the person, the family, the nominee, a death, and which benefits can be asked for. */
package org.bocw.platform.cases

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.claims.ClaimService
import org.bocw.platform.claims.ClaimStateMachine
import org.bocw.platform.claims.ClaimView
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.common.WriteDelegation
import org.bocw.platform.eligibility.SchemesService
import org.bocw.platform.enrollment.Biz
import org.bocw.platform.enrollment.ConsentService
import org.bocw.platform.enrollment.DependantRequest
import org.bocw.platform.enrollment.DependantView
import org.bocw.platform.enrollment.DomainEvents
import org.bocw.platform.enrollment.FamilyService
import org.bocw.platform.enrollment.NomineeRequest
import org.bocw.platform.enrollment.NomineesReplaceRequest
import org.bocw.platform.enrollment.PiiAccess
import org.bocw.platform.enrollment.WorkerService
import org.bocw.platform.identity.TokenService
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CaseRelative(
    val id: UUID, val name: String, val relation: String, val age: Int?, val gender: String?, val isStudent: Boolean?, val schoolClass: String?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CaseNominee(val id: UUID, val name: String, val relation: String, val age: Int?, val guardianName: String?, val sharePercent: java.math.BigDecimal)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CaseBenefit(
    val schemeCode: String, val name: String,
    @field:Schema(description = "active | unlocks_on | claim_in_progress | renewal_due | not_eligible | claimed") val stateChip: String,
    @field:Schema(description = "Plain English explanation") val reason: String, val reasonCode: String?, val unlocksOn: LocalDate?,
    @field:Schema(description = "Who a claim can be started for right now: `worker` or `nominee`; null when none can", allowableValues = ["worker", "nominee"]) val claimFor: String?,
    @field:Schema(description = "With `claim_for` nominee: those who have no claim for it yet") val claimNominees: List<UUID>? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerCase(
    val workerId: UUID, @field:Schema(description = "false when names are shown in full") val masked: Boolean, val name: String,
    @field:Schema(description = "draft | active | lapsed | deceased") val status: String, val gender: String?, val age: Int?,
    @field:Schema(description = "The date of birth is written down, so the age follows from it") val birthDateKnown: Boolean, val diedOn: LocalDate?,
    @field:Schema(description = "The worker took back the yes to being told what they can get") val stopped: Boolean,
    @field:Schema(description = "The worker said yes to it and the yes stands") val tracked: Boolean,
    val family: List<CaseRelative>, val nominees: List<CaseNominee>, val benefits: List<CaseBenefit>, val claims: List<ClaimView>,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CasePersonRequest(@field:Schema(allowableValues = ["female", "male", "other"]) val gender: String? = null, val age: Int? = null,
    @field:Schema(description = "When it is written wrongly: the whole name, as it should be") val name: String? = null)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CasePhoneRequest(
    @field:Schema(description = "Leave it out when the worker has no mobile any more") val phone: String? = null,
    @field:Schema(description = "Somebody else uses this mobile too. Both then sign in with the last digits of their card, or their PIN, after the code by SMS") val shared: Boolean = false,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CaseDistrictRequest(val regionId: UUID? = null)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CaseRelativeRequest(
    val name: String? = null, val relation: String? = null, val age: Int? = null, val gender: String? = null, val isStudent: Boolean? = null, val schoolClass: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CaseNomineeRequest(
    val name: String? = null, val relation: String? = null, val age: Int? = null, @field:Schema(description = "Needed when the nominee is under 18") val guardianName: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CaseDeathRequest(val diedOn: LocalDate? = null, @field:Schema(description = "Staff have the death certificate in front of them") val certificateSeen: Boolean = false)

/**
 * What decides which benefits fit is asked by staff, because the NGO's list and a short form don't have it: whether the worker is a woman, how
 * old they are, who is in the family, who the nominee is, and that somebody has died. Office staff write under a named delegation, as themselves.
 */
@Service
class CaseService(
    private val named: NamedParameterJdbcTemplate, private val tx: RlsTransactions, private val audit: AuditService, private val clock: Clock,
    private val workers: WorkerService, private val family: FamilyService, private val consents: org.bocw.platform.enrollment.ConsentService, private val schemes: SchemesService, private val claims: ClaimService,
    private val events: DomainEvents, private val tokens: TokenService, private val eligibility: org.bocw.platform.eligibility.EligibilityRecomputeService,
) {
    private class Person(val status: String, val gender: String?, val birthYear: Int?, val birthDateKnown: Boolean, val diedOn: LocalDate?, val tracked: Boolean, val asked: Boolean) { val stopped get() = asked && !tracked }

    /** Inside a transaction: row security decides whether the caller may see this worker. */
    private fun person(id: UUID, lock: Boolean = false): Person = named.query(
        """SELECT status, gender, birth_year, dob_enc IS NOT NULL, deceased_on, EXISTS (SELECT 1 FROM consent c WHERE c.worker_id = worker.id AND c.purpose = 'benefit_tracking'
                    AND c.given_by = 'self' AND c.withdrawn_at IS NULL AND c.deleted_at IS NULL),
                  EXISTS (SELECT 1 FROM consent c WHERE c.worker_id = worker.id AND c.purpose = 'benefit_tracking' AND c.given_by = 'self' AND c.deleted_at IS NULL)
             FROM worker WHERE id = :id AND deleted_at IS NULL""" + if (lock) " FOR UPDATE" else "", mapOf("id" to id),
    ) { rs, _ -> Person(rs.getString(1), rs.getString(2), (rs.getObject(3) as Number?)?.toInt(), rs.getBoolean(4), rs.getDate(5)?.toLocalDate(), rs.getBoolean(6), rs.getBoolean(7)) }
        .firstOrNull() ?: throw NotFoundException("Worker not found", "worker_not_found")

    fun of(id: UUID, reason: String?): WorkerCase {
        CurrentActor.requireStaffPerm(Perms.WORK_CASES, *STAFF)
        val p = tx.runAsCurrent { person(id) }
        val worker = workers.get(id, reason)
        val today = Biz.todayJava(clock)
        val nominees = family.listNominees(id, reason).nominees
        val nomineeOnly = tx.runAsCurrent {
            named.query("SELECT s.code FROM scheme s JOIN scheme_rule r ON r.scheme_id = s.id AND r.deleted_at IS NULL WHERE s.deleted_at IS NULL GROUP BY s.code HAVING bool_and(r.applies_to = 'nominee')") { rs, _ -> rs.getString(1) }
        }.toSet()
        val dead = p.status == "deceased"
        val asked = claims.list(null, id, 200, 0).items
        val benefits = schemes.forWorker(id, "en", null, reason).body.orEmpty().map { b ->
            val open = b.stateChip == "active" || b.stateChip == "renewal_due" || (b.schemeCode in nomineeOnly && b.stateChip == "claim_in_progress" && b.state == "active")
            val left = nominees.map { it.id }.filter { n -> asked.none { it.schemeCode == b.schemeCode && it.claimantId == n && it.status != "rejected" } }
            CaseBenefit(
                b.schemeCode, ClaimService.plainName(b.name), b.stateChip, b.reason, b.reasonCode, b.unlocksOn,
                claimFor = when { !open -> null; b.schemeCode in nomineeOnly -> "nominee".takeIf { dead && left.isNotEmpty() }; else -> "worker".takeIf { !dead } },
                claimNominees = left.takeIf { open && dead && b.schemeCode in nomineeOnly && it.isNotEmpty() },
            )
        }
        return WorkerCase(
            id, worker.masked, worker.fullName, p.status, p.gender, p.birthYear?.let { today.year - it }, p.birthDateKnown, p.diedOn, p.stopped && !dead, p.tracked && !dead,
            family.listDependants(id, reason).map { relative(it, today) },
            nominees.map { CaseNominee(it.id, it.fullName, it.relation, it.age, it.guardianName, it.sharePercent) },
            benefits, asked,
        )
    }

    private fun relative(d: DependantView, today: LocalDate) = CaseRelative(
        d.id, d.fullName, d.relation, d.dob?.let { java.time.Period.between(it, today).years } ?: d.ageAtCapture?.let { it + java.time.Period.between(d.capturedOn, today).years },
        d.gender, d.isStudent, d.schoolClass,
    )

    fun setPerson(id: UUID, req: CasePersonRequest) = write(id) {
        val name = req.name?.trim()?.ifEmpty { null }
        if (req.gender == null && req.age == null && name == null) throw PiiAccess.validation("gender", "nothing_to_change")
        if (req.gender != null || req.age != null) workers.describe(id, req.gender, req.age)
        if (name != null) workers.rename(id, name)
    }

    /** A new SIM, a lost phone, or no phone any more. Whoever holds the old one is signed out. */
    fun setPhone(id: UUID, req: CasePhoneRequest) = write(id) { workers.setPhone(id, req.phone?.trim()?.ifEmpty { null }, req.shared) }

    /** The worker says no to being told what they can get: the same as their own "stop" in the app. The yes comes back in the app, or with a new form. */
    fun stop(id: UUID) = write(id) {
        if (!tx.runAsCurrent { person(id) }.asked) throw ConflictException("The worker has not been asked yet, so nothing is sent", "never_asked")
        val yes = tx.runAsCurrent {
            named.query("SELECT id FROM consent WHERE worker_id = :w AND purpose = 'benefit_tracking' AND given_by = 'self' AND withdrawn_at IS NULL AND deleted_at IS NULL LIMIT 1", mapOf("w" to id)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
        }
        if (yes != null) consents.withdraw(id, yes)
    }

    /** Not for field techs: they see one district, and nobody takes a record away from another one by themselves. */
    fun setDistrict(id: UUID, req: CaseDistrictRequest) {
        CurrentActor.requireStaffPerm(Perms.WORK_CASES, *(STAFF.toSet() - Role.FIELD_TECH).toTypedArray())
        write(id) { workers.move(id, req.regionId ?: throw PiiAccess.validation("region_id", "region_id.required")) }
    }

    fun addRelative(id: UUID, req: CaseRelativeRequest) = write(id) {
        family.createDependant(id, DependantRequest(fullName = req.name, relation = req.relation, age = req.age, gender = req.gender, isStudent = req.isStudent, schoolClass = req.schoolClass?.trim()?.ifEmpty { null }))
    }

    fun removeRelative(id: UUID, relative: UUID) = write(id) { family.deleteDependant(id, relative, "taken off by staff") }

    /** One nominee for everything, like on the board's form. Once the worker has died it is too late to choose another one. */
    fun setNominee(id: UUID, req: CaseNomineeRequest) = write(id) {
        audit.whenItHolds { tx.runAsCurrent {
            if (person(id, lock = true).status == "deceased" && family.listNominees(id, null as String?).nominees.isNotEmpty()) throw ConflictException("The worker chose a nominee before they died", "nominee_chosen")
            family.replaceNominees(id, NomineesReplaceRequest(
                listOf(NomineeRequest(fullName = req.name, relation = req.relation, age = req.age, guardianName = req.guardianName?.trim()?.ifEmpty { null })),
                family.nomineeSetVersionFor(id),
            ))
        } }
    }

    /** From this day the family can ask for what is theirs. The worker's own sign-ins end, and reminders stop. The date can be put right later. */
    fun died(id: UUID, req: CaseDeathRequest) = write(id) {
        val on = req.diedOn ?: throw PiiAccess.validation("died_on", "died_on.required")
        if (on > Biz.todayJava(clock) || on.year < 1990) throw PiiAccess.validation("died_on", "died_on.invalid")
        if (!req.certificateSeen) throw PiiAccess.validation("certificate_seen", "certificate.required")
        tx.runAsCurrent {
            person(id, lock = true)
            named.update("UPDATE worker SET status = 'deceased', deceased_on = :on, version = version + 1 WHERE id = :id", mapOf("id" to id, "on" to java.sql.Date.valueOf(on)))
            events.eligibilityRecompute(id, "worker.deceased")
            tokens.revokeForSubject("worker", id, "deceased")
        }
        audit.record("worker.deceased", "worker", id, detail = mapOf("certificate_seen" to "true"))
    }

    /** Written down for the wrong worker. A claim that the family has already sent has to be taken back or answered first. */
    fun livesAfterAll(id: UUID) = write(id) {
        tx.runAsCurrent {
            if (person(id, lock = true).status != "deceased") throw ConflictException("No death is written down", "not_deceased")
            claims.dropDraftsOf(id, "nominee")
            val sent = named.queryForObject("SELECT count(*) FROM claim WHERE worker_id = :w AND claimant_type = 'nominee' AND status <> 'rejected' AND deleted_at IS NULL", mapOf("w" to id), Int::class.java)!!
            if (sent > 0) throw ConflictException("The family has a claim at the board", "claim_filed")
            named.update(
                """UPDATE worker SET deceased_on = NULL, version = version + 1, status = CASE
                       WHEN NOT worker_has_required_consents(id) THEN 'draft'
                       WHEN EXISTS (SELECT 1 FROM enrollment e WHERE e.worker_id = worker.id AND e.deleted_at IS NULL AND e.status = 'lapsed')
                            AND NOT EXISTS (SELECT 1 FROM enrollment e WHERE e.worker_id = worker.id AND e.deleted_at IS NULL AND e.status = 'approved') THEN 'lapsed'
                       ELSE 'active' END WHERE id = :id""", mapOf("id" to id),
            )
            events.eligibilityRecompute(id, "worker.not_deceased")
        }
        audit.record("worker.not_deceased", "worker", id)
    }

    /** The answer on the screen that follows is the new one, not the one from before the queue got to it. */
    private fun write(id: UUID, block: () -> Any?) {
        val actor = CurrentActor.requireStaffPerm(Perms.WORK_CASES, *STAFF)
        CurrentActor.requireNotEmulated()
        asWriter(actor, block)
        eligibility.recompute(id)
    }

    private fun asWriter(actor: AuthenticatedPrincipal, block: () -> Any?) {
        if (actor.role == Role.FIELD_TECH || actor.role == Role.SUPER_ADMIN) block() else WriteDelegation.caseWork(block)
    }

    private companion object { val STAFF = arrayOf(Role.FIELD_TECH, Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR) }
}

@RestController
@Tag(name = "Cases", description = "What staff write down about one worker so that the right benefits open: the person, the family, the nominee, and a death. Region scoped; needs `work_cases`.")
@SecurityRequirement(name = "bearerAuth")
class CaseController(private val cases: CaseService) {
    @GetMapping("/v1/workers/{id}/case")
    @Operation(
        summary = "One worker's case (staff)",
        description = "Names in full for a field tech; masked for the office unless `reason` is given and the caller holds `view_pii`. `claim_for` says for whom a claim can be started now (`POST /v1/claims`). Audit logged.",
    )
    fun get(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?): WorkerCase = cases.of(id, reason)

    @PutMapping("/v1/workers/{id}/case/person")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Write down whether the worker is a woman or a man, and their age", description = "Only the fields that are sent change. 409 `birth_date_known` for an age when the date of birth is on record.")
    fun person(@PathVariable id: UUID, @RequestBody req: CasePersonRequest) = cases.setPerson(id, req)

    @PutMapping("/v1/workers/{id}/case/phone")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(
        summary = "The worker's new mobile number, or none any more",
        description = "Ends every sign-in of the worker, so a lost phone is out. 409 `duplicate_phone` when somebody else has this number: send `shared: true` when both use it. Without `phone` the worker signs in with a code from staff.",
    )
    fun phone(@PathVariable id: UUID, @RequestBody req: CasePhoneRequest) = cases.setPhone(id, req)

    @PostMapping("/v1/workers/{id}/case/stop")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "The worker wants no reminders and no list of benefits any more", description = "Withdraws their yes to `benefit_tracking`, as the worker app does. Nothing happens when they have said so already. The yes comes back from the worker: in the app, or with a new form.")
    fun stop(@PathVariable id: UUID) = cases.stop(id)

    @PutMapping("/v1/workers/{id}/case/district")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(
        summary = "The worker is in another district now (office)",
        description = "The record moves: from now on the staff of that district see it, and those of the one before no longer do. Only for an office role that sees both (403 `region_not_permitted`). Audit `worker.move`.",
    )
    fun district(@PathVariable id: UUID, @RequestBody req: CaseDistrictRequest) = cases.setDistrict(id, req)

    @PostMapping("/v1/workers/{id}/case/family")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Add somebody to the family")
    fun add(@PathVariable id: UUID, @RequestBody req: CaseRelativeRequest) = cases.addRelative(id, req)

    @DeleteMapping("/v1/workers/{id}/case/family/{relativeId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Take somebody off the family list")
    fun remove(@PathVariable id: UUID, @PathVariable relativeId: UUID) = cases.removeRelative(id, relativeId)

    @PutMapping("/v1/workers/{id}/case/nominee")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Write down the nominee", description = "Replaces the nominee, who gets the whole amount. After the worker's death only the first one can be written down (409 `nominee_chosen`).")
    fun nominee(@PathVariable id: UUID, @RequestBody req: CaseNomineeRequest) = cases.setNominee(id, req)

    @PutMapping("/v1/workers/{id}/case/death")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Write down that the worker has died, or put the date right", description = "Needs the death certificate (`certificate_seen`). The worker's sign-ins end, reminders stop, and the nominee's benefits open.")
    fun died(@PathVariable id: UUID, @RequestBody req: CaseDeathRequest) = cases.died(id, req)

    @DeleteMapping("/v1/workers/{id}/case/death")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "The death was written down for the wrong worker", description = "Claims for the family that were only started go away; 409 `claim_filed` when one is at the board.")
    fun lives(@PathVariable id: UUID) = cases.livesAfterAll(id)
}
