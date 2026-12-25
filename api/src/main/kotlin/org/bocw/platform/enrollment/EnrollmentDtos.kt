package org.bocw.platform.enrollment

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.bocw.shared.validation.Severity
import org.bocw.shared.validation.ValidationIssue

/** A validation finding. Never contains the offending value. `related_id` is set for duplicate warnings (id of the other worker, visible to the caller only). */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class IssueDto(val field: String, val code: String, val severity: String, val message: String, val relatedId: UUID? = null) {
    companion object {
        fun of(i: ValidationIssue, related: UUID? = null) = IssueDto(i.field, i.code, if (i.severity == Severity.ERROR) "error" else "warning", i.message, related)
    }
}

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerDetail(
    val id: UUID, val regionId: UUID, val status: String, val version: Int,
    @field:Schema(description = "true: personal values are masked (admin view without `reason`)") val masked: Boolean,
    val fullName: String, val phone: String?, val aadhaarLast4: String?, val rationCardNo: String?,
    val dob: LocalDate?, val ageDeclared: Int?, val birthYear: Int?, val gender: String?, val fatherOrHusband: String?,
    val permanentAddress: String?, val presentAddress: String?, val presentDistrict: String?, val currentSiteId: UUID?,
    val employerName: String?, val employerAddress: String?, val trade: String?, val workDurationValue: Int?, val workDurationUnit: String?,
    val bankAccount: String?, val bankName: String?, val bankBranch: String?, val bankVillageTown: String?, val ifsc: String?,
    val hasJanashreeBima: Boolean?, val hasAamAadmiBima: Boolean?, val hasAarogyasri: Boolean?, val isMigrant: Boolean,
    val originVillageTown: String?, val originDistrict: String?, val originState: String?, val migrationNotesEn: String?,
    val preferredLanguage: String?, val photoObjectKey: String?,
    @field:Schema(description = "Purposes with an active (not withdrawn) consent of the worker") val consents: List<String>,
    val createdAt: Instant, val updatedAt: Instant,
)

