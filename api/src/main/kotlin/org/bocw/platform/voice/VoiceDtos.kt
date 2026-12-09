package org.bocw.platform.voice

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.ALWAYS)
data class ClipView(
    val clipId: UUID,
    @field:Schema(description = "public (phrase + non-PII params, shared cache) | worker (the caller's own free text, private)") val scope: String,
    @field:Schema(description = "queued | ready | failed") val status: String,
    val lang: String,
    val voice: String,
    @field:Schema(description = "Audio URL, only when ready. Public clips: presigned GET (cacheable). Worker clips: the api path `/v1/voice/tts/{id}/audio` (stored encrypted; fetch with the bearer token, do not cache: no-store).") val url: String?,
    val expiresAt: Instant?,
    val contentType: String,
    val durationMs: Long?,
    val bytes: Long?,
    val sha256: String?,
    @field:Schema(description = "Public clips: stable cache key (hex HMAC) to key an offline cache on; null for worker clips") val cacheKeyHex: String?,
    @field:Schema(description = "Public clips: the text spoken, for on-device TTS first; null for worker clips") val text: String?,
    @field:Schema(description = "While queued: poll GET /v1/voice/tts/{id} after this many seconds") val retryAfterSeconds: Int?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PhraseEntry(
    val phraseId: String,
    val lang: String,
    val text: String,
    @field:Schema(description = "Parameter name -> type (date | number | amount_inr | scheme_code | reason_code | state_chip); empty for fixed phrases") val paramsSchema: Map<String, String>,
    val version: Int,
    @field:Schema(description = "true for machine placeholder translations (te/hi) awaiting review by a native speaker") val needsReview: Boolean,
    val updatedAt: Instant,
    @field:Schema(description = "The pre-rendered clip of a fixed phrase (null for phrases with parameters or not rendered yet)") val clip: ClipView?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PhraseManifest(
    val lang: String,
    @field:Schema(description = "Pass as `since` to get only later changes; null when the page is empty") val cursor: Instant?,
    @field:Schema(description = "true when more changes follow: call again with `since` = cursor") val more: Boolean,
    val phrases: List<PhraseEntry>,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TtsRequest(
    @field:Schema(description = "A catalog phrase (public clip). Exactly one of phrase_id and text.") val phraseId: String? = null,
    @field:Schema(description = "Values for the phrase's params_schema (non-PII types only)") val params: JsonNode? = null,
    @field:Schema(description = "Free text for a worker-scoped clip (workers only, needs voice_assist consent, max 300 characters)") val text: String? = null,
    @field:Schema(description = "en | te | hi (default: Accept-Language, else en)") val lang: String? = null,
    @field:Schema(description = "Voice id, default `default`") val voice: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ListenSegment(
    val phraseId: String,
    val lang: String,
    val params: Map<String, String>,
    @field:Schema(description = "What to say; speak it on the device when possible, play `clip.url` otherwise") val text: String,
    val needsReview: Boolean,
    @field:Schema(description = "Server clip; null when the daily synthesis budget is spent (use on-device TTS)") val clip: ClipView?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ListenResponse(val schemeCode: String, val lang: String, val segments: List<ListenSegment>)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class VoiceQueryRequest(
    @field:Schema(description = "Audio container, e.g. audio/mp4 (default), audio/ogg, audio/wav") val contentType: String? = null,
    @field:Schema(description = "Exact byte size of the recording (max 2 MB)") val size: Long? = null,
    @field:Schema(description = "Lowercase hex SHA-256 of the recording; the upload is bound to it") val sha256: String? = null,
    @field:Schema(description = "te | hi | en ... when the app knows the spoken language; detected otherwise") val languageHint: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class VoiceUpload(val url: String, @field:Schema(description = "Send exactly these headers with the PUT") val headers: Map<String, String>, val expiresAt: Instant)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.ALWAYS)
data class VoiceQueryView(
    val id: UUID,
    @field:Schema(description = "awaiting_upload | transcribing | done | failed") val status: String,
    val languageHint: String?,
    val detectedLanguage: String?,
    @field:Schema(description = "What the worker said, in the spoken language (only to the worker; audit logged)") val transcript: String?,
    val transcriptEn: String?,
    @field:Schema(description = "my_schemes | claim_status | renewal | call_ngo | unknown") val intent: String?,
    @field:Schema(description = "What the app should do: open_my_schemes | open_claims | open_renewal | call_ngo | none") val action: String?,
    @field:Schema(description = "A spoken answer to play (phrase intent.<intent>)") val answer: ListenSegment?,
    @field:Schema(description = "Only in the create response: where to PUT the recording") val upload: VoiceUpload?,
    val createdAt: Instant,
    val expiresAt: Instant,
)
