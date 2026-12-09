package org.bocw.platform.voice

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.capture.MlJobExtension
import org.bocw.platform.capture.MlResultRequest
import org.bocw.platform.capture.storage.S3Storage
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.WorkerErasureHook
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.DeadJob
import org.bocw.platform.jobs.JobHandler
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/**
 * The api side of the ml-worker contract for `tts` and `asr_query` (docs/BUILD_BRIEF.md; golden samples docs/contracts/voice_job_claim,
 * tts_result, asr_query_result). The `job` row holds ids only: clip text (public, or decrypted worker text) and presigned URLs exist only
 * in the claim response. The ml-worker uploads the audio with a presigned PUT, so it never holds storage credentials.
 */
@Component
class VoiceMlJobs(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val queue: JobQueue,
    private val storage: S3Storage,
    private val clips: TtsClips,
    private val columns: EncryptedColumns,
    private val audit: AuditService,
) : MlJobExtension {
    private val json = ObjectMapper()
    override val kinds: Set<JobKind> = setOf(JobKind.TTS, JobKind.ASR_QUERY)

    private fun uuid(p: JsonNode, field: String): UUID? = runCatching { UUID.fromString(p.path(field).asText()) }.getOrNull()

    private fun invalid(vararg errors: Pair<String, String>) =
        ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))

    // ------------------------------------------------------------------ claim

    override fun claimPayload(job: ClaimedJob, ttl: Duration): JsonNode? = when (job.kind) {
        JobKind.TTS -> uuid(job.payload, "tts_clip_id")?.let { ttsPayload(it, ttl) }
        JobKind.ASR_QUERY -> uuid(job.payload, "voice_query_id")?.let { queryPayload(it, ttl) }
        else -> null
    }

    private fun ttsPayload(clipId: UUID, ttl: Duration): JsonNode? {
        val clip = tx.run(RlsContext.system()) { clips.byId(clipId) }?.takeIf { it.status == "queued" } ?: return null
        val text = if (clip.scope == "public") clip.text else runCatching { columns.forRow("tts_clip", clip.id, clip.workerId!!).dec("text_enc", clip.textEnc) }.getOrNull()
        if (text.isNullOrBlank()) {
            // the worker's key is gone (erased) or the row is damaged: nothing to synthesise
            tx.run(RlsContext.system()) { named.update("UPDATE tts_clip SET status = 'failed', updated_at = now() WHERE id = :id AND status = 'queued'", mapOf("id" to clip.id)) }
            return null
        }
        val put = storage.presignInternalPut(clip.objectKey, clip.contentType, ttl)
        return json.createObjectNode().put("tts_clip_id", clip.id.toString()).put("text", text).put("lang", clip.lang).put("voice", clip.voice)
            .put("content_type", clip.contentType).put("put_url", put.url).also { n -> n.set<JsonNode>("put_headers", json.valueToTree(put.headers)) }
    }

    private fun queryPayload(id: UUID, ttl: Duration): JsonNode? {
        val row = tx.run(RlsContext.system()) {
            named.query(
                "SELECT audio_object_key, language_hint FROM voice_query WHERE id = :id AND deleted_at IS NULL AND status = 'transcribing' AND audio_deleted_at IS NULL", mapOf("id" to id),
            ) { rs, _ -> rs.getString(1) to rs.getString(2) }.firstOrNull()
        } ?: return null
        val out = json.createObjectNode().put("voice_query_id", id.toString()).put("audio_url", storage.presignGet(row.first, ttl))
        if (row.second != null) out.put("language_hint", row.second) else out.putNull("language_hint")
        return out
    }

    // ------------------------------------------------------------------ result

    override fun applyResult(jobId: UUID, payload: JsonNode, req: MlResultRequest) {
        val kind = named.queryForObject("SELECT kind FROM job WHERE id = :id", mapOf("id" to jobId), String::class.java)
        when (kind) {
            JobKind.TTS.wire -> applyTts(jobId, uuid(payload, "tts_clip_id") ?: throw invalid("job" to "bad_payload"), req)
            else -> applyQuery(jobId, uuid(payload, "voice_query_id") ?: throw invalid("job" to "bad_payload"), req)
        }
    }

    private fun applyTts(jobId: UUID, clipId: UUID, req: MlResultRequest) {
        val r = req.tts ?: throw invalid("tts" to "required_for_tts_job")
        val errors = mutableListOf<Pair<String, String>>()
        if (r.engine.isBlank() || r.engine.length > 100) errors += "tts.engine" to "invalid"
        if (r.bytes !in 1..10_000_000) errors += "tts.bytes" to "out_of_range"
        if (!Regex("^[0-9a-f]{64}$").matches(r.sha256)) errors += "tts.sha256" to "invalid"
        if (r.durationMs !in 0..600_000) errors += "tts.duration_ms" to "out_of_range"
        if (errors.isNotEmpty()) throw invalid(*errors.toTypedArray())
        var mismatch = false
        tx.run(RlsContext.system()) {
            val clip = clips.byIdForUpdate(clipId)
            if (clip == null || clip.status == "ready") { queue.complete(jobId, evenIfRequeued = true); return@run }
            if (!r.mime.equals(clip.contentType, ignoreCase = true)) throw invalid("tts.mime" to "does_not_match_presigned_type")
            // the object must really be there and be what the worker says it uploaded (the PUT was not bound to length or digest)
            val o = storage.head(clip.objectKey)
            if (o == null || o.size != r.bytes || (o.sha256Hex != null && !o.sha256Hex.equals(r.sha256, ignoreCase = true))) { mismatch = true; return@run }
            named.update(
                """UPDATE tts_clip SET status = 'ready', engine = :engine, bytes = :bytes, sha256 = :sha, duration_ms = :dur, updated_at = now(), version = version + 1 WHERE id = :id""",
                mapOf("engine" to r.engine, "bytes" to r.bytes, "sha" to r.sha256, "dur" to r.durationMs, "id" to clipId),
            )
            queue.complete(jobId, evenIfRequeued = true)
        }
        if (mismatch) {
            val outcome = queue.fail(jobId, "uploaded audio missing or does not match the result")
            if (outcome?.dead == true) onDead(DeadJob(jobId, JobKind.TTS, null, json.createObjectNode().put("tts_clip_id", clipId.toString()), "audio mismatch"))
        }
    }

    private fun applyQuery(jobId: UUID, queryId: UUID, req: MlResultRequest) {
        val asr = req.asr ?: throw invalid("asr" to "required_for_asr_query_job")
        val errors = mutableListOf<Pair<String, String>>()
        if (asr.engine.isBlank() || asr.engine.length > 100) errors += "asr.engine" to "invalid"
        if (asr.detectedLanguage.isBlank() || asr.detectedLanguage.length > 16) errors += "asr.detected_language" to "invalid"
        if (asr.transcriptOrig.length > 20_000 || asr.transcriptEn.length > 20_000) errors += "asr.transcript" to "too_long"
        if (!asr.confidence.isFinite() || asr.confidence < 0.0 || asr.confidence > 1.0) errors += "asr.confidence" to "out_of_range"
        if (errors.isNotEmpty()) throw invalid(*errors.toTypedArray())
        var audioKey: String? = null
        var intent: String? = null
        tx.run(RlsContext.system()) {
            val row = named.query("SELECT worker_id, audio_object_key, status FROM voice_query WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to queryId)) { rs, _ ->
                Triple(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3))
            }.firstOrNull()
            if (row == null || row.third == "done") { queue.complete(jobId, evenIfRequeued = true); return@run }
            val rc = columns.forRow("voice_query", queryId, row.first)
            intent = IntentMatcher.match(asr.transcriptEn, asr.transcriptOrig)
            named.update(
                """UPDATE voice_query SET status = 'done', transcript_enc = :orig, transcript_en_enc = :en, detected_language = :lang, confidence = :conf, intent = :intent,
                          engine = :engine, updated_at = now(), version = version + 1 WHERE id = :id""",
                mapOf(
                    "orig" to rc.enc("transcript_enc", asr.transcriptOrig), "en" to rc.enc("transcript_en_enc", asr.transcriptEn), "lang" to asr.detectedLanguage,
                    "conf" to asr.confidence, "intent" to intent, "engine" to asr.engine, "id" to queryId,
                ),
            )
            queue.complete(jobId, evenIfRequeued = true)
            audioKey = row.second
        }
        audioKey?.let { deleteAudio(queryId, it) }
        if (intent != null) audit.recordAs(AuditActor.SYSTEM, "voice.query.transcribed", "voice_query", queryId, detail = mapOf("job_id" to jobId.toString(), "lang" to asr.detectedLanguage))
    }

    /** The question's audio is not kept once transcribed (or once the job died). Best effort; the S3 lifecycle rule on vq/ is the backstop. */
    private fun deleteAudio(queryId: UUID, key: String) {
        if (runCatching { storage.delete(key) }.isSuccess) {
            tx.run(RlsContext.system()) { named.update("UPDATE voice_query SET audio_deleted_at = now() WHERE id = :id AND audio_deleted_at IS NULL", mapOf("id" to queryId)) }
        }
    }

    override fun onDead(job: DeadJob) {
        when (job.kind) {
            JobKind.TTS -> uuid(job.payload, "tts_clip_id")?.let { id ->
                tx.run(RlsContext.system()) { named.update("UPDATE tts_clip SET status = 'failed', updated_at = now() WHERE id = :id AND status = 'queued'", mapOf("id" to id)) }
            }
            JobKind.ASR_QUERY -> uuid(job.payload, "voice_query_id")?.let { id ->
                val key = tx.run(RlsContext.system()) {
                    named.query(
                        "UPDATE voice_query SET status = 'failed', updated_at = now() WHERE id = :id AND status = 'transcribing' RETURNING audio_object_key", mapOf("id" to id),
                    ) { rs, _ -> rs.getString(1) }.firstOrNull()
                }
                key?.let { deleteAudio(id, it) }
            }
            else -> Unit
        }
    }
}