/** Response of create / patch / from-form: the record, non-blocking warnings and (from-form) the created children. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerWriteResponse(
    val worker: WorkerDetail,
    val warnings: List<IssueDto> = emptyList(),
    val dependants: List<DependantView>? = null,
    val nominees: List<NomineeView>? = null,
    val enrollment: EnrollmentView? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerListItem(
    val id: UUID, val regionId: UUID, val displayName: String, val presentDistrict: String?, val status: String,
    val trade: String?, val aadhaarLast4: String?, val version: Int, val createdAt: Instant,
    val currentSiteId: UUID? = null,
    @field:Schema(description = "Who wrote the current state: tech_capture, tech_typed, admin_direct, admin_override, self_service, import") val recordSource: String? = null,
    @field:Schema(description = "Renewal due date of the approved enrollment, if any") val renewalDueOn: LocalDate? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerPage(
    val items: List<WorkerListItem>, val limit: Int, val offset: Int, val hasMore: Boolean,
    @field:Schema(description = "Opaque keyset cursor for the next page (send as `cursor`); null on the last page") val nextCursor: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SocialCategoryResponse(val workerId: UUID, val socialCategory: String?)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EraseRequest(val reason: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EraseResponse(
    val workerId: UUID,
    @field:io.swagger.v3.oas.annotations.media.Schema(description = "Data keys destroyed now: the worker's and those of bundles linked to the worker (0 on a repeat)") val keysDestroyed: Int,
    val erased: Boolean = true,
    @field:io.swagger.v3.oas.annotations.media.Schema(description = "Stored objects (scans, audio, worker clips, photo; with their staging copies) queued for deletion by a retried background job. They are already unreadable: their keys were destroyed first.") val objectsQueued: Int = 0,
)

// ------------------------------------------------------------------ dependants

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class DependantRequest(
    val fullName: String? = null, val relation: String? = null,
    @field:Schema(description = "Age on `captured_on` (the form records age, not date of birth)") val age: Int? = null,
    val capturedOn: LocalDate? = null, val dob: LocalDate? = null, val gender: String? = null,
    val isStudent: Boolean? = null, val schoolClass: String? = null, val disability: Boolean? = null,
    @field:Schema(description = "Required on PATCH: the version last read") val version: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class DependantView(
    val id: UUID, val workerId: UUID, val fullName: String, val relation: String, val ageAtCapture: Int?, val capturedOn: LocalDate,
    val dob: LocalDate?, val gender: String?, val isStudent: Boolean?, val schoolClass: String?, val disability: Boolean?,
    @field:Schema(description = "Under 18 today (age at capture rolled forward); a guardian consent is recorded for minors") val isMinor: Boolean?,
    val version: Int, val masked: Boolean,
    @field:Schema(description = "Years today: from the date of birth, or the age at capture rolled forward") val age: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class DependantResponse(val dependant: DependantView, val warnings: List<IssueDto> = emptyList())

// ------------------------------------------------------------------ nominees

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class NomineeRequest(
    val dependantId: UUID? = null, val fullName: String? = null, val fatherOrHusband: String? = null, val age: Int? = null,
    val relation: String? = null, val phone: String? = null,
    @field:Schema(description = "Share in percent, at most 2 decimals; defaults to 100 for the only nominee") val sharePercent: BigDecimal? = null,
    val isMinor: Boolean? = null, val guardianName: String? = null, val bankAccount: String? = null, val ifsc: String? = null,
    @field:Schema(description = "Required on PATCH: the version last read") val version: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class NomineesReplaceRequest(
    val nominees: List<NomineeRequest> = emptyList(),
    @field:Schema(description = "Required on PUT: the nominee-set `version` last read (GET nominees); 409 `version_conflict` when stale") val version: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class NomineeView(
    val id: UUID, val workerId: UUID, val dependantId: UUID?, val fullName: String, val fatherOrHusband: String?, val age: Int?, val relation: String,
    val phone: String?, val sharePercent: BigDecimal, val isMinor: Boolean, val guardianName: String?, val bankAccount: String?, val ifsc: String?,
    val version: Int, val masked: Boolean,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class NomineeResponse(val nominee: NomineeView, val warnings: List<IssueDto> = emptyList())

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class NomineesResponse(
    val nominees: List<NomineeView>, val warnings: List<IssueDto> = emptyList(),
    @field:Schema(description = "Version of the whole nominee set: send it as `version` (or If-Match) with the replace-all PUT") val version: Int = 0,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class NomineeValidationResponse(val valid: Boolean, val errors: List<IssueDto>, val warnings: List<IssueDto>)

// ------------------------------------------------------------------ consent

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ConsentRequest(
    @field:Schema(allowableValues = ["enrollment", "benefit_tracking", "research", "voice_assist"]) val purpose: String? = null,
    val noticeVersion: String? = null, val language: String? = null,
    @field:Schema(allowableValues = ["thumbprint_on_form", "voice_recorded", "app_tap"]) val method: String? = null,
    val evidenceKey: String? = null,
    @field:Schema(description = "When the consent was given (device time, ISO-8601); defaults to now; not in the future") val givenAt: Instant? = null,
    @field:Schema(description = "Set when a guardian consents on behalf of a dependant under 18 (`given_by` becomes `guardian_for_minor`)") val dependantId: UUID? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ConsentView(
    val id: UUID, val workerId: UUID, val purpose: String, val noticeVersion: String, val language: String, val givenAt: Instant, val method: String,
    val evidenceKey: String?, val withdrawnAt: Instant?, val givenBy: String, val dependantId: UUID?, val version: Int,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WithdrawResponse(val consent: ConsentView, @field:Schema(description = "Worker status after the withdrawal (benefit_tracking withdrawal moves an active worker to draft)") val workerStatus: String)

// ------------------------------------------------------------------ enrollment

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EnrollmentCreateRequest(
    val board: String? = null, val formCode: String? = null,
    @field:Schema(allowableValues = ["1y", "5y"]) val membershipTerm: String? = null,
    @field:Schema(description = "Defaults to 50; only 50 is accepted") val registrationFeeInr: Int? = null,
    @field:Schema(description = "Defaults from the term: 12 (1y) or 60 (5y)") val membershipFeeInr: Int? = null,
    val feePaidOn: LocalDate? = null, val declaredOn: LocalDate? = null, val declaredPlace: String? = null,
    @field:Schema(allowableValues = ["signature", "thumb_impression"]) val signatureType: String? = null,
    @field:Schema(allowableValues = ["photos", "ration", "voter_id", "aadhaar", "other_id"]) val documentsAttached: List<String>? = null,
    val captureBundleId: UUID? = null, val applicationNo: String? = null, val acknowledgementNo: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EnrollmentPatchRequest(
    @field:Schema(description = "The version last read (409 `version_conflict` when stale)") val version: Int? = null,
    @field:Schema(allowableValues = ["captured", "submitted", "approved", "rejected", "lapsed"]) val status: String? = null,
    val applicationNo: String? = null, val registrationNo: String? = null, val acknowledgementNo: String? = null,
    @field:Schema(description = "Approval date; defaults to today when approving") val enrolledOn: LocalDate? = null,
    val membershipTerm: String? = null, val feePaidOn: LocalDate? = null, val declaredOn: LocalDate? = null, val declaredPlace: String? = null,
    val signatureType: String? = null, val documentsAttached: List<String>? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CardRequest(
    val registrationNo: String? = null, @field:Schema(description = "The day of the approval or of the renewal, as on the card") val approvedOn: LocalDate? = null,
    @field:Schema(allowableValues = ["1y", "5y"], description = "Needed for somebody without a form; otherwise as on the form before") val membershipTerm: String? = null,
    @field:Schema(description = "The card was renewed: a new membership starts. Without it the number, the date and the term of the current card are put right") val renewed: Boolean = false,
    @field:Schema(description = "Only put the current or last card right, also while a form is on its way to the board: that form stays as it is. 409 `no_card_yet`") val right: Boolean = false,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EnrollmentView(
    val id: UUID, val workerId: UUID, val board: String, val formCode: String, val applicationNo: String?, val registrationNo: String?, val acknowledgementNo: String?,
    val membershipTerm: String, val registrationFeeInr: Int?, val membershipFeeInr: Int?, val feePaidOn: LocalDate?, val declaredOn: LocalDate?, val declaredPlace: String?,
    val signatureType: String?, val documentsAttached: List<String>, val enrolledOn: LocalDate?, val validUntil: LocalDate?, val renewalDueOn: LocalDate?,
    val captureBundleId: UUID?, val status: String, val version: Int, val createdAt: Instant,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EnrollmentResponse(val enrollment: EnrollmentView, val warnings: List<IssueDto> = emptyList())

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ReceiptResult(
    val enrollmentId: UUID, val referenceNo: String, val language: String,
    @field:Schema(description = "true when an SMS was handed to the sender by this call") val smsSent: Boolean,
    @field:Schema(description = "true when the same reference was already sent recently: nothing was sent again") val replayed: Boolean,
    val sentAt: Instant,
)
