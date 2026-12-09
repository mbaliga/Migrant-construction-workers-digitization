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
)

@Serializable data class ClaimPage(val items: List<ClaimView>, val limit: Int, val offset: Int, val hasMore: Boolean)

@Serializable
data class ClaimCreateRequest(
    val workerId: String,
    val schemeCode: String,
    val claimantType: String = "worker",
    val claimantId: String? = null,
)
