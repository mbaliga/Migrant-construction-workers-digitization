package support.ankita.api.model

import kotlinx.serialization.Serializable

@Serializable
data class SchemeChip(
    val schemeCode: String,
    val name: String,
    val benefitType: String? = null,
    val amountInr: Int? = null,
    val amountIsPlaceholder: Boolean = true,
    val needsVerification: Boolean = true,
    val stateChip: String,
    val state: String,
    val unlocksOn: String? = null,
    val reason: String = "",
    val reasonCode: String? = null,
    val claimInProgress: Boolean = false,
    val renewalDue: Boolean = false,
    val renewalDueOn: String? = null,
    val validUntil: String? = null,
    val nomineeDisplay: List<NomineeDisplay> = emptyList(),
)

@Serializable data class NomineeDisplay(val name: String, val relation: String, val sharePercent: Double)

/** `GET /v1/me/schemes/{code}/listen`: server-rendered clips, the fallback when on-device speech lacks the language. */
@Serializable
data class ListenPlaylist(
    val lang: String? = null,
    val items: List<ListenClip> = emptyList(),
    val expiresAt: String? = null,
)

@Serializable data class ListenClip(val url: String, val durationMs: Long? = null, val phraseId: String? = null)
