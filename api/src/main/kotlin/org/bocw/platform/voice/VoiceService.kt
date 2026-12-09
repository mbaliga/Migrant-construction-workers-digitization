package org.bocw.platform.voice

import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import java.util.UUID
import org.bocw.platform.capture.storage.EncryptedObjects
import org.bocw.platform.capture.storage.ObjectOwner
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.eligibility.SchemeChip
import org.bocw.platform.eligibility.SchemesService
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * Phrase manifest, TTS clips and listen playlists. Public clips never carry personal data (phrase + non-PII params), so they are shared
 * by everyone and may be cached on phones; worker clips (free text) are stored encrypted under the worker's key and served decrypted by the api to their worker only, behind `voice_assist` consent.
 * On-device TTS comes first in the apps: every segment carries its `text`, the server clip is the fallback.
 */
@Service
class VoiceService(
    private val tx: RlsTransactions,
    private val named: NamedParameterJdbcTemplate,
    private val catalog: PhraseCatalog,
    private val clips: TtsClips,
    private val schemes: SchemesService,
    private val props: VoiceProperties,
    private val mapper: com.fasterxml.jackson.databind.ObjectMapper,
    private val objects: EncryptedObjects,
) {
    companion object {
        const val MANIFEST_PAGE = 500
    }

    /** [explicit] when given (must be supported), else the best supported Accept-Language, else en. */
    fun resolveLang(explicit: String?, acceptLanguage: String?): String {
        if (!explicit.isNullOrBlank()) {
            val l = explicit.trim().lowercase()
            if (l !in props.languages) throw PhraseCatalog.invalid("lang", "lang.unsupported")
            return l
        }
        val ranges = runCatching { Locale.LanguageRange.parse(acceptLanguage ?: "") }.getOrDefault(emptyList())
        return ranges.sortedByDescending { it.weight }.map { it.range.lowercase().substringBefore('-') }.firstOrNull { it in props.languages } ?: "en"
    }

    /** Inside a transaction: does the worker hold an active `voice_assist` consent of their own? */
    fun hasVoiceAssist(workerId: UUID): Boolean = named.queryForObject(
        "SELECT count(*) FROM consent WHERE worker_id = :w AND purpose = 'voice_assist' AND given_by = 'self' AND withdrawn_at IS NULL AND deleted_at IS NULL",
        mapOf("w" to workerId), Int::class.java,
    )!! > 0

    fun requireVoiceAssist(workerId: UUID) {
        if (!hasVoiceAssist(workerId)) throw ForbiddenException("The worker has not consented to voice assistance", "voice_assist_consent_required")
    }

    // ------------------------------------------------------------------ manifest

    fun phrases(lang: String?, acceptLanguage: String?, since: Instant?): PhraseManifest {
        CurrentActor.require()
        val l = resolveLang(lang, acceptLanguage)
        return tx.runAsCurrent {
            val rows = catalog.changedSince(l, since, MANIFEST_PAGE + 1)
            val page = rows.take(MANIFEST_PAGE)
            val entries = page.map { (p, at) ->
                val clip = if (p.paramsSchema.isEmpty()) clips.byKey(clips.publicKey(p, emptyMap(), TtsClips.DEFAULT_VOICE)) else null
                PhraseEntry(p.phraseId, p.lang, p.text, p.paramsSchema, p.version, p.needsReview, at, clip?.let(clips::view))
            }
            PhraseManifest(l, page.lastOrNull()?.second, rows.size > MANIFEST_PAGE, entries)
        }
    }

    // ------------------------------------------------------------------ tts

    fun tts(req: TtsRequest, acceptLanguage: String?): ResponseEntity<ClipView> {
        val actor = CurrentActor.requireNotEmulated()
        val voice = (req.voice?.trim()?.lowercase() ?: TtsClips.DEFAULT_VOICE).also { if (!TtsClips.VOICE.matches(it)) throw PhraseCatalog.invalid("voice", "voice.invalid") }
        val lang = resolveLang(req.lang, acceptLanguage)
        if ((req.phraseId == null) == (req.text == null)) throw PhraseCatalog.invalid("phrase_id", "phrase_id_or_text_required")
        val clip = if (req.text != null) {
            if (actor.role != Role.WORKER) throw ForbiddenException("Only a worker may synthesise their own free text", "worker_only")
            val text = req.text.trim()
            if (text.isEmpty() || text.length > props.workerTextMaxLength) throw PhraseCatalog.invalid("text", "text.length")
            tx.runAsCurrent {
                requireVoiceAssist(actor.subject)
                clips.ensureWorker(actor.subject, text, lang, voice, actor.subject, Budget.STRICT)!!
            }
        } else {
            val id = req.phraseId!!.trim()
            if (!PhraseCatalog.PHRASE_ID.matches(id) || id.length > 80) throw PhraseCatalog.invalid("phrase_id", "phrase_id.invalid")
            tx.runAsCurrent {
                val phrase = catalog.findOrEnglish(id, lang) ?: throw NotFoundException("Phrase not found", "phrase_not_found")
                clips.ensurePublic(phrase, catalog.canonicalParams(phrase, req.params), voice, actor.subject, Budget.STRICT)!!
            }
        }
        return respond(clip)
    }

    fun clip(id: UUID): ResponseEntity<ClipView> {
        val actor = CurrentActor.require()
        val clip = tx.runAsCurrent { clips.byId(id) } ?: throw NotFoundException("Clip not found", "clip_not_found")
        // a worker clip is the worker's own: staff do not listen to it through this endpoint
        if (clip.scope == "worker" && !(actor.role == Role.WORKER && actor.subject == clip.workerId)) throw NotFoundException("Clip not found", "clip_not_found")
        return respond(clip)
    }

    /**
     * The decrypted audio of the caller's own worker clip (stored encrypted under the worker's key). 404 for anyone else, for public clips
     * (use their presigned URL) and for clips not ready; 410 `clip_unavailable` when the object is gone or the worker was erased.
     */
    fun audio(id: UUID): ResponseEntity<ByteArray> {
        val actor = CurrentActor.require(Role.WORKER)
        val clip = tx.runAsCurrent { clips.byId(id) }
            ?.takeIf { it.scope == "worker" && it.workerId == actor.subject && it.status == "ready" }
            ?: throw NotFoundException("Clip not found", "clip_not_found")
        val dek = clip.contentDekEnc ?: throw ApiException(HttpStatus.GONE, "clip_unavailable", "The clip is no longer available")
        val bytes = try {
            objects.open(clip.objectKey, dek, ObjectOwner(KeyOwner.worker(actor.subject), KeyPurpose.WORKER_DATA, "tts_clip", clip.id))
        } catch (e: CryptoException) {
            null
        } ?: throw ApiException(HttpStatus.GONE, "clip_unavailable", "The clip is no longer available")
        tx.runAsCurrent { clips.touch(listOf(clip.id)) }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(clip.contentType)).body(bytes)
    }

    private fun respond(clip: ClipRow): ResponseEntity<ClipView> {
        if (clip.status == "ready") tx.runAsCurrent { clips.touch(listOf(clip.id)) }
        val view = clips.view(clip)
        val cc = if (clip.scope == "worker") CacheControl.noStore() else CacheControl.noCache().cachePrivate()
        val b = if (clip.status == "queued") ResponseEntity.status(HttpStatus.ACCEPTED).header(HttpHeaders.RETRY_AFTER, view.retryAfterSeconds.toString()) else ResponseEntity.ok()
        return b.cacheControl(cc).body(view)
    }

    // ------------------------------------------------------------------ listen

    /** The playlist for one of the caller's schemes, from the same rows as `/v1/me/schemes`. */
    fun listen(code: String, lang: String?, acceptLanguage: String?, ifNoneMatch: String?): ResponseEntity<ListenResponse> {
        val actor = CurrentActor.require(Role.WORKER)
        val l = resolveLang(lang, acceptLanguage)
        val chip = schemes.chipsWithoutNominees(actor.subject, listOf(l)).firstOrNull { it.schemeCode == code }
            ?: throw NotFoundException("Scheme not found", "scheme_not_found")
        val spec = segmentsFor(chip)
        val segments = tx.runAsCurrent { spec.mapNotNull { (id, params) -> segment(id, params, l, actor.subject) } }
        val etag = etagOf(l, chip, segments)
        val cc = CacheControl.noCache().cachePrivate()
        if (ifNoneMatch != null && ifNoneMatch.split(',').map { it.trim().removePrefix("W/") }.any { it == etag }) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(etag).cacheControl(cc).header(HttpHeaders.VARY, "Accept-Language, Authorization").build()
        }
        tx.runAsCurrent { clips.touch(segments.mapNotNull { s -> s.clip?.takeIf { it.status == "ready" }?.clipId }) }
        return ResponseEntity.ok().eTag(etag).cacheControl(cc).header(HttpHeaders.VARY, "Accept-Language, Authorization").body(ListenResponse(code, l, segments))
    }

    /** Scheme name, state, the unlock date, the reason, renewal and amount, as (phrase_id, params). Only non-PII parameters. */
    private fun segmentsFor(c: SchemeChip): List<Pair<String, Map<String, String>>> = buildList {
        add("scheme.${c.schemeCode}" to emptyMap())
        add("state.${c.stateChip}" to emptyMap())
        if (c.stateChip == "unlocks_on" && c.unlocksOn != null) add("listen.unlocks_on" to mapOf("date" to c.unlocksOn.toString()))
        c.reasonCode?.takeIf { it in PhraseCatalog.REASON_CODES }?.let { add("reason.$it" to emptyMap()) }
        if (c.renewalDue && c.validUntil != null) add("listen.renew_by" to mapOf("date" to c.validUntil.toString()))
        if (c.amountInr != null) {
            add("listen.amount" to mapOf("amount" to c.amountInr.toString()))
            if (c.amountIsPlaceholder) add("listen.amount_unverified" to emptyMap())
        }
    }

    /** Inside a transaction. Null when the phrase is not in the catalog (in any language). */
    fun segment(phraseId: String, params: Map<String, String>, lang: String, creator: UUID): ListenSegment? {
        val phrase = catalog.findOrEnglish(phraseId, lang) ?: return null
        val canon = catalog.canonicalParams(phrase, mapper.valueToTree(params))
        val clip = clips.ensurePublic(phrase, canon, TtsClips.DEFAULT_VOICE, creator, Budget.SOFT)
        return ListenSegment(phrase.phraseId, phrase.lang, canon, catalog.render(phrase, canon), phrase.needsReview, clip?.let(clips::view))
    }

    private fun etagOf(lang: String, chip: SchemeChip, segments: List<ListenSegment>): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun put(s: Any?) { md.update((s?.toString() ?: "~").toByteArray()); md.update(0) }
        put(lang); put(chip.schemeCode); put(chip.stateChip)
        segments.forEach { s -> put(s.phraseId); put(s.lang); put(s.text); put(s.params); put(s.clip?.clipId); put(s.clip?.status) }
        return "\"" + md.digest().take(12).joinToString("") { "%02x".format(it) } + "\""
    }
}
