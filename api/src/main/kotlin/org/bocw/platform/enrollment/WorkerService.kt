package org.bocw.platform.enrollment

import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Clock
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RecordSource
import org.bocw.platform.common.WorkerWrites
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.crypto.KeyService
import org.bocw.platform.identity.TokenService
import org.bocw.shared.date.LocalDate
import org.bocw.shared.draft.FormXXVIIMapper
import org.bocw.shared.draft.MapperContext
import org.bocw.shared.draft.WorkerDraft
import org.bocw.shared.form.FormXXVIIValidator
import org.bocw.shared.id.Uuid7
import org.bocw.shared.validation.AgeRules
import org.bocw.shared.validation.ValidationIssue
import org.bocw.shared.validation.hasErrors
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service

/**
 * Workers: create (flat fields or Form XXVII), read (masked / full, audited), version-checked patch, list, social category,
 * soft delete and erasure. Personal columns are encrypted by [WorkerRepository]; every disclosure is audited here.
 */
@Service
class WorkerService(
    private val repo: WorkerRepository,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val columns: EncryptedColumns,
    private val clock: Clock,
    private val events: DomainEvents,
    private val consents: ConsentService,
    private val family: FamilyService,
    private val enrollments: EnrollmentService,
    private val named: NamedParameterJdbcTemplate,
    private val keys: KeyService,
    private val tokens: TokenService,
    private val deletions: org.bocw.platform.capture.storage.ObjectDeletions,
    private val erasureHooks: org.springframework.beans.factory.ObjectProvider<WorkerErasureHook>,
    private val erasure: ErasureRequests,
    private val numbers: org.bocw.platform.identity.WorkerRecordSignIn,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)
    // ================================================================== create

    /**
     * [clientId]: the id chosen by the client (offline create through sync push, UUIDv7); a server UUIDv7 otherwise.
     * [captured]: the record comes with capture-bundle evidence (record_source tech_capture for a tech).
     * [sharesPhone]: somebody else uses the same mobile, and staff have said so: both are marked as sharing it, instead of the 409.
     */
    fun create(body: ObjectNode, clientId: UUID? = null, captured: Boolean = false, sharesPhone: Boolean = false): WorkerWriteResponse {
        val actor = WorkerWrites.require()
        val today = Biz.today(clock)
        val parsed = WorkerFields.parse(body, creating = true, today = today, ignore = setOf("region_id"))
        val issues = parsed.issues.toMutableList()
        issues += AgeRules.validateWorker(parsed.values["dob"] as LocalDate?, parsed.values["age_declared"] as Int?, today).issues
        if (issues.hasErrors()) throw validationFailed(issues)
        val values = LinkedHashMap(parsed.values)
        if (values["is_migrant"] == null) values["is_migrant"] = false
        WorkerFields.birthYear(values["dob"] as LocalDate?, values["age_declared"] as Int?, today)?.let { values["birth_year"] = it }
        val regionId = resolveRegion(actor, body.get("region_id")?.takeIf { !it.isNull }?.asText())
        val id = clientId ?: UUID.fromString(Uuid7.generate())
        val source = RecordSource.of(actor, creating = true, captured = captured)
        val dupWarnings = try {
            tx.runAsCurrent { insertWorker(actor, id, regionId, values, source, sharesPhone) }
        } catch (e: DuplicateKeyException) {
            if (isPrimaryKeyViolation(e)) throw entityExists() else throw duplicatePhone(null)
        }
        audit.record("worker.create", "worker", id, detail = mapOf("source" to "fields", "record_source" to source))
        val detail = readBack(actor, id)
        return WorkerWriteResponse(detail, issues.filter { it.severity == org.bocw.shared.validation.Severity.WARNING }.map { IssueDto.of(it) } + dupWarnings)
    }

    /** Insert + dedupe + outbox event in the caller's transaction. Returns duplicate warnings; throws 409 on an exact phone match. */
    private fun insertWorker(actor: AuthenticatedPrincipal, id: UUID, regionId: UUID, values: Map<String, Any?>, source: String, sharesPhone: Boolean = false): List<IssueDto> {
        val warnings = dedupe(null, if (sharesPhone) values - "phone" else values)
        val site = values["current_site_id"] as String?
        if (site != null && !repo.siteVisibleInRegion(UUID.fromString(site), regionId)) throw PiiAccess.validation("worker.current_site_id", "site.not_found")
        val columnsOf = repo.columnsFor(id, values).also { it["record_source"] = source }
        if (sharesPhone) (columnsOf["phone_bidx"] as ByteArray?)?.let { b ->
            // before the insert: the unique index refuses a second one on a number that is not marked
            columnsOf["phone_shared"] = named.queryForObject("SELECT worker_phone_share(:b)", mapOf("b" to b), Int::class.java)!! > 0
        }
        repo.insert(id, regionId, actor.subject, columnsOf)
        events.eligibilityRecompute(id, "worker.created")
        return warnings
    }

    /** Exact phone match -> 409 with the existing id; ration card or name + date of birth matches -> warnings. All lookups run under the caller's RLS. */
    private fun dedupe(self: UUID?, values: Map<String, Any?>): List<IssueDto> {
        val warnings = mutableListOf<IssueDto>()
        (values["phone"] as String?)?.let { phone ->
            val existing = columns.blind.phone(phone)?.let(repo::findByPhoneBidx)
            if (existing != null && existing != self) throw duplicatePhone(existing)
        }
        (values["ration_card_no"] as String?)?.let { rc ->
            columns.blind.rationCard(rc)?.let { repo.findByRationBidx(it, self) }.orEmpty().forEach {
                warnings += IssueDto("worker.ration_card_no", "duplicate.ration_card", "warning", "Another worker has the same ration card number.", it)
            }
        }
        (values["full_name"] as String?)?.let { name ->
            val bidx = columns.blind.name(name) ?: return@let
            val dob = (values["dob"] as LocalDate?)?.toString()
            val birthYear = values["birth_year"] as Int?
            repo.findByNameBidx(bidx, self).forEach { c ->
                val theirDob = c.dobEnc?.let { runCatching { columns.forRow("worker", c.id, c.id).dec("dob_enc", it) }.getOrNull() }
                val same = if (dob != null && theirDob != null) dob == theirDob else birthYear != null && birthYear == c.birthYear
                if (same) warnings += IssueDto("worker.full_name", "duplicate.name_dob", "warning", "A worker with the same name and date of birth already exists.", c.id)
            }
        }
        return warnings
    }

    private fun isPrimaryKeyViolation(e: DuplicateKeyException) = e.message?.contains("_pkey") == true

    /** 409 `entity_exists`: a client-chosen id (offline create) is already taken. */
    private fun entityExists() = ConflictException("A record with this id already exists", "entity_exists")

    private fun duplicatePhone(existing: UUID?) = ConflictException(
        "A worker with this phone number already exists", "duplicate_phone",
        if (existing != null) mapOf("existing_worker_id" to existing.toString()) else emptyMap(),
    )

    /** Region of a new worker: a tech's assigned region (or one inside their regions); an admin must name an existing region. */
    private fun resolveRegion(actor: AuthenticatedPrincipal, requested: String?): UUID {
        val asked = requested?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: throw PiiAccess.validation("region_id", "invalid_format") }
        return when (actor.role) {
            Role.FIELD_TECH -> {
                val region = asked ?: tx.runAsCurrent { repo.techRegion(actor.subject) } ?: throw ApiException(HttpStatus.FORBIDDEN, "no_region_assigned", "The field tech has no assigned region")
                if (region !in actor.regionIds) throw ForbiddenException("Region not permitted", "region_not_permitted")
                region
            }
            else -> {
                val region = asked ?: throw PiiAccess.validation("region_id", "region_id.required")
                if (!tx.runAsCurrent { repo.regionExists(region) }) throw PiiAccess.validation("region_id", "region.not_found")
                if (actor.role != Role.SUPER_ADMIN && region !in actor.regionIds) throw ForbiddenException("Region not permitted", "region_not_permitted")
                region
            }
        }
    }

    // ================================================================== from Form XXVII

    fun createFromForm(rawForm: String, captureBundleId: UUID?, regionId: UUID?, siteId: UUID?): WorkerWriteResponse {
        val actor = WorkerWrites.require()
        val form = FormJson.parse(rawForm)
        val today = Biz.today(clock)
        val issues = FormXXVIIValidator.validate(form, today)
        if (issues.hasErrors()) throw validationFailed(issues)
        val mapping = FormXXVIIMapper().map(form, MapperContext(capturedOn = today, captureBundleId = captureBundleId?.toString(), currentSiteId = siteId?.toString()))
        val region = resolveRegion(actor, regionId?.toString())
        val id = UUID.fromString(mapping.worker.id)
        val values = draftValues(mapping.worker)
        val source = RecordSource.of(actor, creating = true, captured = captureBundleId != null)
        val result = try {
            tx.runAsCurrent {
                val warnings = insertWorker(actor, id, region, values, source)
                mapping.dependants.forEach { family.insertDependantDraft(actor, id, it, source) }
                mapping.nominees.forEach { family.insertNomineeDraft(actor, id, it, source) }
                enrollments.insertDraft(actor, mapping.enrollment, source)
                events.eligibilityRecompute(id, "worker.created")
                warnings
            }
        } catch (e: DuplicateKeyException) {
            if (isApplicationNoViolation(e)) throw ConflictException("Application number already in use", "application_no_in_use") else throw duplicatePhone(null)
        }
        val dupWarnings = result
        audit.record("worker.create", "worker", id, detail = mapOf("source" to "form_xxvii", "record_source" to source))
        val detail = readBack(actor, id)
        val level = PiiAccess.level(actor, null)
        val deps = tx.runAsCurrent { family.listDependants(id, level) }
        val noms = tx.runAsCurrent { family.listNominees(id, level) }
        val enrollment = tx.runAsCurrent { enrollments.get(UUID.fromString(mapping.enrollment.id)) }
        return WorkerWriteResponse(
            detail, issues.filter { it.severity == org.bocw.shared.validation.Severity.WARNING }.map { IssueDto.of(it) } + dupWarnings,
            deps, noms, enrollment,
        )
    }

    private fun isApplicationNoViolation(e: DuplicateKeyException) = e.message?.contains("enrollment_application_no_uq") == true

    private fun draftValues(d: WorkerDraft): Map<String, Any?> {
        val v = LinkedHashMap<String, Any?>()
        fun put(k: String, x: Any?) { if (x != null) v[k] = x }
        put("full_name", d.fullName); put("phone", d.phone); put("aadhaar_no", d.aadhaarRef); put("ration_card_no", d.rationCardNo)
        put("voter_id", d.voterId); put("eshram_uan", d.eshramUan); put("social_category", d.socialCategory?.code); put("dob", d.dob)
        put("age_declared", d.ageDeclared); put("birth_year", d.birthYear); put("gender", d.gender?.code); put("father_or_husband", d.fatherOrHusband)
        put("permanent_address", d.permanentAddress); put("present_address", d.presentAddress); put("present_district", d.presentDistrict)
        put("current_site_id", d.currentSiteId); put("employer_name", d.employerName); put("employer_address", d.employerAddress)
        put("trade", d.trade?.code); put("work_duration_value", d.workDurationValue); put("work_duration_unit", d.workDurationUnit?.code)
        put("bank_account", d.bankAccount); put("bank_name", d.bankName); put("bank_branch", d.bankBranch); put("bank_village_town", d.bankVillageTown)
        put("ifsc", d.ifsc); put("has_janashree_bima", d.hasJanashreeBima); put("has_aam_aadmi_bima", d.hasAamAadmiBima); put("has_aarogyasri", d.hasAarogyasri)
        v["is_migrant"] = d.isMigrant
        put("origin_village_town", d.originVillageTown); put("origin_district", d.originDistrict); put("origin_state", d.originState)
        put("migration_notes_en", d.migrationNotesEn); put("preferred_language", d.preferredLanguage); put("photo_object_key", d.photoObjectKey)
        return v
    }

    private fun readBack(actor: AuthenticatedPrincipal, id: UUID): WorkerDetail {
        val level = PiiAccess.level(actor, null)
        return tx.runAsCurrent { detail(repo.find(id) ?: throw NotFoundException("Worker not found", "worker_not_found"), level) }
    }

    // ================================================================== read

    fun get(id: UUID, reason: String?): WorkerDetail {
        val actor = CurrentActor.require()
        val level = PiiAccess.level(actor, reason)
        val result = tx.runAsCurrent { detail(repo.find(id) ?: throw NotFoundException("Worker not found", "worker_not_found"), level) }
        audit.record("worker.read", "worker", id, reason?.trim()?.takeIf { it.isNotEmpty() }, mapOf("pii" to level.name.lowercase()))
        return result
    }

    private fun detail(raw: RawWorker, level: PiiLevel): WorkerDetail {
        val rc = columns.forRow("worker", raw.id, raw.id)
        val full = level == PiiLevel.FULL
        val name = rc.dec("full_name_enc", raw.fullNameEnc)!!
        val phone = rc.dec("phone_enc", raw.phoneEnc)
        val ration = rc.dec("ration_card_no_enc", raw.rationCardEnc)
        val bank = rc.dec("bank_account_enc", raw.bankAccountEnc)
        return WorkerDetail(
            id = raw.id, regionId = raw.regionId, status = raw.status, version = raw.version, masked = !full,
            fullName = if (full) name else Masking.name(name),
            phone = phone?.let { if (full) it else Masking.phone(it) },
            aadhaarLast4 = raw.aadhaarLast4,
            rationCardNo = ration?.let { if (full) it else Masking.tail(it) },
            dob = if (full) rc.dec("dob_enc", raw.dobEnc)?.let { java.time.LocalDate.parse(it) } else null,
            ageDeclared = raw.ageDeclared, birthYear = raw.birthYear, gender = raw.gender,
            fatherOrHusband = if (full) rc.dec("father_or_husband_enc", raw.fatherEnc) else null,
            permanentAddress = if (full) rc.dec("permanent_address_enc", raw.permanentAddressEnc) else null,
            presentAddress = if (full) rc.dec("present_address_enc", raw.presentAddressEnc) else null,
            presentDistrict = raw.presentDistrict, currentSiteId = raw.currentSiteId,
            employerName = raw.employerName, employerAddress = raw.employerAddress, trade = raw.trade,
            workDurationValue = raw.workDurationValue, workDurationUnit = raw.workDurationUnit,
            bankAccount = bank?.let { Masking.tail(it) }, bankName = raw.bankName, bankBranch = raw.bankBranch, bankVillageTown = raw.bankVillageTown, ifsc = raw.ifsc,
            hasJanashreeBima = raw.hasJanashreeBima, hasAamAadmiBima = raw.hasAamAadmiBima, hasAarogyasri = raw.hasAarogyasri, isMigrant = raw.isMigrant,
            originVillageTown = raw.originVillageTown, originDistrict = raw.originDistrict, originState = raw.originState, migrationNotesEn = raw.migrationNotesEn,
            preferredLanguage = raw.preferredLanguage, photoObjectKey = raw.photoObjectKey,
            consents = consents.activePurposes(raw.id), createdAt = raw.createdAt, updatedAt = raw.updatedAt,
        )
    }

    /** Query of `GET /v1/workers`. */
    class ListQuery(
        val status: String? = null, val trade: String? = null, val district: String? = null, val regionId: UUID? = null,
        val phone: String? = null, val rationCard: String? = null, val name: String? = null,
        val siteId: UUID? = null, val enrolledBy: UUID? = null, val renewalDueBefore: java.time.LocalDate? = null,
        val sort: String = "created_at", val cursor: String? = null, val limit: Int = 50, val offset: Int = 0,
    )

    fun list(
        status: String?, trade: String?, district: String?, regionId: UUID?, phone: String?, rationCard: String?, name: String?, limit: Int, offset: Int,
    ): WorkerPage = list(ListQuery(status, trade, district, regionId, phone, rationCard, name, limit = limit, offset = offset))

    fun list(q: ListQuery): WorkerPage {
        val actor = CurrentActor.require()
        val limit = q.limit; val offset = q.offset
        if (q.sort !in SORTS) throw PiiAccess.validation("sort", "sort.invalid")
        if (q.status != null && q.status !in STATUSES) throw PiiAccess.validation("status", "status.invalid")
        val after = q.cursor?.let { ListCursor.decode(it, q.sort) }
        val phoneBidx = q.phone?.let { columns.blind.phone(it) ?: return emptyPage(limit, offset) }
        val rationBidx = q.rationCard?.let { columns.blind.rationCard(it) ?: return emptyPage(limit, offset) }
        val nameBidx = q.name?.let { columns.blind.name(it) ?: return emptyPage(limit, offset) }
        val filter = WorkerRepository.ListFilter(q.status, q.trade, q.district, q.regionId, phoneBidx, rationBidx, nameBidx, q.siteId, q.enrolledBy, q.renewalDueBefore)
        val rows = tx.runAsCurrent { repo.list(filter, q.sort, after, limit + 1, if (after != null) 0 else offset) }
        val page = rows.take(limit)
        val items = page.map { r ->
            val display = try {
                Masking.name(columns.forRow("worker", r.id, r.id).dec("full_name_enc", r.fullNameEnc)!!)
            } catch (e: CryptoException) { "(unreadable)" }
            WorkerListItem(r.id, r.regionId, display, r.presentDistrict, r.status, r.trade, r.aadhaarLast4, r.version, r.createdAt, r.currentSiteId, r.recordSource, r.renewalDueOn)
        }
        val more = rows.size > limit
        val next = if (more) page.last().let { ListCursor.encode(q.sort, if (q.sort == "renewal_due_on") it.renewalDueOn.toString() else it.createdAt.toString(), it.id) } else null
        val filters = listOfNotNull(q.status?.let { "status" }, q.trade?.let { "trade" }, q.district?.let { "district" }, q.regionId?.let { "region_id" },
            q.phone?.let { "phone" }, q.rationCard?.let { "ration_card" }, q.name?.let { "name" }, q.siteId?.let { "site" }, q.enrolledBy?.let { "enrolled_by" },
            q.renewalDueBefore?.let { "renewal_due_before" })
        audit.record("worker.list", "worker", null, detail = mapOf("count" to items.size.toString(), "role" to actor.role.wire, "sort" to q.sort, "filters" to filters.joinToString(",")))
        return WorkerPage(items, limit, offset, more, next)
    }

    private fun emptyPage(limit: Int, offset: Int) = WorkerPage(emptyList(), limit, offset, false)

    fun socialCategory(id: UUID, reason: String?): SocialCategoryResponse {
        val actor = CurrentActor.requirePerm(Perms.VIEW_SOCIAL_CATEGORY)
        // the attempted disclosure is recorded first (like @Audited): even a failed read leaves a trace
        audit.record("social_category.read", "worker", id, reason?.trim()?.takeIf { it.isNotEmpty() }, mapOf("role" to actor.role.wire))
        return tx.runAsCurrent {
            val raw = repo.find(id) ?: throw NotFoundException("Worker not found", "worker_not_found")
            SocialCategoryResponse(id, columns.forRow("worker", id, id).dec("social_category_enc", raw.socialCategoryEnc))
        }
    }

    // ================================================================== patch

    fun patch(id: UUID, body: ObjectNode): WorkerWriteResponse {
        val actor = WorkerWrites.require(allowWorker = true)
        val version = body.get("version")?.takeIf { it.isInt || it.isLong }?.asInt() ?: throw PiiAccess.validation("version", "version.required")
        val statusNode = body.get("status")
        val fieldNames = body.fieldNames().asSequence().filter { it != "version" && it != "status" }.toSet()
        if (actor.role == Role.WORKER) {
            val denied = fieldNames.filter { it in WorkerFields.ALL && it !in WorkerFields.WORKER_SELF_EDITABLE } + (if (statusNode != null) listOf("status") else emptyList())
            if (denied.isNotEmpty()) throw ApiException(HttpStatus.FORBIDDEN, "field_not_permitted", "These fields cannot be changed by the worker",
                mapOf("errors" to denied.map { mapOf("field" to "worker.$it", "code" to "not_permitted") }))
        }
        val today = Biz.today(clock)
        val parsed = WorkerFields.parse(body, creating = false, today = today, ignore = setOf("version", "status"))
        val issues = parsed.issues.toMutableList()
        val newStatus = statusNode?.let { if (it.isTextual) it.asText() else null.also { issues += ValidationIssue.error("worker.status", "invalid_type", "Must be text.") } }
        if (newStatus != null && newStatus !in STATUSES) issues += ValidationIssue.error("worker.status", "status.invalid", "Not a valid status.")
        if (issues.hasErrors()) throw validationFailed(issues)
        val values = LinkedHashMap(parsed.values)
        var otherPhone = false

        val outcome = try {
            tx.runAsCurrent {
                val raw = repo.find(id) ?: throw NotFoundException("Worker not found", "worker_not_found")
                if (raw.version != version) throw staleVersion(raw.version)
                val rc = columns.forRow("worker", id, id)
                val extra = mutableListOf<ValidationIssue>()
                otherPhone = "phone" in values && rc.dec("phone_enc", raw.phoneEnc) != values["phone"]
                if ("dob" in values || "age_declared" in values) {
                    val dob = if ("dob" in values) values["dob"] as LocalDate? else rc.dec("dob_enc", raw.dobEnc)?.let { LocalDate.parseIsoOrNull(it) }
                    val age = if ("age_declared" in values) values["age_declared"] as Int? else raw.ageDeclared
                    extra += AgeRules.validateWorker(dob, age, today).issues
                    values["birth_year"] = WorkerFields.birthYear(dob, age, today)
                }
                if (extra.hasErrors()) throw validationFailed(issues + extra)
                val dedupeIn = LinkedHashMap<String, Any?>()
                values["phone"]?.let { dedupeIn["phone"] = it }
                values["ration_card_no"]?.let { dedupeIn["ration_card_no"] = it }
                if ("full_name" in values || "dob" in values) {
                    dedupeIn["full_name"] = values["full_name"] ?: rc.dec("full_name_enc", raw.fullNameEnc)
                    dedupeIn["dob"] = if ("dob" in values) values["dob"] else rc.dec("dob_enc", raw.dobEnc)?.let { LocalDate.parseIsoOrNull(it) }
                    dedupeIn["birth_year"] = if ("birth_year" in values) values["birth_year"] else raw.birthYear
                }
                val dupWarnings = dedupe(id, dedupeIn)
                (values["current_site_id"] as String?)?.let { if (!repo.siteVisibleInRegion(UUID.fromString(it), raw.regionId)) throw PiiAccess.validation("worker.current_site_id", "site.not_found") }
                val cols = repo.columnsFor(id, values)
                if (newStatus != null && newStatus != raw.status) {
                    checkTransition(raw.status, newStatus)
                    if (newStatus == "active") consents.requireForActivation(id)
                    cols["status"] = newStatus
                }
                if (cols.isEmpty()) return@runAsCurrent Triple(extra, dupWarnings, false)
                cols["record_source"] = RecordSource.of(actor, creating = false)
                if (!repo.update(id, version, cols)) throw staleVersion(repo.currentVersion(id))
                events.eligibilityRecompute(id, if ("status" in cols) "worker.status_changed" else "worker.updated")
                Triple(extra, dupWarnings, true)
            }
        } catch (e: DuplicateKeyException) {
            throw duplicatePhone(null)
        } catch (e: DataIntegrityViolationException) {
            if (e.message?.contains("consent_required") == true) throw consentRequired(emptyList()) else throw e
        }
        if (outcome.third && otherPhone) tokens.revokeForSubject("worker", id, "phone_changed")      // by whichever way: whoever holds the old phone is signed out
        if (outcome.third) audit.record("worker.update", "worker", id, detail = mapOf("fields" to (fieldNames.sorted() + listOfNotNull(newStatus?.let { "status" })).joinToString(",")))
        val detail = readBack(actor, id)
        val warnings = (issues + outcome.first).filter { it.severity == org.bocw.shared.validation.Severity.WARNING }.map { IssueDto.of(it) } + outcome.second
        return WorkerWriteResponse(detail, warnings)
    }

    /**
     * What the NGO's list and a short form leave open: whether the worker is a woman, how old they are, their language. An age that is over the
     * board's limit is still their age. [onlyEmpty]: a form that is tied to a record fills its gaps and changes nothing that is there.
     */
    fun describe(id: UUID, gender: String?, age: Int?, language: String? = null, onlyEmpty: Boolean = false) {
        val actor = WorkerWrites.require()
        val sex = gender?.let { org.bocw.shared.enums.Gender.normalise(it)?.code ?: throw PiiAccess.validation("worker.gender", "gender.invalid") }
        if (age != null && age !in AgeRules.MIN_WORKER_AGE..AgeRules.MAX_PLAUSIBLE_AGE) throw PiiAccess.validation("worker.age_declared", if (age < AgeRules.MIN_WORKER_AGE) "age.too_young" else "age.implausible")
        val changed = tx.runAsCurrent {
            class Now(val gender: String?, val born: Int?, val exact: Boolean, val language: String?)
            val now = named.query("SELECT gender, birth_year, dob_enc IS NOT NULL, preferred_language FROM worker WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ ->
                Now(rs.getString(1), (rs.getObject(2) as Number?)?.toInt(), rs.getBoolean(3), rs.getString(4))
            }.firstOrNull() ?: throw NotFoundException("Worker not found", "worker_not_found")
            if (age != null && now.exact && !onlyEmpty) throw ConflictException("The date of birth is on record", "birth_date_known")
            val sets = linkedMapOf<String, Any?>()
            if (sex != null && (now.gender == null || !onlyEmpty)) sets["gender"] = sex
            if (age != null && (now.born == null || !onlyEmpty)) { sets["age_declared"] = age; sets["birth_year"] = Biz.todayJava(clock).year - age }
            if (language != null && now.language == null) sets["preferred_language"] = language
            if (sets.isEmpty()) return@runAsCurrent emptySet<String>()
            named.update(
                "UPDATE worker SET ${sets.keys.joinToString { "$it = :$it" }}, record_source = :src, version = version + 1 WHERE id = :id",
                sets + mapOf("id" to id, "src" to RecordSource.of(actor, creating = false)),
            )
            events.eligibilityRecompute(id, "worker.updated")
            sets.keys
        }
        if (changed.isNotEmpty()) audit.record("worker.update", "worker", id, detail = mapOf("fields" to changed.sorted().joinToString(",")))
    }

    /** The name was written wrongly: the whole name, as it should be. */
    fun rename(id: UUID, name: String) {
        WorkerWrites.require()
        val version = tx.runAsCurrent { repo.find(id)?.version } ?: throw NotFoundException("Worker not found", "worker_not_found")
        patch(id, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("version", version).put("full_name", name.trim()))
    }

    /** The worker's mobile: a new one, one they share ([shared], after the 409), or none. Whoever holds the old phone is signed out. */
    fun setPhone(id: UUID, phone: String?, shared: Boolean = false) {
        val actor = WorkerWrites.require()
        val number = phone?.let { org.bocw.shared.validation.Phone.normaliseE164(it) ?: throw PiiAccess.validation("worker.phone", "phone.format") }
        val changed = try {
            tx.runAsCurrent {
                val raw = repo.find(id) ?: throw NotFoundException("Worker not found", "worker_not_found")
                if (columns.forRow("worker", id, id).dec("phone_enc", raw.phoneEnc) == number) return@runAsCurrent false
                if (number != null && !shared) dedupe(id, mapOf("phone" to number))
                val cols = repo.columnsFor(id, mapOf("phone" to number))
                if (shared) (cols["phone_bidx"] as ByteArray?)?.let { b -> cols["phone_shared"] = named.queryForObject("SELECT worker_phone_share(:b)", mapOf("b" to b), Int::class.java)!! > 0 }
                cols["record_source"] = RecordSource.of(actor, creating = false)
                if (!repo.update(id, raw.version, cols)) throw staleVersion(repo.currentVersion(id))
                true
            }
        } catch (e: DuplicateKeyException) {
            throw duplicatePhone(null)
        }
        if (!changed) return
        tokens.revokeForSubject("worker", id, "phone_changed")
        audit.record("worker.update", "worker", id, detail = mapOf("fields" to "phone"))
    }

    /**
     * A worker who lives and works in another district now: the record goes there, and the staff of that district see it from now on instead of those
     * of the one before. Only for somebody who may see both. Returns the district's name, or null when the record is there already.
     */
    fun move(id: UUID, region: UUID): String? {
        val actor = WorkerWrites.require()
        var from: UUID? = null
        val district = tx.runAsCurrent {
            val raw = repo.findForUpdate(id) ?: throw NotFoundException("Worker not found", "worker_not_found")
            if (raw.regionId == region) return@runAsCurrent null
            if (actor.role != Role.SUPER_ADMIN && region !in actor.regionIds) throw ForbiddenException("Region not permitted", "region_not_permitted")
            val name = named.query("SELECT district FROM region WHERE id = :r AND district IS NOT NULL AND deleted_at IS NULL", mapOf("r" to region)) { rs, _ -> rs.getString(1) }
                .firstOrNull() ?: throw PiiAccess.validation("region_id", "region.not_found")
            from = raw.regionId
            // the work site belongs to the district they left
            val cols = mapOf("region_id" to region, "present_district" to name, "current_site_id" to null, "record_source" to RecordSource.of(actor, creating = false))
            if (!repo.update(id, raw.version, cols)) throw staleVersion(repo.currentVersion(id))
            val p = mapOf("w" to id, "old" to raw.regionId, "new" to region)
            // phones in the old district take their copy away, and those in the new one get all of the record, not only what changes from now on
            named.update("INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT 'worker', id, CAST(:old AS uuid), 'update', version FROM worker WHERE id = :w", p)
            for (t in listOf("dependant", "nominee", "enrollment", "consent", "claim")) for (r in listOf("old", "new"))
                named.update("INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT '$t', id, CAST(:$r AS uuid), 'update', version FROM $t WHERE worker_id = :w", p)
            // their forms are part of the record: read there from now on, and no longer here
            named.update("UPDATE capture_bundle SET region_id = :new WHERE worker_id = :w", p)
            named.update("UPDATE conflict_review SET region_id = :new, version = version + 1 WHERE worker_id = :w AND status = 'open'", p)
            events.eligibilityRecompute(id, "worker.moved")
            name
        } ?: return null
        audit.record("worker.move", "worker", id, detail = mapOf("from_region" to from.toString(), "to_region" to region.toString()))
        return district
    }

    private fun checkTransition(from: String, to: String) {
        val allowed = TRANSITIONS[from].orEmpty()
        if (to !in allowed) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_transition", "Status cannot change from $from to $to",
            mapOf("errors" to listOf(mapOf("field" to "worker.status", "code" to "status.invalid_transition"))))
    }

    private fun staleVersion(current: Int?) = ConflictException(
        "The record was changed by someone else; re-read it and retry", "version_conflict", current?.let { mapOf("current_version" to it) } ?: emptyMap(),
    )

    // ================================================================== delete / erase

    /** Hides the record from everybody. Nothing is destroyed: the office brings it back with [restore]. All that a field tech may do. */
    fun softDelete(id: UUID, reason: String?): Unit {
        val actor = CurrentActor.requireStaffPerm(Perms.HIDE_WORKER, Role.FIELD_TECH, Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        CurrentActor.requireNotEmulated()
        val why = PiiAccess.requireReason(reason)
        tx.runAsCurrent {
            repo.findForUpdate(id) ?: throw NotFoundException("Worker not found", "worker_not_found")
            // the phone index is released so the number can be registered again; the encrypted row stays for the audit trail
            named.update(
                "UPDATE worker SET deleted_at = now(), deleted_reason = :r, hidden_by = :by, hidden_by_role = :role, phone_bidx = NULL, version = version + 1 WHERE id = :id",
                mapOf("r" to why, "id" to id, "by" to actor.subject, "role" to actor.role.wire),
            )
            events.eligibilityRecompute(id, "worker.deleted")
        }
        tokens.revokeForSubject("worker", id, "hidden")
        audit.record("worker.delete", "worker", id)     // the reason stays with the record, where deleting for good can clear it; this log is for ever
    }

    private fun office(): AuthenticatedPrincipal = CurrentActor.requireStaffPerm(Perms.HIDE_WORKER, Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)

    /** Hidden records in the caller's districts, newest first. Records that were erased for good are not among them. */
    fun hidden(limit: Int): List<HiddenWorker> { office(); return hidden(limit, full = false) }

    /** For a field tech when the family of a worker who cannot answer comes: names in full, to compare with their papers. */
    fun hiddenForTech(limit: Int): List<HiddenWorker> {
        CurrentActor.requirePerm(Perms.CONFIRM_ERASE); CurrentActor.require(Role.FIELD_TECH); CurrentActor.requireNotEmulated()
        return hidden(limit, full = true)
    }

    private fun hidden(limit: Int, full: Boolean): List<HiddenWorker> {
        val rows = tx.runAsCurrent {
            named.query(
                """SELECT w.id, w.full_name_enc, w.present_district, w.deleted_at, w.deleted_reason, w.hidden_by_role,
                          EXISTS (SELECT 1 FROM erase_request e WHERE e.worker_id = w.id AND e.status = 'open' AND e.expires_at > :now AND (e.path = 'family' OR e.worker_confirmed_at IS NOT NULL)) FROM worker w
                    WHERE w.deleted_at IS NOT NULL AND NOT EXISTS (SELECT 1 FROM erase_request e WHERE e.worker_id = w.id AND e.status = 'done')
                    ORDER BY w.deleted_at DESC, w.id LIMIT :limit""", mapOf("limit" to limit, "now" to java.sql.Timestamp.from(clock.instant())),
            ) { rs, _ ->
                val id = rs.getObject(1, UUID::class.java)
                val name = try { columns.forRow("worker", id, id).dec("full_name_enc", rs.getBytes(2))?.let { if (full) it else Masking.name(it) } } catch (e: CryptoException) { null }
                name?.let { HiddenWorker(id, it, rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getString(5), rs.getString(6), rs.getBoolean(7)) }
            }.filterNotNull()
        }
        audit.record("worker.hidden_list", "worker", null, detail = mapOf("count" to rows.size.toString()))
        return rows
    }

    /** Undoes [softDelete]. When somebody else has taken the mobile meanwhile, both keep it as a shared number, and staff are told how many share it. */
    fun restore(id: UUID): RestoreResponse {
        office(); CurrentActor.requireNotEmulated()
        val others = tx.runAsCurrent {
            val phone = named.query(
                """SELECT w.phone_enc FROM worker w WHERE w.id = :id AND w.deleted_at IS NOT NULL
                      AND NOT EXISTS (SELECT 1 FROM erase_request e WHERE e.worker_id = w.id AND e.status = 'done') FOR UPDATE""", mapOf("id" to id),
            ) { rs, _ -> java.util.Optional.ofNullable(rs.getBytes(1)) }.firstOrNull() ?: throw NotFoundException("Worker not found", "worker_not_found")
            erasure.dropFamily(id)
            val bidx = phone.map { columns.forRow("worker", id, id).dec("phone_enc", it) }.map { columns.blind.phone(it) }.orElse(null)
            // the one who had the number until now shares it from now on, in whichever district
            val sharing = if (bidx == null) 0 else named.queryForObject("SELECT worker_phone_share(:b)", mapOf("b" to bidx), Int::class.java)!!
            named.update(
                """UPDATE worker SET deleted_at = NULL, deleted_reason = NULL, hidden_by = NULL, hidden_by_role = NULL, phone_bidx = :b, phone_shared = phone_shared OR :shared, version = version + 1
                    WHERE id = :id""", org.springframework.jdbc.core.namedparam.MapSqlParameterSource("id", id).addValue("b", bidx, java.sql.Types.BINARY).addValue("shared", sharing > 0),
            )
            events.eligibilityRecompute(id, "worker.restored")
            sharing
        }
        audit.record("worker.restore", "worker", id)
        return RestoreResponse(id, sharesPhone = others > 0, numberTaken = giveUpTakenNumber(id))
    }

    /** The number on the card may have been written down for somebody else while this record was hidden. With one number on two people neither could sign in, so the one that comes back gives it up. */
    private fun giveUpTakenNumber(id: UUID): Boolean {
        val mine = tx.runAsCurrent {
            named.query("SELECT DISTINCT registration_key FROM enrollment WHERE worker_id = :id AND deleted_at IS NULL AND status <> 'rejected' AND registration_key IS NOT NULL", mapOf("id" to id)) { rs, _ -> rs.getString(1) }
        }
        val listed = tx.runAsCurrent {
            named.query("SELECT id, registration_no_enc FROM camp_record WHERE worker_id = :id AND deleted_at IS NULL AND registration_bidx IS NOT NULL", mapOf("id" to id)) { rs, _ ->
                rs.getObject(1, UUID::class.java) to rs.getBytes(2)
            }.firstOrNull()?.let { (line, enc) -> columns.forRow("camp_record", line, id).dec("registration_no_enc", enc)?.let(org.bocw.platform.records.Registration::signInKey) }
        }
        val taken = (mine + listOfNotNull(listed)).distinct().filter { key -> numbers.workersByRegistration(key).any { it != id } }
        return tx.runAsCurrent {
            if (listed in taken) named.update(
                "UPDATE camp_record SET registration_bidx = NULL, needs_check = array_append(array_remove(needs_check, 'registration_clash'), 'registration_clash'), version = version + 1 WHERE worker_id = :id AND deleted_at IS NULL",
                mapOf("id" to id),
            )
            if (taken.isNotEmpty()) named.update("UPDATE enrollment SET registration_key = NULL, registration_no = NULL, version = version + 1 WHERE worker_id = :id AND registration_key IN (:k)", mapOf("id" to id, "k" to taken))
            taken.isNotEmpty() || named.queryForObject(
                "SELECT count(*) FROM camp_record WHERE worker_id = :id AND deleted_at IS NULL AND registration_bidx IS NULL AND 'registration_clash' = ANY (needs_check)", mapOf("id" to id), Int::class.java,
            )!! > 0
        }
    }

    /**
     * Erasure, the last of three checks (worker, field tech, admin; see [ErasureRequests]): crypto-shred + soft delete + queued object deletion + audit. Order matters:
     *  1. audited first (the intent is on record even if a later step fails; erase is idempotent and can be retried);
     *  2. the worker's data keys (all purposes; dependants, nominees, transcripts and the object keys of scans, audio and worker clips are
     *     encrypted under them) and the keys of every bundle linked to the worker are DESTROYED first: from here on the ciphertext, the
     *     stored objects and any copies in replicas or backups can never be read again, whatever happens to the deletions;
     *  3. one transaction removes blind indexes and clear-text identifiers, soft deletes the family, runs the other modules' hooks and
     *     QUEUES the deletion of every stored object (an `object_delete` job retried with backoff, committed with the erasure);
     *  4. sessions are revoked.
     */
    fun erase(id: UUID, reason: String?): EraseResponse {
        val admin = CurrentActor.requireStaffPerm(Perms.MANAGE_USERS, Role.SUPER_ADMIN)
        val why = PiiAccess.requireReason(reason)
        erasure.finish(id, admin)       // the worker's and a field tech's checks have to be there (409 `checks_missing`); this call is the third. On the family's way: a hidden record, their yes with the papers, one admin; this call is the second admin
        return shred(id, why)
    }

    /**
     * After a restore: records that had been deleted for good since that backup are deleted once more, by themselves. All the checks were there the
     * first time; the database takes the names only from the person who runs the server (V89, `erase_again`).
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT20S")
    fun eraseAgain() {
        val ids = named.query("SELECT worker_id FROM erase_again WHERE done_at IS NULL ORDER BY worker_id LIMIT 50") { rs, _ -> rs.getObject(1, UUID::class.java) }
        if (ids.isEmpty()) return
        val system = AuthenticatedPrincipal(UUID(0, 0), Role.SYSTEM)
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(system, null, emptyList())
        try {
            for (id in ids) {
                try {
                    shred(id, "deleted before a restore")
                } catch (e: NotFoundException) {
                    // it did not come back with the backup
                } catch (e: Exception) {
                    log.warn("erase again failed worker={} type={}", id, e.javaClass.simpleName)       // tried again in a minute
                    continue
                }
                named.update("UPDATE erase_again SET done_at = now() WHERE worker_id = :id", mapOf("id" to id))
            }
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private fun shred(id: UUID, why: String): EraseResponse {
        audit.record("worker.erase", "worker", id, why)
        val bundleIds = tx.runAsCurrent {
            if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :id", mapOf("id" to id), Int::class.java) == 0) throw NotFoundException("Worker not found", "worker_not_found")
            erasureHooks.orderedStream().forEach { it.beforeErase(id) }
            named.query("SELECT id FROM capture_bundle WHERE worker_id = :id", mapOf("id" to id)) { rs, _ -> rs.getObject(1, UUID::class.java) }
        }
        val destroyed = keys.destroyKeys(id) + bundleIds.sumOf { keys.destroyKeys(it) }
        var objectKeys: List<String> = emptyList()
        tx.runAsCurrent {
            // stored objects are encrypted and their keys are gone; the objects themselves are deleted by the queued job
            objectKeys = (
                named.query(
                    """SELECT s.bundle_id, 'scan', s.id, s.object_key FROM document_scan s JOIN capture_bundle b ON b.id = s.bundle_id WHERE b.worker_id = :id
                       UNION ALL SELECT v.bundle_id, 'voice', v.id, v.audio_object_key FROM voice_note v JOIN capture_bundle b ON b.id = v.bundle_id WHERE b.worker_id = :id""",
                    mapOf("id" to id),
                ) { rs, _ ->
                    listOfNotNull(rs.getString(4), org.bocw.platform.capture.storage.S3Storage.bundleKey(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3, UUID::class.java)))
                }.flatten() +
                    named.query("SELECT photo_object_key FROM worker WHERE id = :id AND photo_object_key IS NOT NULL", mapOf("id" to id)) { rs, _ -> rs.getString(1) }
                ).filterNotNull().filter { it.isNotBlank() }.distinct()
            named.update(
                "UPDATE document_scan SET content_dek_enc = NULL WHERE bundle_id IN (SELECT id FROM capture_bundle WHERE worker_id = :id)", mapOf("id" to id),
            )
            named.update(
                "UPDATE voice_note SET content_dek_enc = NULL WHERE bundle_id IN (SELECT id FROM capture_bundle WHERE worker_id = :id)", mapOf("id" to id),
            )
            named.update(
                """UPDATE worker SET deleted_at = coalesce(deleted_at, now()), deleted_reason = 'erasure', version = version + 1,
                          phone_bidx = NULL, name_bidx = NULL, ration_card_bidx = NULL, aadhaar_last4 = NULL, photo_object_key = NULL, current_site_id = NULL,
                          present_district = NULL, employer_name = NULL, employer_address = NULL, bank_name = NULL, bank_branch = NULL, bank_village_town = NULL,
                          ifsc = NULL, origin_village_town = NULL, origin_district = NULL, origin_state = NULL, migration_notes_en = NULL,
                          age_declared = NULL, birth_year = NULL, gender = NULL, trade = NULL, work_duration_value = NULL, work_duration_unit = NULL, preferred_language = NULL,
                          has_janashree_bima = NULL, has_aam_aadmi_bima = NULL, has_aarogyasri = NULL, is_migrant = false, deceased_on = NULL
                   WHERE id = :id""", mapOf("id" to id),
            )
            named.update("UPDATE dependant SET deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), version = version + 1, relation = '', age_at_capture = NULL, gender = NULL, is_student = NULL, school_class = NULL, disability = NULL WHERE worker_id = :id", mapOf("id" to id))
            named.update("UPDATE nominee SET deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), version = version + 1, ifsc = NULL, relation = '', age = NULL WHERE worker_id = :id", mapOf("id" to id))
            clearNumbers(id)
            // admin override reasons are free text typed in the office: redacted (the rows keep ids and field names only)
            named.queryForObject("SELECT record_override_erase(:id)", mapOf("id" to id), Int::class.java)
            // other modules' worker data (e.g. voice clips and spoken questions): rows cleared here, their objects deleted by the queued job
            erasureHooks.orderedStream().forEach { h -> objectKeys = (objectKeys + h.eraseWorker(id)).filter { it.isNotBlank() }.distinct() }
            named.update("UPDATE worker_pin SET deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure') WHERE worker_id = :id", mapOf("id" to id))
            events.eligibilityRecompute(id, "worker.erased")
            // same transaction: the deletion job exists exactly when the erasure committed, and it retries until every object is gone
            deletions.enqueue(objectKeys, "worker_erasure")
        }
        tokens.revokeForSubject("worker", id, "erased")
        audit.record("worker.erase.objects_queued", "worker", id, detail = mapOf("objects" to objectKeys.size.toString(), "keys_destroyed" to destroyed.toString()))
        return EraseResponse(id, destroyed, objectsQueued = objectKeys.size)
    }

    /** The numbers of the card, the application and the claims, and what was typed next to them: these columns are not under the worker's key, so shredding it does not reach them. */
    private fun clearNumbers(id: UUID) {
        val w = mapOf("id" to id)
        named.update(
            """UPDATE enrollment SET registration_no = NULL, registration_key = NULL, application_no = NULL, acknowledgement_no = NULL, declared_place = NULL, signature_type = NULL,
                      documents_attached = NULL, deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), version = version + 1 WHERE worker_id = :id""", w,
        )
        named.update("UPDATE enrollment_receipt SET reference_no = '', deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure') WHERE worker_id = :id", w)
        named.update(
            """UPDATE claim SET board_ref_no = NULL, status_reason = NULL, override_reason = NULL,
                      deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), version = version + 1 WHERE worker_id = :id""", w,
        )
        // where the forms were filled in
        named.update("UPDATE capture_bundle SET lat = NULL, lng = NULL, gps_accuracy_m = NULL WHERE worker_id = :id", w)
    }

    companion object {
        val STATUSES = setOf("draft", "active", "lapsed", "deceased")
        val SORTS = setOf("created_at", "renewal_due_on")
        private val TRANSITIONS = mapOf(
            "draft" to setOf("active", "deceased"),
            "active" to setOf("lapsed", "deceased"),
            "lapsed" to setOf("active", "deceased"),
            "deceased" to emptySet(),
        )
    }
}

/**
 * A module that keeps data of a worker outside the enrollment tables. [eraseWorker] runs inside the erasure transaction (super_admin RLS
 * context), clears or deletes its rows and returns the storage object keys to delete after the worker's keys are destroyed.
 */
fun interface WorkerErasureHook {
    /** Before the worker's keys are destroyed: the last moment at which a module can work out what it needs to know the person by. */
    fun beforeErase(workerId: UUID) = Unit

    fun eraseWorker(workerId: UUID): List<String>
}
