package org.bocw.platform.enrollment

import com.fasterxml.jackson.databind.node.ObjectNode
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.UUID
import com.fasterxml.jackson.databind.ObjectMapper
import org.bocw.platform.fieldops.sync.ConflictService
import org.bocw.platform.fieldops.sync.IfMatch
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

private const val PII_NOTE = "Personal data is returned in full to the field tech who captured it and to the worker (own record). Admins get masked values " +
    "(initials, last 4 digits) unless they pass a `reason` (3-200 characters) and hold `view_pii`; that read is audit logged with the reason."
private const val VERSION_NOTE = "`version` (body field or `If-Match` header) is required. A stale version answers 409 `version_conflict` with `current_version` and `conflict_id`: " +
    "nothing is overwritten, the proposed change is kept as a conflict review item for an admin (see /v1/admin/conflicts)."

/** The patch as stored for review: the request without its `version`, absent fields left out. */
private fun ObjectMapper.patchOf(req: Any): com.fasterxml.jackson.databind.node.ObjectNode =
    (valueToTree<com.fasterxml.jackson.databind.JsonNode>(req) as com.fasterxml.jackson.databind.node.ObjectNode).also { n ->
        n.remove("version"); n.fieldNames().asSequence().toList().forEach { f -> if (n.get(f).isNull) n.remove(f) }
    }

@RestController
@Tag(name = "Workers", description = "Workers (Form XXVII applicants): create, read, patch, list, social category, soft delete.")
@SecurityRequirement(name = "bearerAuth")
class WorkerController(private val workers: WorkerService, private val conflicts: ConflictService) {

