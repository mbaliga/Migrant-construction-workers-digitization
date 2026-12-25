package support.ankita.api.model

import kotlinx.serialization.Serializable

@Serializable
data class ClaimView(
    val id: String,
    val workerId: String,
    val schemeId: String,
    val schemeCode: String,
    val claimantType: String,
    val claimantId: String? = null,
    val filedOn: String? = null,
    val status: String,
    val amountInr: Int? = null,
    val boardRefNo: String? = null,
    val lastFollowupAt: String? = null,
    val statusChangedAt: String? = null,
    val statusReason: String? = null,
    val overridden: Boolean = false,
    val version: Int,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    /** For staff: the benefit in English, and whose claim it is (initials), in a list. */
    val schemeName: String = "",
    val workerName: String? = null,
    val workerDistrict: String? = null,
)

@Serializable data class ClaimPage(val items: List<ClaimView>, val limit: Int, val offset: Int, val hasMore: Boolean)

@Serializable
data class ClaimCreateRequest(
    val workerId: String,
    val schemeCode: String,
    /** worker, nominee or dependant. No default: one would not be sent (ApiJson.encodeDefaults), and the server asks for it. */
    val claimantType: String,
    val claimantId: String? = null,
)

/** The next step of a claim. The amount and the board's number come with `paid`, a reason with `rejected`. */
@Serializable data class ClaimStepBody(val version: Int, val status: String, val reason: String? = null, val amountInr: Int? = null, val boardRefNo: String? = null)
