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

/** A server TTS clip (`ClipView`). Public clips have a presigned absolute `url`; worker clips an api path needing the bearer token. */
@Serializable
data class ClipView(
    val clipId: String? = null,
    val scope: String? = null,
    val status: String? = null,
    val url: String? = null,
    val expiresAt: String? = null,
    val contentType: String? = null,
    val durationMs: Long? = null,
    val text: String? = null,
)

/** One spoken segment of a scheme: say [text] on the device when possible, play [clip] otherwise. */
@Serializable
data class ListenSegment(
    val phraseId: String,
    val lang: String? = null,
    val text: String,
    val needsReview: Boolean = false,
    val clip: ClipView? = null,
)

/** `GET /v1/me/schemes/{code}/listen`: the fallback when on-device speech lacks the language. */
@Serializable
data class ListenResponse(
    val schemeCode: String,
    val lang: String,
    val segments: List<ListenSegment> = emptyList(),
) {
    /** Clips ready to play without credentials (presigned, absolute), in order. */
    fun playableUrls(): List<String> = segments.mapNotNull { it.clip?.url?.takeIf { u -> u.startsWith("https://") || u.startsWith("http://") } }
}