    @PostMapping("/v1/workers", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create a worker (field tech, within their region)",
        description = "Body: worker fields in snake_case (`full_name`, `phone`, `aadhaar_no`, `ration_card_no`, `social_category`, `dob` or `age_declared`, `trade`, ...; unknown fields are rejected). " +
            "The worker starts as `draft`. `region_id` is optional for a field tech (their assigned region) and required for a super_admin. Aadhaar is stored as last 4 digits plus an encrypted reference under its own key; " +
            "the social category under its own key. Errors: 422 `validation_failed` with `errors` (field + code, never the value) and `warnings`; 409 `duplicate_phone` (+ `existing_worker_id` when visible to the caller). " +
            "Possible duplicates (same ration card, same name + date of birth) come back as `warnings` with `related_id`; they never block.",
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = WorkerCreateSchema::class))]),
    )
    fun create(@RequestBody body: ObjectNode): WorkerWriteResponse = workers.create(body)

    @PostMapping("/v1/workers/from-form", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create worker + dependants + nominee + enrollment draft from a Form XXVII payload (atomic)",
        description = "The body is the shared-model `FormXXVII` JSON (snake_case properties, enums by code, ISO dates; unknown properties rejected). It is validated by `FormXXVIIValidator` " +
            "(ERROR findings give 422, WARNING findings are returned in `warnings`) and mapped by `FormXXVIIMapper`. The result is a `draft` worker with an enrollment in status `captured`. " +
            "Consents are recorded separately (`POST /v1/workers/{id}/consents`); the worker cannot become `active` without them. Query: `capture_bundle_id`, `region_id`, `site_id` (optional).",
    )
    fun fromForm(
        @RequestBody raw: String,
        @RequestParam("capture_bundle_id", required = false) bundleId: UUID?,
        @RequestParam("region_id", required = false) regionId: UUID?,
        @RequestParam("site_id", required = false) siteId: UUID?,
    ): WorkerWriteResponse = workers.createFromForm(raw, bundleId, regionId, siteId)

    @GetMapping("/v1/workers")
    @Operation(
        summary = "List workers (paginated, no phone, no social category, Aadhaar last 4 only)",
        description = "Items hold id, masked display name (initials), district, status, trade, Aadhaar last 4, current site, `record_source` and the renewal due date. " +
            "Region scoping is enforced by row-level security. Exact-match lookups: `phone`, `ration_card`, `name` (blind indexes). Filters: `status`, `trade`, `district`, " +
            "`region_id`, `site` (current site id), `enrolled_by` (field tech id: workers the tech registered or enrolled), `renewal_due_before` (YYYY-MM-DD, approved enrollments). " +
            "`sort`: `created_at` (default, newest first) or `renewal_due_on` (soonest first; only workers with an approved enrollment). Pagination: `limit` 1-200 (default 50); " +
            "follow `next_cursor` (send it as `cursor`, keyset, stable under inserts) while `has_more`; `offset` still works without a cursor. 400 `invalid_cursor`. Every call is audit logged.",
    )
    fun list(
        @RequestParam("status", required = false) status: String?, @RequestParam("trade", required = false) trade: String?,
        @RequestParam("district", required = false) district: String?, @RequestParam("region_id", required = false) regionId: UUID?,
        @RequestParam("phone", required = false) phone: String?, @RequestParam("ration_card", required = false) rationCard: String?, @RequestParam("name", required = false) name: String?,
        @RequestParam("site", required = false) site: UUID?, @RequestParam("enrolled_by", required = false) enrolledBy: UUID?,
        @RequestParam("renewal_due_before", required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE)
        renewalDueBefore: java.time.LocalDate?,
        @Parameter(schema = Schema(allowableValues = ["created_at", "renewal_due_on"])) @RequestParam("sort", defaultValue = "created_at") sort: String,
        @RequestParam("cursor", required = false) cursor: String?,
        @RequestParam("limit", defaultValue = "50") limit: Int, @RequestParam("offset", defaultValue = "0") offset: Int,
    ): WorkerPage = workers.list(
        WorkerService.ListQuery(status, trade, district, regionId, phone, rationCard, name, site, enrolledBy, renewalDueBefore, sort, cursor?.takeIf { it.isNotBlank() },
            limit.coerceIn(1, 200), offset.coerceAtLeast(0)),
    )

    @GetMapping("/v1/workers/{id}")
    @Operation(summary = "Get a worker (audit logged)", description = PII_NOTE + " The social category and the full Aadhaar number are never part of this response.")
    fun get(@PathVariable id: UUID, @Parameter(description = "Why the unmasked data is needed (admins)") @RequestParam("reason", required = false) reason: String?): WorkerDetail =
        workers.get(id, reason)

    @PatchMapping("/v1/workers/{id}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Update a worker (version checked)",
        description = VERSION_NOTE + " Only the fields present are changed; `null` or blank clears a clearable field. `status` follows draft -> active -> lapsed, anything -> deceased; " +
            "`draft -> active` needs the worker's own `enrollment` and `benefit_tracking` consents (422 `consent_required`, also enforced by a database trigger). " +
            "A worker may change only: preferred_language, present/permanent address, present_district, bank fields (never phone, ids, status).",
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = WorkerCreateSchema::class))]),
    )
    fun patch(@PathVariable id: UUID, @RequestBody body: ObjectNode, @RequestHeader("If-Match", required = false) ifMatch: String?): WorkerWriteResponse {
        val version = IfMatch.resolve(ifMatch, body.get("version")?.takeIf { it.isInt || it.isLong }?.asInt())
        version?.let { body.put("version", it) }
        val patch = body.deepCopy().also { it.remove("version") }
        return conflicts.guard("worker", id, version, patch) { workers.patch(id, body) }
    }

    @DeleteMapping("/v1/workers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Soft delete a worker (reason required)", description = "Hides the record: nothing is destroyed, the mobile is released, and the office can bring it back (POST /v1/admin/workers/{id}/restore). Needs `hide_worker`. Deleting for good is another matter: see \"Deleting a record\".")
    fun delete(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?) = workers.softDelete(id, reason)

    @GetMapping("/v1/workers/{id}/social-category")
    @Operation(
        summary = "Read the (restricted) social category",
        description = "Requires the `view_social_category` permission (super_admin, state_admin, the worker for their own record); 403 otherwise. Every call is audit logged as `social_category.read`.",
    )
    fun socialCategory(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?): SocialCategoryResponse = workers.socialCategory(id, reason)
}

