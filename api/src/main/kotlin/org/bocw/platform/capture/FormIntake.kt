package org.bocw.platform.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.common.WriteDelegation
import org.bocw.platform.enrollment.ConsentRequest
import org.bocw.platform.enrollment.ConsentService
import org.bocw.platform.enrollment.DependantRequest
import org.bocw.platform.enrollment.EnrollmentCreateRequest
import org.bocw.platform.enrollment.EnrollmentService
import org.bocw.platform.enrollment.FamilyService
import org.bocw.platform.enrollment.NomineeRequest
import org.bocw.platform.enrollment.WorkerFields
import org.bocw.platform.enrollment.WorkerService
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * Where a form from the field becomes a worker who can sign in. It goes through the same services as every other write, so the rules on names,
 * phones, ages, consent and who may write where are the same, and all of it happens in one transaction: the worker with their family, consents
 * and enrolment is there completely, or the form is still waiting.
 *
 * A form typed in full is finished as soon as it arrives ([onArrival]). What cannot be finished (somebody has this mobile already, the consent
 * is missing, a value is wrong) keeps waiting with the reason on it, in the lists of the field tech and of the office, until one of them
 * corrects it or says whose record it belongs to ([finish]).
 */
@Service
class FormIntake(
    private val bundles: BundleService,
    private val workers: WorkerService,
    private val family: FamilyService,
    private val consents: ConsentService,
    private val enrollments: EnrollmentService,
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** After POST /v1/bundles. Never fails the upload: the form is stored either way. */
    fun onArrival(r: BundleCreatedResponse): BundleCreatedResponse {
        val b = r.bundle
        if (b.workerId != null || b.recordProblem != null || b.scanCount + b.voiceNoteCount > 0) return r
        return try {
            r.copy(bundle = finish(b.id, null).bundle)
        } catch (e: ApiException) {
            r.copy(bundle = bundles.problem(b.id, e.code))
        } catch (e: Exception) {
            log.error("form intake failed bundle={} type={}", b.id, e.javaClass.simpleName)
            r
        }
    }

    fun finish(id: UUID, existing: UUID?): FormRecordResponse {
        val actor = CurrentActor.requireStaffPerm(Perms.WORK_CASES, Role.FIELD_TECH, Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        CurrentActor.requireNotEmulated()
        var linked = false
        val out = asWriter(actor) {
            tx.runAsCurrent {
                val form = bundles.form(id)
                if (form.workerId != null) {
                    if (existing != null && existing != form.workerId) throw ConflictException("The form belongs to another worker already", "worker_already_attached")
                    return@runAsCurrent FormRecordResponse(bundles.summaryOf(id), form.workerId, false, signIn(form.workerId))
                }
                if (!form.ready) throw ConflictException("Something in the form is still being read, or needs somebody's look", "not_ready_for_acceptance")
                val given = consent(form)
                val worker = if (existing != null) known(existing) else create(form)
                given.forEach { consents.give(worker, it) }
                enrol(form, worker)
                activate(worker)
                linked = true
                FormRecordResponse(bundles.link(id, worker), worker, existing == null, signIn(worker))
            }
        }
        if (linked) {
            bundles.forgetFormKey(id)      // after the commit: nothing is stored under it any more
            audit.record("bundle.record", "capture_bundle", id, detail = mapOf("worker_id" to out.workerId.toString(), "created" to out.created.toString()))
        }
        return out
    }

    /** The super admin and field techs write as themselves; other office staff do it for a form in their districts under a named delegation. */
    private fun <T> asWriter(actor: AuthenticatedPrincipal, block: () -> T): T =
        if (actor.role == Role.FIELD_TECH || actor.role == Role.SUPER_ADMIN) block() else WriteDelegation.formIntake(block)

    private fun create(form: BundleService.Form): UUID {
        val body = values(form, "worker.").apply { retain(WorkerFields.ALL) }
        form.regionId?.let { body.put("region_id", it.toString()) }
        val id = workers.create(body, captured = true).worker.id
        people(form, "dependant").forEach { family.createDependant(id, read(it, DependantRequest::class.java)) }
        people(form, "nominee").forEach { family.createNominee(id, read(it, NomineeRequest::class.java)) }
        return id
    }

    private fun known(id: UUID): UUID {
        val status = named.query("SELECT status FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to id)) { rs, _ -> rs.getString(1) }.firstOrNull() ?: throw invalid("worker_id", "not_found")
        if (status == "deceased") throw ConflictException("The worker is recorded as deceased", "worker_deceased")
        return id
    }

    /** What the worker agreed to, with the notice they heard and its language. Without the two that a record rests on there is no record. */
    private fun consent(form: BundleService.Form): List<ConsentRequest> {
        val given = ConsentService.PURPOSES.filter { form.fields["consent.$it"] == "given" }
        if (!given.containsAll(ConsentService.REQUIRED)) throw ConflictException("The worker's consent is not in the form", "consent_missing")
        val now = Instant.now(clock)
        return given.map {
            ConsentRequest(
                it, form.fields["consent.notice_version"], form.fields["consent.language"], form.fields["consent.method"] ?: "app_tap",
                givenAt = if (form.capturedAt.isAfter(now)) now else form.capturedAt,
            )
        }
    }

    private fun enrol(form: BundleService.Form, worker: UUID) {
        val body = values(form, "enrollment.")
        if (!body.hasNonNull("membership_term")) return                       // the term is asked later: the worker has a record, and no form at the board yet
        val open = named.queryForObject(
            "SELECT count(*) FROM enrollment WHERE worker_id = :w AND status IN ('captured', 'submitted', 'approved') AND deleted_at IS NULL", mapOf("w" to worker), Int::class.java,
        )!!
        if (open > 0) return
        enrollments.create(worker, read(body, EnrollmentCreateRequest::class.java).copy(captureBundleId = form.id))
    }

    private fun activate(worker: UUID) {
        val (status, version) = named.query("SELECT status, version FROM worker WHERE id = :w", mapOf("w" to worker)) { rs, _ -> rs.getString(1) to rs.getInt(2) }.first()
        if (status == "draft") workers.patch(worker, mapper.createObjectNode().put("version", version).put("status", "active"))
    }

    private fun signIn(worker: UUID): String =
        if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :w AND phone_bidx IS NOT NULL", mapOf("w" to worker), Int::class.java)!! > 0) "phone" else "staff_code"

    // ------------------------------------------------------------------ from field keys to request bodies

    private fun values(form: BundleService.Form, prefix: String): ObjectNode {
        val out = mapper.createObjectNode()
        form.fields.filterKeys { it.startsWith(prefix) }.forEach { (key, value) -> put(out, key.removePrefix(prefix), value) }
        return out
    }

    /** `dependant[0].name`, `dependant[0].age` ... one body for each person, in order. */
    private fun people(form: BundleService.Form, kind: String): List<ObjectNode> {
        val found = sortedMapOf<Int, ObjectNode>()
        form.fields.forEach { (key, value) ->
            val m = Regex("$kind\\[(\\d{1,2})]\\.(.+)").matchEntire(key) ?: return@forEach
            put(found.getOrPut(m.groupValues[1].toInt()) { mapper.createObjectNode() }, m.groupValues[2].let { if (it == "name") "full_name" else it }, value)
        }
        return found.values.filter { n -> n.any { !it.isNull } }
    }

    private fun put(out: ObjectNode, name: String, text: String) {
        val value = text.trim()
        when {
            value.isEmpty() -> Unit
            name in NUMBERS -> value.toIntOrNull()?.let { out.put(name, it) } ?: out.put(name, value)       // not a number: the rules below refuse it by name
            name in YES_NO -> when (value.lowercase()) { "true", "yes" -> out.put(name, true); "false", "no" -> out.put(name, false); else -> out.put(name, value) }
            name in LISTS -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { out.withArray<com.fasterxml.jackson.databind.node.ArrayNode>(name).add(it) }
            else -> out.put(name, value)
        }
    }

    private fun <T> read(body: ObjectNode, type: Class<T>): T {
        // unknown keys come from a paper form's template (a photo box, a signature box): they are not part of the record
        try {
            return mapper.readerFor(type).without(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue<T>(body)
        } catch (e: com.fasterxml.jackson.core.JsonProcessingException) {
            throw invalid((e as? com.fasterxml.jackson.databind.JsonMappingException)?.path?.firstOrNull()?.fieldName ?: "form", "invalid_format")
        }
    }

    private fun invalid(field: String, code: String) =
        ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to field, "code" to code))))

    companion object {
        private val NUMBERS = setOf("age_declared", "work_duration_value", "age", "registration_fee_inr", "membership_fee_inr")
        private val LISTS = setOf("documents_attached")
        private val YES_NO = setOf("has_janashree_bima", "has_aam_aadmi_bima", "has_aarogyasri", "is_migrant", "is_student", "disability", "is_minor")
    }
}
