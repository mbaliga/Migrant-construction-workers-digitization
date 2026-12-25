package org.bocw.platform.capture

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

private const val STATUS_DOC = "received | awaiting_upload | processing | extracted | needs_review | accepted"

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "Body of POST /v1/bundles (documentation of the signed JSON; the server reads the raw text). payload_hash = SHA-256 hex of the canonical JSON of this body WITHOUT payload_hash and signature; signature = base64 DER ECDSA over the 32 raw hash bytes (docs/signing.md).")
data class BundleCreateRequest(
    @field:Schema(description = "Client-generated UUIDv7 (idempotency key)") val id: UUID,
    val shiftId: UUID? = null,
    val workerId: UUID? = null,
    @field:Schema(description = "Device clock, ISO-8601 UTC ending in Z", example = "2026-01-05T04:30:00Z") val capturedAt: String,
    val lat: java.math.BigDecimal, val lng: java.math.BigDecimal, val gpsAccuracyM: java.math.BigDecimal,
    @field:Schema(description = "Lowercase hex SHA-256 of the canonical envelope") val payloadHash: String,
    @field:Schema(description = "Base64 ASN.1 DER ECDSA P-256 / SHA-256 signature over the raw payload_hash bytes") val signature: String,
    val manifest: BundleManifestRequest,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class BundleManifestRequest(
    val scans: List<ScanRequest>? = null,
    val voiceNotes: List<VoiceRequest>? = null,
    val fields: List<TypedFieldRequest>? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ScanRequest(
    val id: UUID,
    @field:Schema(example = "bocw_form_page1", description = "bocw_form_page1 / bocw_form_page2 are OCR'd with template ts_form_xxvii; other types are stored only") val docType: String,
    val sha256: String,
    @field:Schema(allowableValues = ["image/jpeg", "image/png", "image/webp"]) val contentType: String,
    val size: Long,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class VoiceRequest(
    val id: UUID, val durationS: Double, val sha256: String, val size: Long,
    val languageHint: String? = null,
    @field:Schema(description = "Defaults to audio/mp4") val contentType: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TypedFieldRequest(val fieldKey: String, val value: String, @field:Schema(allowableValues = ["typed", "corrected"]) val source: String)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class UploadTarget(
    @field:Schema(allowableValues = ["scan", "voice_note"]) val kind: String,
    val id: UUID,
    val method: String = "PUT",
    val url: String,
    @field:Schema(description = "Send exactly these headers with the PUT (they are signed)") val headers: Map<String, String>,
    val expiresAt: Instant,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class BundleSummary(
    val id: UUID,
    @field:Schema(description = STATUS_DOC) val status: String,
    val reviewStatus: String,
    val version: Int,
    val capturedAt: Instant,
    val receivedAt: Instant?,
    val workerId: UUID?,
    val shiftId: UUID?,
    val sigVerified: Boolean?,
    val scanCount: Int,
    val voiceNoteCount: Int,
    @field:Schema(description = "Why the form is not a worker's record yet, after somebody or the server tried: `duplicate_phone`, `consent_missing`, `validation_failed`, ... Never a value from the form") val recordProblem: String? = null,
    @field:Schema(description = "Employee code of the field tech who filled it in") val techCode: String? = null,
    val district: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FormRecordRequest(
    @field:Schema(description = "Somebody who has a record already: the form is added to it, and nothing in the record is changed. Leave it out to make a new record") val workerId: UUID? = null,
    @field:Schema(description = "With `worker_id`: somebody has looked at both and says it is the same person, although the name or the age is another one (409 `person_differs` otherwise)") val samePerson: Boolean = false,
    @field:Schema(description = "Without `worker_id`: somebody else uses this mobile too. Both sign in with a code by SMS and then the last digits of their card, or their PIN") val sharedPhone: Boolean = false,
    @field:Schema(description = "Without `worker_id`, after 409 `maybe_listed`: they are none of the people with a record and the same name (`listed`), nor the one in another district (`other_district`)") val notListed: Boolean = false,
    @field:Schema(description = "After 409 `maybe_listed` with `more`: the last digits of their card number, to list only the people it fits") val cardEnds: String? = null,
    @field:Schema(description = "After 409 `said_before`: look for the earlier record by another spelling of the name, the mobile they had, or the card number. Answers 409 `maybe_listed`, `other_district` or `said_before` with `looked`") val lookFor: String? = null,
    @field:Schema(description = "With `worker_id`, after 409 `old_mobile`: they still have the mobile in the record (`keep`), or not any more (`gone`: it is taken out, whoever has it is signed out, and the answer says `staff_code`)", allowableValues = ["keep", "gone"]) val oldMobile: String? = null,
    @field:Schema(description = "The version of the form that was looked at: 409 `version_conflict` when it has changed since") val version: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class FormRecordResponse(
    val bundle: BundleSummary,
    val workerId: UUID,
    @field:Schema(description = "false when the form was added to a record that was there already, or had been finished before") val created: Boolean,
    @field:Schema(description = "`phone`: the worker signs in with a code to their mobile. `staff_code`: no mobile of their own, staff give them a sign-in code, and they make a PIN", allowableValues = ["phone", "staff_code"]) val signIn: String,
    @field:Schema(description = "With `shared_phone`: the others on this mobile whom the caller may see. They too need their card's last digits or their PIN after the SMS code now, so somebody without both needs a code from staff") val sharesWith: List<UUID>? = null,
    @field:Schema(description = "False when nothing new goes to the board: they have a form on its way, or a card that need not be renewed yet") val newForm: Boolean? = null,
    @field:Schema(description = "The record belonged to another district and has moved to the one of this form: its name") val movedTo: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class BundleCreatedResponse(
    val bundle: BundleSummary,
    @field:Schema(description = "Presigned PUT URLs for every file still awaiting upload (a repeated POST returns fresh ones)") val uploads: List<UploadTarget>,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class BundlePage(val items: List<BundleSummary>, val limit: Int, val offset: Int, val hasMore: Boolean)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class UploadFileState(
    val kind: String, val id: UUID,
    @field:Schema(
        description = "`retry`: a worker was attached while the file was being encrypted; call again (the upload is kept).",
        allowableValues = ["uploaded", "missing", "size_mismatch", "content_type_mismatch", "hash_mismatch", "hash_unverifiable", "retry"],
    ) val state: String,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class BundleEraseRequest(val reason: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class BundleEraseResponse(
    val bundleId: UUID,
    @field:Schema(description = "Bundle data keys destroyed now (0 on a repeat)") val keysDestroyed: Int,
    @field:Schema(description = "Stored objects (with their staging copies) queued for deletion; deleted by a retried background job") val objectsQueued: Int,
    val erased: Boolean = true,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class UploadsCompleteResponse(val bundleId: UUID, val status: String, val allUploaded: Boolean, val files: List<UploadFileState>, val jobsEnqueued: Int)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ScanDto(val id: UUID, val docType: String, val page: Int?, val uploadStatus: String, val ocrStatus: String, val ocrEngine: String?)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class VoiceNoteDto(
    val id: UUID, val durationS: Double?, val uploadStatus: String, val asrStatus: String, val asrEngine: String?,
    val detectedLanguage: String?, val asrConfidence: Double?, val transcriptOrig: String?, val transcriptEn: String?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class FieldDto(
    val fieldKey: String,
    @field:Schema(description = "Decrypted value. null for worker.social_category unless the caller has view_social_category (then `restricted` is true), or when the worker's data was erased (`erased`)") val value: String?,
    val valueEn: String?,
    @field:Schema(allowableValues = ["ocr", "typed", "corrected"]) val source: String,
    val confidence: Double?,
    @field:Schema(description = "confidence below the configured threshold and nobody has confirmed or corrected it yet") val needsConfirmation: Boolean,
    val confirmedBy: UUID?,
    val script: String?,
    val bbox: List<Double>?,
    val restricted: Boolean? = null,
    val erased: Boolean? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SuggestionDto(
    val voiceNoteId: UUID, val type: String, val value: JsonNode?, val confidence: Double?,
    @field:Schema(description = "Canonical field this fact would fill, when there is one") val fieldKey: String?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class BundleDetail(
    val id: UUID,
    @field:Schema(description = STATUS_DOC) val status: String,
    @field:Schema(allowableValues = ["pending", "auto_ok", "needs_review", "accepted"]) val reviewStatus: String,
    val version: Int,
    val techId: UUID, val workerId: UUID?, val shiftId: UUID?,
    val capturedAt: Instant, val receivedAt: Instant?, val sigVerified: Boolean?,
    val confidenceThreshold: Double,
    val scans: List<ScanDto>, val voiceNotes: List<VoiceNoteDto>,
    val fields: List<FieldDto>,
    @field:Schema(description = "Facts extracted from voice notes. Suggestions only: nothing here is a field value until a human confirms it") val suggestions: List<SuggestionDto>,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FieldPatchItem(
    val fieldKey: String,
    @field:Schema(description = "New value (stored with source `corrected`, confirmed by the caller). Omit to just confirm the current value") val value: String? = null,
    val confirm: Boolean? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FieldsPatchRequest(
    @field:Schema(description = "The bundle `version` the client last saw; 409 `version_conflict` when it is stale") val version: Int,
    val fields: List<FieldPatchItem> = emptyList(),
    @field:Schema(description = "Mark the bundle accepted (only when processing finished and no field still needs confirmation)") val accept: Boolean? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FieldsPatchResponse(
    val bundleId: UUID, val version: Int, val status: String, val reviewStatus: String,
    val updatedFieldKeys: List<String>, val unconfirmedCount: Int,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AttachWorkerRequest(val workerId: UUID, val samePerson: Boolean = false)
