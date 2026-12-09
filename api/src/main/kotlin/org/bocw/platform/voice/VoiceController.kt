package org.bocw.platform.voice

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.Instant
import java.util.UUID
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@Tag(
    name = "Voice",
    description = "Listen (text-to-speech) and spoken questions. On-device TTS first: every phrase and segment carries its text; server clips " +
        "(WAV) are the fallback. Public clips hold only catalog phrases with non-PII parameters and are shared and cacheable; worker clips " +
        "and spoken questions need the worker's `voice_assist` consent. Daily limits answer 429 `voice_rate_limited`.",
)
@SecurityRequirement(name = "bearerAuth")
class VoiceController(private val voice: VoiceService, private val queries: VoiceQueryService) {

    @GetMapping("/v1/voice/phrases")
    @Operation(
        summary = "Phrase manifest for offline prefetch",
        description = "Catalog phrases of one language changed after `since` (all when absent), oldest change first, up to 500 per page (`more` + `cursor`). " +
            "Fixed phrases carry their pre-rendered public clip (`clip.url` presigned, `clip.cache_key_hex` stable: key the phone's cache on it). " +
            "te/hi texts marked `needs_review` are machine placeholders awaiting a native speaker. Any signed-in role.",
    )
    fun phrases(
        @Parameter(description = "en | te | hi (default: Accept-Language, else en)") @RequestParam("lang", required = false) lang: String?,
        @Parameter(description = "ISO instant: only phrases changed after it (the previous `cursor`)") @RequestParam("since", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) since: Instant?,
        @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) acceptLanguage: String?,
    ): PhraseManifest = voice.phrases(lang, acceptLanguage, since)

    @PostMapping("/v1/voice/tts")
    @Operation(
        summary = "Get or request a clip",
        description = "Either `phrase_id` (+ `params` of the phrase's non-PII types: date, number, amount_inr, scheme_code, reason_code, state_chip) for a " +
            "public clip, or `text` for a clip of the worker's own words (workers only, `voice_assist` consent, 403 `voice_assist_consent_required`). " +
            "200 with `url` when the clip is ready; 202 with `retry_after_seconds` while the ml-worker renders it (poll GET /v1/voice/tts/{id}). " +
            "Cache misses count against a daily limit (429 `voice_rate_limited`). Worker clips are served with Cache-Control no-store.",
    )
    fun tts(@RequestBody req: TtsRequest, @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) acceptLanguage: String?): ResponseEntity<ClipView> = voice.tts(req, acceptLanguage)

    @GetMapping("/v1/voice/tts/{id}")
    @Operation(summary = "Clip status", description = "200 for ready and failed clips, 202 while queued. A worker clip is visible only to its worker (404 otherwise).")
    fun clip(@PathVariable id: UUID): ResponseEntity<ClipView> = voice.clip(id)

    @GetMapping("/v1/voice/tts/{id}/audio", produces = ["audio/wav", "application/json"])
    @Operation(
        summary = "Audio of my own worker clip (worker)",
        description = "Worker clips are stored encrypted under the worker's key; this answers the decrypted WAV to that worker only (Cache-Control: no-store). " +
            "404 `clip_not_found` for other callers, public clips (use their presigned `url`) and clips not ready; 410 `clip_unavailable` when the audio is gone.",
    )
    fun clipAudio(@PathVariable id: UUID): ResponseEntity<ByteArray> = voice.audio(id)

    @GetMapping("/v1/me/schemes/{code}/listen")
    @Operation(
        summary = "Listen to one of my schemes (worker)",
        description = "A playlist of phrase segments built from the same eligibility rows as /v1/me/schemes: scheme name, state, unlock date, reason, " +
            "renewal date, amount (and that it is unverified). Parameters are non-PII (dates, amounts, codes), so the clips are public and shared. " +
            "Speak `text` on the device when possible, else play `clip.url`. `clip` is null when the daily synthesis budget is spent. " +
            "ETag + If-None-Match (304). 404 `scheme_not_found` for a scheme not on the worker's list.",
    )
    fun listen(
        @PathVariable code: String,
        @Parameter(description = "en | te | hi (default: Accept-Language, else en)") @RequestParam("lang", required = false) lang: String?,
        @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) acceptLanguage: String?,
        @RequestHeader(HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
    ): ResponseEntity<ListenResponse> = voice.listen(code, lang, acceptLanguage, ifNoneMatch)

    @PostMapping("/v1/voice/queries")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Ask a spoken question (worker)",
        description = "Declare the recording (content type, exact size, SHA-256); answers a presigned PUT bound to them (send exactly `upload.headers`). " +
            "Needs `voice_assist` consent (403 `voice_assist_consent_required`); at most 20 per day (429 `voice_rate_limited`). Audit `voice.query` (ids and language only).",
    )
    fun createQuery(@RequestBody req: VoiceQueryRequest): VoiceQueryView = queries.create(req)

    @PostMapping("/v1/voice/queries/{id}/complete")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(
        summary = "The recording is uploaded",
        description = "Verifies size, type and SHA-256 (409 `upload_missing`, 422 `upload_mismatch` with `state`, 409 `voice_query_expired` after 24 h) and queues " +
            "the transcription. Idempotent. Poll GET /v1/voice/queries/{id}.",
    )
    fun completeQuery(@PathVariable id: UUID): VoiceQueryView = queries.complete(id)

    @GetMapping("/v1/voice/queries/{id}")
    @Operation(
        summary = "Transcript, intent and spoken answer (worker)",
        description = "`intent`: my_schemes | claim_status | renewal | call_ngo | unknown; `action` tells the app where to go; `answer` is a segment to play. " +
            "The audio is deleted once transcribed; the transcript is encrypted under the worker's key and its read is audit logged.",
    )
    fun getQuery(@PathVariable id: UUID): VoiceQueryView = queries.get(id)
}