/** Documentation-only schema of the worker body (the endpoint reads a JSON object so absent and null can be told apart). */
@Schema(name = "WorkerFields")
@com.fasterxml.jackson.databind.annotation.JsonNaming(com.fasterxml.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerCreateSchema(
    val regionId: UUID? = null, val fullName: String? = null, val phone: String? = null, val aadhaarNo: String? = null, val rationCardNo: String? = null, val voterId: String? = null,
    val eshramUan: String? = null, val socialCategory: String? = null, val dob: String? = null, val ageDeclared: Int? = null, val gender: String? = null, val fatherOrHusband: String? = null,
    val permanentAddress: String? = null, val presentAddress: String? = null, val presentDistrict: String? = null, val currentSiteId: UUID? = null, val employerName: String? = null,
    val employerAddress: String? = null, val trade: String? = null, val workDurationValue: Int? = null, val workDurationUnit: String? = null, val bankAccount: String? = null,
    val bankName: String? = null, val bankBranch: String? = null, val bankVillageTown: String? = null, val ifsc: String? = null, val hasJanashreeBima: Boolean? = null,
    val hasAamAadmiBima: Boolean? = null, val hasAarogyasri: Boolean? = null, val isMigrant: Boolean? = null, val originVillageTown: String? = null, val originDistrict: String? = null,
    val originState: String? = null, val migrationNotesEn: String? = null, val preferredLanguage: String? = null, val photoObjectKey: String? = null,
    @field:Schema(description = "PATCH only: required") val version: Int? = null,
    @field:Schema(description = "PATCH only", allowableValues = ["draft", "active", "lapsed", "deceased"]) val status: String? = null,
)

@RestController
@Tag(name = "Dependants and nominees", description = "Item 5 (dependants) and item 6 (nominees) of Form XXVII.")
@SecurityRequirement(name = "bearerAuth")
class FamilyController(private val family: FamilyService, private val conflicts: ConflictService, private val mapper: ObjectMapper) {
    @GetMapping("/v1/workers/{id}/dependants")
    @Operation(summary = "List dependants (audit logged)", description = PII_NOTE)
    fun listDependants(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?): List<DependantView> = family.listDependants(id, reason)

    @PostMapping("/v1/workers/{id}/dependants")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a dependant (field tech)")
    fun createDependant(@PathVariable id: UUID, @RequestBody req: DependantRequest): DependantResponse = family.createDependant(id, req)

    @PatchMapping("/v1/workers/{id}/dependants/{dependantId}")
    @Operation(summary = "Update a dependant (version checked; absent fields are unchanged)", description = VERSION_NOTE)
    fun patchDependant(
        @PathVariable id: UUID, @PathVariable dependantId: UUID, @RequestBody req: DependantRequest, @RequestHeader("If-Match", required = false) ifMatch: String?,
    ): DependantResponse {
        val r = req.copy(version = IfMatch.resolve(ifMatch, req.version))
        return conflicts.guard("dependant", dependantId, r.version, mapper.patchOf(r)) { family.patchDependant(id, dependantId, r) }
    }

    @DeleteMapping("/v1/workers/{id}/dependants/{dependantId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Soft delete a dependant (reason required)")
    fun deleteDependant(@PathVariable id: UUID, @PathVariable dependantId: UUID, @RequestParam("reason", required = false) reason: String?) = family.deleteDependant(id, dependantId, reason)

    @GetMapping("/v1/workers/{id}/nominees")
    @Operation(summary = "List nominees (audit logged)", description = PII_NOTE)
    fun listNominees(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?): NomineesResponse = family.listNominees(id, reason)

    @PutMapping("/v1/workers/{id}/nominees")
    @Operation(
        summary = "Replace all nominees (commit point: shares must add up to exactly 100; version checked)",
        description = VERSION_NOTE + " The version is the nominee-set `version` returned by GET nominees. Validates the whole list (name, relation, shares > 0 summing to 100, guardian for minors, dependant links) and replaces the worker's nominees atomically; " +
            "the old rows are soft deleted. A single nominee without `share_percent` holds 100. `warnings` carries `nominee.not_spouse` when a spouse dependant exists but the nominee is someone else (never blocking).",
    )
    fun replaceNominees(@PathVariable id: UUID, @RequestBody req: NomineesReplaceRequest, @RequestHeader("If-Match", required = false) ifMatch: String?): NomineesResponse {
        val r = req.copy(version = IfMatch.resolve(ifMatch, req.version))
        return conflicts.guard("nominee", id, r.version, mapper.patchOf(r), nomineeSet = true) { family.replaceNominees(id, r) }
    }

    @PostMapping("/v1/workers/{id}/nominees/validate")
    @Operation(summary = "Validate a nominee list without saving", description = "Same rules as the replace-all endpoint; always 200 with `valid`, `errors`, `warnings`.")
    fun validateNominees(@PathVariable id: UUID, @RequestBody req: NomineesReplaceRequest): NomineeValidationResponse = family.validateNominees(id, req)

    @PostMapping("/v1/workers/{id}/nominees")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add one nominee", description = "The share defaults to 100 for the first nominee; shares may not add up to more than 100 (the exact-100 rule is enforced by PUT replace-all and when the enrollment is submitted).")
    fun createNominee(@PathVariable id: UUID, @RequestBody req: NomineeRequest): NomineeResponse = family.createNominee(id, req)

    @PatchMapping("/v1/workers/{id}/nominees/{nomineeId}")
    @Operation(summary = "Update a nominee (version checked; absent fields are unchanged)", description = VERSION_NOTE)
    fun patchNominee(
        @PathVariable id: UUID, @PathVariable nomineeId: UUID, @RequestBody req: NomineeRequest, @RequestHeader("If-Match", required = false) ifMatch: String?,
    ): NomineeResponse {
        val r = req.copy(version = IfMatch.resolve(ifMatch, req.version))
        return conflicts.guard("nominee", nomineeId, r.version, mapper.patchOf(r)) { family.patchNominee(id, nomineeId, r) }
    }

    @DeleteMapping("/v1/workers/{id}/nominees/{nomineeId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Soft delete a nominee (reason required)")
    fun deleteNominee(@PathVariable id: UUID, @PathVariable nomineeId: UUID, @RequestParam("reason", required = false) reason: String?) = family.deleteNominee(id, nomineeId, reason)
}

@RestController
@Tag(name = "Consent", description = "Consent per purpose; required before a worker can be active.")
@SecurityRequirement(name = "bearerAuth")
class ConsentController(private val consents: ConsentService, private val eligibility: org.bocw.platform.eligibility.EligibilityRecomputeService) {
    @GetMapping("/v1/workers/{id}/consents")
    @Operation(summary = "List the worker's consents")
    fun list(@PathVariable id: UUID): List<ConsentView> = consents.list(id)

    @PostMapping("/v1/workers/{id}/consents")
    @Operation(
        summary = "Record a consent",
        description = "`purpose`: enrollment | benefit_tracking | research | voice_assist (spoken questions and personal voice clips). `method`: thumbprint_on_form | voice_recorded | app_tap. `given_at` defaults to now. " +
            "With `dependant_id` (a dependant under 18) the consent is recorded as given by a guardian (`given_by = guardian_for_minor`); it does not count towards activation. " +
            "201 when recorded, 200 with the existing consent when the same purpose and notice version is already active.",
        responses = [ApiResponse(responseCode = "201", description = "Recorded"), ApiResponse(responseCode = "200", description = "Already recorded")],
    )
    fun give(@PathVariable id: UUID, @RequestBody req: ConsentRequest): ResponseEntity<ConsentView> =
        consents.give(id, req).let { (view, created) -> ResponseEntity.status(if (created) HttpStatus.CREATED else HttpStatus.OK).body(view) }
            .also { if (req.purpose == "benefit_tracking") eligibility.recompute(id) }

    @PostMapping("/v1/workers/{id}/consents/{consentId}/withdraw")
    @Operation(
        summary = "Withdraw a consent",
        description = "`research`: no further effect on the worker. `voice_assist` (the last active one): voice features stop and the data they kept is deleted in the same transaction (the worker's clips, spoken questions with their transcripts; stored audio queued for deletion); a question in flight is not transcribed. `benefit_tracking`: an active worker returns to `draft` (re-consent to re-activate). `enrollment` cannot be withdrawn (409 `withdrawal_not_supported`; request erasure). Idempotent.",
    )
    fun withdraw(@PathVariable id: UUID, @PathVariable consentId: UUID): WithdrawResponse =
        consents.withdraw(id, consentId).also { if (it.consent.purpose == "benefit_tracking") eligibility.recompute(id) }      // the next screen shows that it has stopped
}

@RestController
@Tag(name = "Enrollment", description = "Form XXVII enrollments with the board, office numbers, approval and the receipt SMS.")
@SecurityRequirement(name = "bearerAuth")
class EnrollmentController(
    private val enrollments: EnrollmentService, private val receipts: ReceiptService, private val conflicts: ConflictService, private val mapper: ObjectMapper,
    private val eligibility: org.bocw.platform.eligibility.EligibilityRecomputeService,
) {
    @PostMapping("/v1/workers/{id}/enrollments")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create an enrollment (status captured)",
        description = "`board` TS-BOCWWB and `form_code` TS-FORM-XXVII (defaults). `membership_term` 1y | 5y; fees 50 + 12 or 50 + 60 are validated by `MembershipPolicy` (defaults from the term). 409 `enrollment_exists` while another one is open.",
    )
    fun create(@PathVariable id: UUID, @RequestBody req: EnrollmentCreateRequest): EnrollmentResponse = enrollments.create(id, req)

    @GetMapping("/v1/workers/{id}/enrollments")
    @Operation(summary = "List the worker's enrollments")
    fun list(@PathVariable id: UUID): List<EnrollmentView> = enrollments.listForWorker(id)

    @org.springframework.web.bind.annotation.PutMapping("/v1/workers/{id}/card")
    @Operation(
        summary = "Write down what the card says: number, date, 1 or 5 years (staff)",
        description = "Answers the form that is with the board, puts a wrong number or date right, or, with `renewed: true`, for a lapsed card or for somebody only on the NGO's list, starts a new membership. " +
            "409 `registration_no_in_use`; 422 `enrolled_on.not_newer` when a renewal is not after the card before, `term.required` when nothing says for how long.",
    )
    fun card(@PathVariable id: UUID, @RequestBody req: CardRequest): EnrollmentResponse = enrollments.writeCard(id, req).also { eligibility.recompute(id) }      // staff look at the benefits next

    @GetMapping("/v1/enrollments/{id}")
    @Operation(summary = "Get an enrollment")
    fun get(@PathVariable id: UUID): EnrollmentView = enrollments.getById(id)

    @PatchMapping("/v1/enrollments/{id}")
    @Operation(
        summary = "Record office numbers and move the status (version checked)",
        description = VERSION_NOTE + " Transitions: captured -> submitted (nominee shares must add up to 100) -> approved | rejected; approved -> lapsed. " +
            "`approved` needs an application or registration number, sets `enrolled_on` (default today), `valid_until = enrolled_on + term`, `renewal_due_on = valid_until - 30 days` and queues an `eligibility_recompute` job in the same transaction. " +
            "409 `invalid_transition`, `application_no_in_use`.",
    )
    fun patch(@PathVariable id: UUID, @RequestBody req: EnrollmentPatchRequest, @RequestHeader("If-Match", required = false) ifMatch: String?): EnrollmentResponse {
        val r = req.copy(version = IfMatch.resolve(ifMatch, req.version))
        return conflicts.guard("enrollment", id, r.version, mapper.patchOf(r)) { enrollments.patch(id, r) }
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/v1/enrollments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(
        summary = "This form is not going to the board",
        description = "Takes away a form that was filled in and not sent yet, with a `reason` (3-200 characters). 409 `form_sent_already` once it has gone. Audit logged.",
    )
    fun takeBack(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?) = enrollments.takeBack(id, reason)

    @PostMapping("/v1/enrollments/{id}/receipt")
    @Operation(
        summary = "Send the acknowledgement SMS to the worker",
        description = "The SMS holds the acknowledgement (else application) number and the date, in the worker's preferred language (en, te, hi; English otherwise) and nothing else personal. " +
            "409 `no_acknowledgement_yet` before the office numbers exist; 422 `phone_missing`, `consent_required`; the same reference within 10 minutes is answered with `replayed: true` and not sent again; " +
            "429 `receipt_rate_limited` after 5 per day. Audit logged without the phone number.",
    )
    fun receipt(@PathVariable id: UUID): ReceiptResult = receipts.send(id)
}

@RestController
@Tag(name = "Admin", description = "Administrative worker operations.")
@SecurityRequirement(name = "bearerAuth")
class AdminWorkerController(private val workers: WorkerService) {
    @PostMapping("/v1/admin/workers/{id}/erase")
    @Operation(
        summary = "The admin's check, the last of three: erase a worker for good",
        description = "409 `checks_missing` with `missing` until the worker (POST /v1/me/erasure) and a field tech (POST /v1/workers/{id}/erasure/confirm) have agreed; 409 `same_person`. When the family answered for the worker (POST /v1/workers/{id}/erasure/family), another admin has to have approved before (`missing: [first_admin]`). Then soft deletes the worker, dependants and nominees, removes blind indexes and clear-text identifiers, revokes sessions and destroys the worker's data keys " +
            "(all purposes): the remaining ciphertext can never be decrypted again. Needs a `reason`. Idempotent.",
    )
    fun erase(@PathVariable id: UUID, @RequestBody req: EraseRequest): EraseResponse = workers.erase(id, req.reason)
}