/**
 * Pre-renders every fixed phrase (no parameters) of the catalog in the configured languages: on deploy (application ready) and whenever a
 * phrase or a scheme name changes (V75 triggers queue a deduplicated `tts_prerender` job). Live synthesis is then only needed for
 * phrases with parameters (dates, amounts).
 */
@Component
class TtsPrerender(
    private val tx: RlsTransactions,
    private val catalog: PhraseCatalog,
    private val clips: TtsClips,
    private val queue: JobQueue,
    private val props: VoiceProperties,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override val kinds: Set<JobKind> = setOf(JobKind.TTS_PRERENDER)

    @EventListener(ApplicationReadyEvent::class)
    fun onDeploy() {
        if (props.prerenderOnStartup) runCatching { queue.enqueue(JobKind.TTS_PRERENDER, mapOf("reason" to "deploy"), dedupeKey = "tts_prerender") }
            .onFailure { log.warn("tts prerender enqueue failed type={}", it.javaClass.simpleName) }
    }

    /** Returns the number of clips newly queued. */
    fun renderMissing(): Int = tx.run(RlsContext.system()) {
        var queued = 0
        catalog.staticPhrases(props.languages).forEach { p ->
            val before = clips.byKey(clips.publicKey(p, emptyMap(), TtsClips.DEFAULT_VOICE))
            if (before == null) {
                clips.ensurePublic(p, emptyMap(), TtsClips.DEFAULT_VOICE, null, Budget.NONE)
                queued++
            }
        }
        queued
    }

    override fun handle(job: ClaimedJob) {
        val n = renderMissing()
        log.info("tts prerender queued={}", n)
    }
}

/** Worker erasure: worker-scoped clips are deleted (rows and audio), spoken questions lose transcript and audio. */
@Component
class VoiceErasure(private val named: NamedParameterJdbcTemplate) : WorkerErasureHook {
    override fun eraseWorker(workerId: UUID): List<String> {
        val keys = named.query("SELECT object_key FROM tts_clip WHERE worker_id = :w", mapOf("w" to workerId)) { rs, _ -> rs.getString(1) } +
            named.query("SELECT audio_object_key FROM voice_query WHERE worker_id = :w", mapOf("w" to workerId)) { rs, _ -> rs.getString(1) }
        named.update("DELETE FROM tts_clip WHERE worker_id = :w", mapOf("w" to workerId))
        named.update(
            """UPDATE voice_query SET transcript_enc = NULL, transcript_en_enc = NULL, audio_deleted_at = coalesce(audio_deleted_at, now()),
                      status = CASE WHEN status IN ('awaiting_upload', 'transcribing') THEN 'failed' ELSE status END,
                      deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), updated_at = now(), version = version + 1
               WHERE worker_id = :w""",
            mapOf("w" to workerId),
        )
        return keys
    }
}
