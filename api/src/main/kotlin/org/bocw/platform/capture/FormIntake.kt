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
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.Biz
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
    private val columns: EncryptedColumns,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** After POST /v1/bundles. Never fails the upload: the form is stored either way. */
    fun onArrival(r: BundleCreatedResponse): BundleCreatedResponse {
        val b = r.bundle
        if (b.workerId != null || b.recordProblem != null || b.scanCount + b.voiceNoteCount > 0) return r
        return try {
            r.copy(bundle = finish(b.id).bundle)
        } catch (e: ApiException) {
            r.copy(bundle = bundles.problem(b.id, e.code))
        } catch (e: Exception) {
            log.error("form intake failed bundle={} type={}", b.id, e.javaClass.simpleName)
            r
        }
    }

    /**
     * [existing]: it is this person, who has a record already. When the name or the age on the form is another one, that is only taken with [sure]:
     * somebody has looked at both and says so. [sharesPhone]: it is somebody else on the same mobile. [notListed]: they are none of those with a
     * record and the same name. [cardEnds]: of those, only show the ones whose card number ends like this. [lookFor]: look for the earlier record by this
     * instead of by the name on the form: another spelling, the mobile they had, or the card number. [oldMobile]: the form knows no mobile and the record
     * has one: they still have it (`keep`), or not any more (`gone`).
     */
    fun finish(
        id: UUID, existing: UUID? = null, sure: Boolean = false, sharesPhone: Boolean = false, version: Int? = null, notListed: Boolean = false, cardEnds: String? = null, lookFor: String? = null, oldMobile: String? = null,
    ): FormRecordResponse = try {
        make(id, existing, sure, sharesPhone, version, notListed, cardEnds?.filter { it.isDigit() }?.takeLast(4)?.ifEmpty { null }, lookFor?.trim()?.take(100)?.ifEmpty { null }, oldMobile)
    } catch (raw: ApiException) {
        val e = if (raw.code == "duplicate_phone") whoHasIt(raw, existing) else raw
        // the lists show why it waits NOW, not why it waited when it came in
        if (existing == null && e.code in WAITS_FOR) runCatching { bundles.problem(id, e.code) }.onFailure { log.warn("form problem not noted bundle={} type={}", id, it.javaClass.simpleName) }
        throw e
    }

    private fun make(id: UUID, existing: UUID?, sure: Boolean, sharesPhone: Boolean, version: Int?, notListed: Boolean, cardEnds: String?, lookFor: String?, oldMobile: String?): FormRecordResponse {
        val actor = CurrentActor.requireStaffPerm(Perms.WORK_CASES, Role.FIELD_TECH, Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        CurrentActor.requireNotEmulated()
        var linked = false
        var moved: String? = null
        val out = audit.whenItHolds { asWriter(actor) {
            tx.runAsCurrent {
                val form = bundles.form(id)
                if (form.workerId != null) {
                    if (existing != null && existing != form.workerId) throw ConflictException("The form belongs to another worker already", "worker_already_attached")
                    return@runAsCurrent FormRecordResponse(bundles.summaryOf(id), form.workerId, false, signIn(form.workerId))
                }
                // whoever says "it is the same person" has to have seen the words that are there now
                if (version != null && version != form.version) throw ConflictException("The form changed since version $version", "version_conflict", mapOf("current_version" to form.version))
                if (!form.ready) throw ConflictException("Something in the form is still being read, or needs somebody's look", "not_ready_for_acceptance")
                val given = consent(form)
                val worker = if (existing != null) known(existing, form, given, sure, sharesPhone, oldMobile) else { if (!notListed) onTheList(form, sharesPhone, cardEnds, lookFor); create(form, sharesPhone) }
                // they were in another district before: the record comes to where they are now, or nobody here could go on with it
                if (existing != null) form.regionId?.let { moved = workers.move(worker, it) }
                given.forEach { consents.give(worker, it) }
                val toBoard = enrol(form, worker)
                activate(worker)
                linked = true
                FormRecordResponse(bundles.link(id, worker), worker, existing == null, signIn(worker), if (sharesPhone) alsoOn(worker) else null, toBoard, moved)
            }
        } }
        if (linked) {
            bundles.forgetFormKey(id)      // after the commit: nothing is stored under it any more
            audit.record("bundle.record", "capture_bundle", id, detail = mapOf("worker_id" to out.workerId.toString(), "created" to out.created.toString(), "differs_confirmed" to (existing != null && sure).toString()))
        }
        return out
    }

    /** The super admin and field techs write as themselves; other office staff do it for a form in their districts under a named delegation. */
    private fun <T> asWriter(actor: AuthenticatedPrincipal, block: () -> T): T =
        if (actor.role == Role.FIELD_TECH || actor.role == Role.SUPER_ADMIN) block() else WriteDelegation.formIntake(block)

    private fun create(form: BundleService.Form, sharesPhone: Boolean): UUID {
        val body = values(form, "worker.").apply { retain(WorkerFields.ALL) }
        form.regionId?.let { region ->
            body.put("region_id", region.toString())
            // the tables and the filter of the office go by the district that is written down
            if (!body.hasNonNull("present_district")) named.queryForList("SELECT district FROM region WHERE id = :r AND district IS NOT NULL", mapOf("r" to region), String::class.java).firstOrNull()?.let { body.put("present_district", it) }
        }
        val id = workers.create(body, captured = true, sharesPhone = sharesPhone).worker.id
        people(form, "dependant").forEach { family.createDependant(id, read(it, DependantRequest::class.java)) }
        people(form, "nominee").forEach { family.createNominee(id, read(it, NomineeRequest::class.java)) }
        return id
    }

    /**
     * People came to the NGO's camps before this app was there, and are on its list with a name, often without a mobile. Others have a record from an
     * earlier form: a renewal comes in as a new form too. A second record for one of them would keep their card and their benefits apart, so somebody
     * has to say that it is not one of those.
     */
    private fun onTheList(form: BundleService.Form, sharesPhone: Boolean, cardEnds: String?, lookFor: String?) {
        val name = form.fields["worker.full_name"]?.let(columns.blind::name) ?: return
        val phone = form.fields["worker.phone"]?.let(columns.blind::phone)
        // the same mobile is the stronger sign, and has its own question
        if (phone != null && !sharesPhone && named.queryForObject("SELECT count(*) FROM worker WHERE phone_bidx = :b AND deleted_at IS NULL", mapOf("b" to phone), Int::class.java)!! > 0) return
        val born = form.fields["worker.age_declared"]?.trim()?.toIntOrNull()?.let { Instant.now(clock).atZone(Biz.IST).year - it }
        val (who, by) = if (lookFor == null) SAME_PERSON to mapOf("n" to name, "y" to born) else earlier(lookFor)
        val same = named.query(
            """SELECT w.id, r.village_enc, r.registration_no_enc, w.phone_enc, w.present_district, r.id, w.birth_year,
                      (SELECT e.registration_no FROM enrollment e WHERE e.worker_id = w.id AND e.deleted_at IS NULL AND e.registration_no IS NOT NULL ORDER BY e.enrolled_on DESC NULLS LAST, e.id DESC LIMIT 1)
                 FROM worker w LEFT JOIN camp_record r ON r.worker_id = w.id AND r.deleted_at IS NULL
                WHERE $who ORDER BY abs(w.birth_year - CAST(:y AS int)) NULLS LAST, w.id LIMIT $LOOKED_AT""", mapOf("y" to born) + by,
        ) { rs, _ ->
            val id = rs.getObject(1, UUID::class.java)
            val line = rs.getObject(6, UUID::class.java)?.let { columns.forRow("camp_record", it, id) }
            fun plain(column: String, i: Int) = rs.getBytes(i)?.let { runCatching { (if (i == 4) columns.forRow("worker", id, id) else line)?.dec(column, it) }.getOrNull() }
            val age = (rs.getObject(7) as Number?)?.let { Instant.now(clock).atZone(Biz.IST).year - it.toInt() }
            mapOf("worker_id" to id.toString(), "village" to plain("village_enc", 2), "district" to rs.getString(5), "age" to age, "card_ends" to (rs.getString(8) ?: plain("registration_no_enc", 3))?.takeLast(4), "phone_ends" to plain("phone_enc", 4)?.takeLast(3))
                .filterValues { it != null }
        }
        val elsewhere = same.size < LOOKED_AT && everywhere("SELECT count(*) FROM worker w WHERE $who", by) > same.size
        val shown = same.filter { cardEnds == null || (it["card_ends"] as String?)?.endsWith(cardEnds) == true }
        if (same.isNotEmpty()) throw ConflictException("Somebody with this name has a record already", "maybe_listed",
            mapOf("listed" to shown.take(LISTED), "more" to (shown.size > LISTED), "elsewhere" to elsewhere))
        // the mobile is asked about together with the name, or the same question would come twice
        val byMobile = phone != null && !sharesPhone && everywhere("SELECT count(*) FROM worker w WHERE w.phone_bidx = :b AND w.deleted_at IS NULL", mapOf("b" to phone)) > 0
        if (!elsewhere) {
            // they say that they were here before, and nobody fits: a second record would keep their card and benefits apart, so somebody looks once more
            if (!byMobile && (lookFor != null || form.fields[NEW_HERE] == "no")) throw ConflictException("The worker may have a record from before, and nobody fits", "said_before", mapOf("looked" to (lookFor != null)))
            return
        }
        // asked with the form in hand, so that it does not wait for an answer when the worker has left
        if (!byMobile && lookFor == null && form.fields[NEW_HERE] == "yes") return
        throw ConflictException("Somebody with this name has a record in another district", "other_district", mapOf("by" to if (byMobile) "mobile" else "name"))
    }

    /** What somebody typed to find the earlier record: ten digits are a mobile, anything else with digits a card number, and the rest a name. */
    private fun earlier(typed: String): Pair<String, Map<String, Any?>> {
        val digits = typed.filter { it.isDigit() }
        if (digits.isEmpty()) return "w.name_bidx = :n AND w.deleted_at IS NULL AND w.status <> 'deceased'" to mapOf("n" to columns.blind.name(typed))
        org.bocw.shared.validation.Phone.normaliseE164(typed)?.let { return "w.phone_bidx = :n AND w.deleted_at IS NULL AND w.status <> 'deceased'" to mapOf("n" to columns.blind.phone(it)) }
        val key = org.bocw.platform.records.Registration.signInKey(typed)
        return "w.deleted_at IS NULL AND w.status <> 'deceased' AND w.id IN (SELECT x.worker_id FROM camp_record x WHERE x.registration_bidx = :n AND x.deleted_at IS NULL UNION SELECT x.worker_id FROM enrollment x WHERE x.registration_key = :k AND x.deleted_at IS NULL)" to
            mapOf("n" to key?.let { org.bocw.platform.identity.WorkerRecordSignIn.registrationIndex(columns.blind, it) }, "k" to key)
    }

    /** How many there are in every district. Only the number: nobody is told who, or where. */
    private fun everywhere(sql: String, values: Map<String, Any?>): Int = try {
        tx.run(org.bocw.platform.common.RlsContext.system()) { named.queryForObject(sql, values, Int::class.java)!! }
    } finally {
        tx.apply(org.bocw.platform.common.RlsContext.of(CurrentActor.require()))
    }

    private class Person(val id: UUID, val status: String, val nameEnc: ByteArray, val nameBidx: ByteArray?, val birthYear: Int?)

    /** As the caller sees them: nobody for a worker of another district. */
    private fun person(id: UUID): Person? = named.query("SELECT id, status, full_name_enc, name_bidx, birth_year FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to id)) { rs, _ ->
        Person(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getBytes(3), rs.getBytes(4), (rs.getObject(5) as Number?)?.toInt())
    }.firstOrNull()

    /** For a form that is tied to a worker without being finished (a paper form whose photo is still being read): the same question is asked. */
    fun attach(id: UUID, worker: UUID, sure: Boolean): BundleSummary {
        CurrentActor.requireStaffPerm(Perms.WORK_CASES, Role.FIELD_TECH, Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val region = tx.runAsCurrent { val form = bundles.form(id); if (form.workerId == null) { compare(worker, form, sure, partly = true); form.regionId } else null }
        return bundles.attachWorker(id, worker).also { if (region != null) asWriter(CurrentActor.require()) { workers.move(worker, region) } }
    }

    private fun compare(id: UUID, form: BundleService.Form, sure: Boolean, partly: Boolean = false): Person {
        val p = person(id) ?: throw invalid("worker_id", "not_found")
        if (p.status == "deceased") throw ConflictException("The worker is recorded as deceased", "worker_deceased")
        val name = form.fields["worker.full_name"]?.let(columns.blind::name)
        val born = form.fields["worker.age_declared"]?.trim()?.toIntOrNull()?.let { Instant.now(clock).atZone(Biz.IST).year - it }
        val differs = listOfNotNull(
            "full_name".takeIf { if (name == null) !partly else !BlindIndex.equal(name, p.nameBidx) },
            // an age is often a guess, so a few years either way are the same person
            "age_declared".takeIf { born != null && p.birthYear != null && kotlin.math.abs(born - p.birthYear) > SAME_AGE_YEARS },
        )
        if (differs.isNotEmpty() && !sure) throw ConflictException("The form and the record do not say the same about this person", "person_differs", mapOf("existing_worker_id" to id.toString(), "differs" to differs) + shown(p))
        return p
    }

    private fun known(id: UUID, form: BundleService.Form, given: List<ConsentRequest>, sure: Boolean, sharesPhone: Boolean, oldMobile: String?): UUID {
        val p = compare(id, form, sure)
        // a yes that is older than their own "no" does not open the record again
        val latest = named.query(
            "SELECT max(withdrawn_at) FROM consent WHERE worker_id = :w AND given_by = 'self' AND purpose IN (:p)", mapOf("w" to id, "p" to ConsentService.REQUIRED),
        ) { rs, _ -> java.util.Optional.ofNullable(rs.getTimestamp(1)?.toInstant()) }.first().orElse(null)
        if (latest != null && given.any { it.purpose in ConsentService.REQUIRED && it.givenAt!! <= latest }) {
            throw ConflictException("The worker took their consent back after this form was filled in", "consent_withdrawn")
        }
        // the NGO's list knows no age and not whether somebody is a woman; the form does
        workers.describe(
            id, form.fields["worker.gender"]?.ifBlank { null }, form.fields["worker.age_declared"]?.trim()?.toIntOrNull()?.takeIf { it >= org.bocw.shared.validation.AgeRules.MIN_WORKER_AGE },
            form.fields["worker.preferred_language"]?.trim()?.lowercase()?.takeIf { it.matches(Regex("[a-z]{2,3}")) }, onlyEmpty = true,
        )
        // somebody from the list with a new number, or with none until now: this is the one they use
        val typed = form.fields["worker.phone"]?.ifBlank { null }
        if (typed != null) workers.setPhone(id, typed, sharesPhone)
        else mobileOf(id)?.let { old ->
            // a lost SIM still opens the record for whoever has it, and the worker would be sent away with "sign in with your mobile"
            when (oldMobile) {
                "keep" -> Unit
                "gone" -> workers.setPhone(id, null)
                else -> throw ConflictException("The record has a mobile and the form says that there is none", "old_mobile", mapOf("existing_worker_id" to id.toString(), "phone_ends" to old.takeLast(3)))
            }
        }
        return id
    }

    private fun mobileOf(id: UUID): String? = named.query("SELECT phone_enc FROM worker WHERE id = :w", mapOf("w" to id)) { rs, _ -> java.util.Optional.ofNullable(rs.getBytes(1)) }
        .firstOrNull()?.orElse(null)?.let { columns.forRow("worker", id, id).dec("phone_enc", it) }

    /** Enough to recognise somebody by, and no more: initials and the age. */
    private fun shown(p: Person): Map<String, Any?> {
        val name = runCatching { columns.forRow("worker", p.id, p.id).dec("full_name_enc", p.nameEnc) }.getOrNull().orEmpty()
        return mapOf(
            "existing_initials" to name.split(' ', '.').filter { it.isNotBlank() }.joinToString(" ") { it.substring(0, it.offsetByCodePoints(0, 1)) + "." },
            "existing_age" to p.birthYear?.let { Instant.now(clock).atZone(Biz.IST).year - it },
        )
    }

    /**
     * The 409 says whose mobile it is, so that nobody has to guess whether it is the same person. For a worker the caller may not see it says only
     * that there is one in another district: then the form is for somebody who sees both.
     */
    private fun whoHasIt(e: ApiException, existing: UUID?): ApiException {
        val id = (e.extra["existing_worker_id"] as String?)?.let(UUID::fromString)
            ?: return if (existing != null) e else ConflictException("Somebody with this mobile has a record in another district", "other_district", mapOf("by" to "mobile"))
        val p = tx.runAsCurrent { person(id) } ?: return e
        return ConflictException(e.message ?: "", e.code, e.extra + shown(p))
    }

    /** What the worker agreed to, with the notice they heard and its language. Without the two that a record rests on there is no record. */
    private fun consent(form: BundleService.Form): List<ConsentRequest> {
        val given = ConsentService.PURPOSES.filter { form.fields["consent.$it"] == "given" }
        if (!given.containsAll(ConsentService.REQUIRED)) throw ConflictException("The worker's consent is not in the form", "consent_missing")
        val now = Instant.now(clock)
        return given.map {
            ConsentRequest(
                it, form.fields["consent.notice_version"], form.fields["consent.language"], form.fields["consent.method"] ?: "app_tap",
                // said again when the form was corrected: then that is when they said it
                givenAt = (form.correctedAt["consent.$it"] ?: form.capturedAt).let { at -> if (at.isAfter(now)) now else at },
            )
        }
    }

    /** False when nothing new goes to the board, because there is a form on its way or a card that is good for longer. */
    private fun enrol(form: BundleService.Form, worker: UUID): Boolean {
        val body = values(form, "enrollment.")
        if (!body.hasNonNull("membership_term")) return false                 // the term is asked later: the worker has a record, and no form at the board yet
        val open = named.queryForObject(
            "SELECT count(*) FROM enrollment WHERE worker_id = :w AND ${EnrollmentService.OPEN} AND deleted_at IS NULL",
            mapOf("w" to worker, "today" to java.sql.Date.valueOf(Biz.todayJava(clock))), Int::class.java,
        )!!
        if (open > 0) return false
        enrollments.create(worker, read(body, EnrollmentCreateRequest::class.java).copy(captureBundleId = form.id))
        return true
    }

    private fun activate(worker: UUID) {
        val (status, version) = named.query("SELECT status, version FROM worker WHERE id = :w", mapOf("w" to worker)) { rs, _ -> rs.getString(1) to rs.getInt(2) }.first()
        if (status == "draft") workers.patch(worker, mapper.createObjectNode().put("version", version).put("status", "active"))
    }

    /** The others on this worker's mobile whom the caller may see: from now on the SMS code alone does not open their record either. */
    private fun alsoOn(worker: UUID): List<UUID> = named.query(
        "SELECT o.id FROM worker w JOIN worker o ON o.phone_bidx = w.phone_bidx AND o.id <> w.id AND o.deleted_at IS NULL WHERE w.id = :w ORDER BY o.id LIMIT 5", mapOf("w" to worker),
    ) { rs, _ -> rs.getObject(1, UUID::class.java) }

    private fun signIn(worker: UUID): String =
        if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :w AND phone_bidx IS NOT NULL AND NOT phone_shared", mapOf("w" to worker), Int::class.java)!! > 0) "phone" else "staff_code"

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
            name in LISTS -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { out.withArray(name).add(it) }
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
        /** What a form can wait for. The rest (still being read, somebody's already, no right to do it) says nothing about the form. */
        private val WAITS_FOR = setOf("duplicate_phone", "maybe_listed", "other_district", "said_before", "consent_missing", "validation_failed")
        /** The worker says that they never registered with Ankita before. */
        private const val NEW_HERE = "worker_says.new_here"
        private const val LISTED = 6
        private const val LOOKED_AT = 200
        private const val SAME_AGE_YEARS = 3
        private const val SAME_PERSON = "w.name_bidx = :n AND w.deleted_at IS NULL AND w.status <> 'deceased' AND (w.birth_year IS NULL OR CAST(:y AS int) IS NULL OR abs(w.birth_year - CAST(:y AS int)) <= $SAME_AGE_YEARS)"
        private val NUMBERS = setOf("age_declared", "work_duration_value", "age", "registration_fee_inr", "membership_fee_inr")
        private val LISTS = setOf("documents_attached")
        private val YES_NO = setOf("has_janashree_bima", "has_aam_aadmi_bima", "has_aarogyasri", "is_migrant", "is_student", "disability", "is_minor")
    }
}
