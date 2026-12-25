/** claims module (milestone 10): claims against schemes, their status machine, follow-ups and the stale list. */
package org.bocw.platform.claims

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ClaimCreateRequest(
    @field:Schema(description = "Defaults to the caller for a worker") val workerId: UUID? = null,
    @field:Schema(description = "Scheme id or code (one of the two)") val schemeId: UUID? = null,
    val schemeCode: String? = null,
    @field:Schema(description = "Required for staff; a signed-in worker claims for themselves without it", allowableValues = ["worker", "nominee", "dependant"]) val claimantType: String? = null,
    @field:Schema(description = "A nominee or dependant id of THIS worker; omitted (or the worker id) for `worker`") val claimantId: UUID? = null,
    val amountInr: Int? = null,
    val boardRefNo: String? = null,
    @field:Schema(description = "Admins only: creates the claim although the scheme is not `active` for the worker (3-200 characters, audit logged)") val overrideReason: String? = null,
)

/** Body of `PATCH /v1/claims/{id}` and `PATCH /v1/claims/{id}/status` (the latter requires `status`). */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ClaimUpdateRequest(
    @field:Schema(description = "Required: the version last read (or the If-Match header). 409 `version_conflict` when stale.") val version: Int? = null,
    @field:Schema(allowableValues = ["draft", "filed", "under_review", "paid", "rejected"]) val status: String? = null,
    @field:Schema(description = "Required (3-200 characters) when rejecting or reopening a claim") val reason: String? = null,
    val amountInr: Int? = null, val boardRefNo: String? = null,
    @field:Schema(description = "Draft claims only") val claimantType: String? = null,
    @field:Schema(description = "Draft claims only") val claimantId: UUID? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ClaimView(
    val id: UUID, val workerId: UUID, val schemeId: UUID, val schemeCode: String, val claimantType: String, val claimantId: UUID?,
    val filedOn: LocalDate?, val status: String, val amountInr: Int?, val boardRefNo: String?, val lastFollowupAt: Instant?,
    val statusChangedAt: Instant?, val statusReason: String?, val overridden: Boolean, val version: Int, val createdAt: Instant, val updatedAt: Instant,
    @field:Schema(description = "The benefit's English name, for staff") val schemeName: String,
    @field:Schema(description = "Whose claim it is, initials only. Staff lists (`GET /v1/claims`) only") val workerName: String? = null,
    @field:Schema(description = "Staff lists only") val workerDistrict: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ClaimPage(val items: List<ClaimView>, val limit: Int, val offset: Int, val hasMore: Boolean)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class StaleClaim(val claim: ClaimView, val daysOpen: Int, val daysSinceFollowup: Int?)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class StaleClaimPage(val days: Int, val items: List<StaleClaim>, val limit: Int, val offset: Int, val hasMore: Boolean)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FollowupRequest(
    @field:Schema(description = "Free text (max 1000 characters); stored encrypted") val note: String? = null,
    @field:Schema(allowableValues = ["contacted", "no_answer", "documents_requested", "escalated", "status_checked", "other"]) val outcome: String? = null,
    @field:Schema(description = "Optional: when given (or as If-Match) it is checked like any claim write") val version: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FollowupView(
    val id: UUID, val claimId: UUID, val byUser: UUID, val byRole: String, val at: Instant, val outcome: String?, val hasNote: Boolean,
    @field:Schema(description = "Decrypted note; null for admins without `reason` + `view_pii`") val note: String?, val masked: Boolean,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class FollowupResponse(val followup: FollowupView, val claim: ClaimView)
