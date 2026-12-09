package org.bocw.platform.voice

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.capture.MlJobExtension
import org.bocw.platform.capture.MlResultRequest
import org.bocw.platform.capture.JobContent
import org.bocw.platform.capture.MlJobService
import org.bocw.platform.capture.storage.EncryptedObjects
import org.bocw.platform.capture.storage.ObjectDeletions
import org.bocw.platform.capture.storage.ObjectOwner
import org.bocw.platform.capture.storage.S3Storage
import org.bocw.platform.capture.storage.SealOutcome
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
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
 * in the claim response. The ml-worker uploads the audio with a presigned PUT, so it never holds storage credentials; a worker clip goes
 * to the staging key and is sealed under the worker's key here. Question audio is served decrypted through [content].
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
    private val objects: EncryptedObjects,
    private val deletions: ObjectDeletions,
    private val voice: VoiceService,
) : MlJobExtension {
    private val json = ObjectMapper()
    override val kinds: Set<JobKind> = setOf(JobKind.TTS, JobKind.ASR_QUERY)

    private fun uuid(p: JsonNode, field: String): UUID? = runCatching { UUID.fromString(p.path(field).asText()) }.getOrNull()

    private fun invalid(vararg errors: Pair<String, String>) =
        ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))

    // ------------------------------------------------------------------ claim

    override fun claimPayload(job: ClaimedJob, ttl: Duration): JsonNode? = when (job.kind) {
        JobKind.TTS -> uuid(job.payload, "tts_clip_id")?.let { ttsPayload(it, job.payload, ttl) }
        JobKind.ASR_QUERY -> uuid(job.payload, "voice_query_id")?.let { queryPayload(job, it) }
        else -> null
    }

    private fun ttsPayload(clipId: UUID, payload: JsonNode, ttl: Duration): JsonNode? {
        val row = tx.run(RlsContext.system()) { clips.byId(clipId) }
        if (row == null) {
            // the clip was erased after an earlier attempt may already have PUT plaintext audio to its staging key
            discardClipStaging(null, payload, "tts_clip_gone")
            return null
        }
        val clip = row.takeIf { it.status == "queued" } ?: return null
        val text = if (clip.scope == "public") clip.text else runCatching { columns.forRow("tts_clip", clip.id, clip.workerId!!).dec("text_enc", clip.textEnc) }.getOrNull()
        if (text.isNullOrBlank()) {
            // the worker's key is gone (erased) or the row is damaged: nothing to synthesise
            tx.run(RlsContext.system()) { named.update("UPDATE tts_clip SET status = 'failed', updated_at = now() WHERE id = :id AND status = 'queued'", mapOf("id" to clip.id)) }
            discardClipStaging(clip, payload, "tts_clip_failed")
            return null
        }
        // worker clips: the ml-worker PUTs plaintext to the staging key only; the result seals it under the worker's key (public clips stay plain)
        val target = if (clip.scope == "worker") S3Storage.stagingKey(clip.objectKey) else clip.objectKey
        val put = storage.presignInternalPut(target, clip.contentType, ttl)
        return json.createObjectNode().put("tts_clip_id", clip.id.toString()).put("text", text).put("lang", clip.lang).put("voice", clip.voice)
            .put("content_type", clip.contentType).put("put_url", put.url).also { n -> n.set<JsonNode>("put_headers", json.valueToTree(put.headers)) }
    }

    private fun queryPayload(job: ClaimedJob, id: UUID): JsonNode? {
        var withdrawnKey: String? = null
        val row = tx.run(RlsContext.system()) {
            val r = named.query(
                "SELECT language_hint, worker_id, audio_object_key FROM voice_query WHERE id = :id AND deleted_at IS NULL AND status = 'transcribing' AND audio_deleted_at IS NULL FOR UPDATE",
                mapOf("id" to id),
            ) { rs, _ -> Triple(rs.getString(1), rs.getObject(2, UUID::class.java), rs.getString(3)) }.firstOrNull() ?: return@run null
            if (!voice.hasVoiceAssist(r.second)) {
                // voice_assist withdrawn after the question was sent: it is not transcribed, and its audio goes
                named.update("UPDATE voice_query SET status = 'failed', content_dek_enc = NULL, updated_at = now(), version = version + 1 WHERE id = :id", mapOf("id" to id))
                withdrawnKey = r.third
                return@run null
            }
            listOf(r.first)
        }
        withdrawnKey?.let { deleteAudio(id, it) }
        if (row == null) return null
        val out = json.createObjectNode().put("voice_query_id", id.toString()).put("content_path", MlJobService.contentPath(job.id))
        if (row[0] != null) out.put("language_hint", row[0]) else out.putNull("language_hint")
        return out
    }

    /** The decrypted question audio (stored encrypted under the worker's key) for the ml-worker holding the lease. */
    override fun content(jobId: UUID, payload: JsonNode): JobContent? {
        if (named.queryForObject("SELECT kind FROM job WHERE id = :id", mapOf("id" to jobId), String::class.java) != JobKind.ASR_QUERY.wire) return null
        val id = uuid(payload, "voice_query_id") ?: return null
        val row = tx.run(RlsContext.system()) {
            named.query(
                """SELECT worker_id, audio_object_key, content_dek_enc, content_type FROM voice_query
                   WHERE id = :id AND deleted_at IS NULL AND status = 'transcribing' AND audio_deleted_at IS NULL AND content_dek_enc IS NOT NULL""", mapOf("id" to id),
            ) { rs, _ -> listOf(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getBytes(3), rs.getString(4)) }.firstOrNull()
        } ?: return null
        val bytes = objects.open(row[1] as String, row[2] as ByteArray, queryOwner(row[0] as UUID, id)) ?: return null
        return JobContent(bytes, row[3] as String)
    }

    // ------------------------------------------------------------------ result

    override fun applyResult(jobId: UUID, payload: JsonNode, req: MlResultRequest) {
        val kind = named.queryForObject("SELECT kind FROM job WHERE id = :id", mapOf("id" to jobId), String::class.java)
        when (kind) {
            JobKind.TTS.wire -> applyTts(jobId, uuid(payload, "tts_clip_id") ?: throw invalid("job" to "bad_payload"), payload, req)
            else -> applyQuery(jobId, uuid(payload, "voice_query_id") ?: throw invalid("job" to "bad_payload"), req)
        }
    }

    private fun applyTts(jobId: UUID, clipId: UUID, payload: JsonNode, req: MlResultRequest) {
        val r = req.tts ?: throw invalid("tts" to "required_for_tts_job")
        val errors = mutableListOf<Pair<String, String>>()
        if (r.engine.isBlank() || r.engine.length > 100) errors += "tts.engine" to "invalid"
        if (r.bytes !in 1..10_000_000) errors += "tts.bytes" to "out_of_range"
        if (!Regex("^[0-9a-f]{64}$").matches(r.sha256)) errors += "tts.sha256" to "invalid"
        if (r.durationMs !in 0..600_000) errors += "tts.duration_ms" to "out_of_range"
        if (errors.isNotEmpty()) throw invalid(*errors.toTypedArray())
        val pre = tx.run(RlsContext.system()) { clips.byId(clipId) }
        if (pre != null && pre.status != "ready" && !r.mime.equals(pre.contentType, ignoreCase = true)) throw invalid("tts.mime" to "does_not_match_presigned_type")
        // a worker clip arrives as plaintext in the staging key: seal it under the worker's key (outside the row lock: network I/O)
        var sealed: SealOutcome.Sealed? = null
        var mismatch = false
        var erased = false
        if (pre != null && pre.status != "ready" && pre.scope == "worker") {
            try {
                when (val o = objects.sealStaged(pre.objectKey, r.bytes, r.sha256, clipOwner(pre.workerId!!, pre.id))) {
                    is SealOutcome.Sealed -> sealed = o
                    is SealOutcome.Rejected -> mismatch = true
                }
            } catch (e: CryptoException) {
                erased = true   // the worker was erased meanwhile: nothing may be stored for them
            }
        }
        var committed = false
        if (!mismatch) tx.run(RlsContext.system()) {
            val clip = clips.byIdForUpdate(clipId)
            if (clip == null || clip.status == "ready" || erased) {
                if (erased && clip != null) named.update("UPDATE tts_clip SET status = 'failed', updated_at = now() WHERE id = :id AND status = 'queued'", mapOf("id" to clipId))
                queue.complete(jobId, evenIfRequeued = true); return@run
            }
            if (clip.scope == "worker") {
                val s = sealed
                if (s == null) { mismatch = true; return@run }
                named.update(
                    """UPDATE tts_clip SET status = 'ready', engine = :engine, bytes = :bytes, sha256 = :sha, duration_ms = :dur, object_key = :key, content_dek_enc = :dek,
                              updated_at = now(), version = version + 1 WHERE id = :id""",
                    mapOf("engine" to r.engine, "bytes" to r.bytes, "sha" to s.sha256Hex, "dur" to r.durationMs, "key" to s.storageKey, "dek" to s.dekEnc, "id" to clipId),
                )
                committed = true
            } else {
                // the object must really be there and be what the worker says it uploaded (the PUT was not bound to length or digest)
                val o = storage.head(clip.objectKey)
                if (o == null || o.size != r.bytes || (o.sha256Hex != null && !o.sha256Hex.equals(r.sha256, ignoreCase = true))) { mismatch = true; return@run }
                named.update(
                    """UPDATE tts_clip SET status = 'ready', engine = :engine, bytes = :bytes, sha256 = :sha, duration_ms = :dur, updated_at = now(), version = version + 1 WHERE id = :id""",
                    mapOf("engine" to r.engine, "bytes" to r.bytes, "sha" to r.sha256, "dur" to r.durationMs, "id" to clipId),
                )
            }
            queue.complete(jobId, evenIfRequeued = true)
        }
        sealed?.let { s -> if (committed) objects.discardStaging(pre!!.objectKey, "tts_sealed") else objects.discardSealed(s.storageKey) }
        // the clip is gone (erased: its deletion job may have run before the ml-worker's PUT) or its worker was erased: the plaintext goes now
        if (!committed && (pre == null || erased)) discardClipStaging(pre, payload, "tts_clip_gone")
        if (mismatch) {
            val outcome = queue.fail(jobId, "uploaded audio missing or does not match the result")
            if (outcome?.dead == true) onDead(DeadJob(jobId, JobKind.TTS, null, payload, "audio mismatch"))
        }
    }

    /**
     * Deletes the plaintext staging copy a worker clip's ml-worker PUT may have left (now, else through the retried `object_delete` job).
     * The key comes from the clip row, or from the job payload when the row is gone; public clips have none.
     */
    private fun discardClipStaging(clip: ClipRow?, payload: JsonNode, reason: String) {
        val key = if (clip != null) {
            if (clip.scope != "worker") return
            S3Storage.stagingKey(S3Storage.baseKey(clip.objectKey))
        } else {
            payload.path("staging_key").asText("").takeIf { it.startsWith(S3Storage.STAGING_PREFIX + "tts/w/") } ?: return
        }
        if (runCatching { storage.delete(key) }.isFailure) deletions.enqueueNow(listOf(key), reason, withRelatives = false)
    }

    private fun clipOwner(workerId: UUID, clipId: UUID) = ObjectOwner(KeyOwner.worker(workerId), KeyPurpose.WORKER_DATA, "tts_clip", clipId)
    private fun queryOwner(workerId: UUID, queryId: UUID) = ObjectOwner(KeyOwner.worker(workerId), KeyPurpose.WORKER_DATA, "voice_query", queryId)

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
            // content_dek_enc = NULL: the audio's object key is dropped with the transcription, so the stored object is unreadable even
            // before (or if) its deletion succeeds
            named.update(
                """UPDATE voice_query SET status = 'done', content_dek_enc = NULL, transcript_enc = :orig, transcript_en_enc = :en, detected_language = :lang, confidence = :conf, intent = :intent,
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

    /**
     * The question's audio is not kept once transcribed (or once the job died). Its object key is already gone (content_dek_enc nulled), so
     * the object is unreadable; deletion is tried now and, if the store is unavailable, queued as a retried `object_delete` job.
     */
    private fun deleteAudio(queryId: UUID, key: String) {
        if (runCatching { storage.delete(key) }.isSuccess) {
            tx.run(RlsContext.system()) { named.update("UPDATE voice_query SET audio_deleted_at = now() WHERE id = :id AND audio_deleted_at IS NULL", mapOf("id" to queryId)) }
        } else {
            deletions.enqueueNow(listOf(key), "voice_query_transcribed")
        }
    }

    override fun onDead(job: DeadJob) {
        when (job.kind) {
            JobKind.TTS -> uuid(job.payload, "tts_clip_id")?.let { id ->
                val clip = tx.run(RlsContext.system()) {
                    named.update("UPDATE tts_clip SET status = 'failed', updated_at = now() WHERE id = :id AND status = 'queued'", mapOf("id" to id))
                    clips.byId(id)
                }
                // a ready clip's staging copy was already removed when it was sealed
                if (clip?.status != "ready") discardClipStaging(clip, job.payload, "tts_clip_dead")
            }
            JobKind.ASR_QUERY -> uuid(job.payload, "voice_query_id")?.let { id ->
                val key = tx.run(RlsContext.system()) {
                    named.query(
                        "UPDATE voice_query SET status = 'failed', content_dek_enc = NULL, updated_at = now() WHERE id = :id AND status = 'transcribing' RETURNING audio_object_key", mapOf("id" to id),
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
class VoiceErasure(private val named: NamedParameterJdbcTemplate) : WorkerErasureHook, org.bocw.platform.enrollment.ConsentWithdrawalHook {
    /**
     * Withdrawing `voice_assist` removes what it allowed: the worker's clips and spoken questions (transcripts, audio) go as on erasure, the
     * worker's keys stay. In-flight jobs find their rows failed or gone and stop (no transcription, no audio kept).
     */
    override fun onWithdrawn(workerId: UUID, purpose: String): List<String> =
        if (purpose == "voice_assist") eraseVoice(workerId, "consent_withdrawn") else emptyList()

    override fun eraseWorker(workerId: UUID): List<String> = eraseVoice(workerId, "erasure")

    private fun eraseVoice(workerId: UUID, reason: String): List<String> {
        // keys are returned for the queued deletion (with their base and staging relatives); the objects are already unreadable (worker key shredded)
        val keys = named.query("SELECT object_key FROM tts_clip WHERE worker_id = :w", mapOf("w" to workerId)) { rs, _ -> rs.getString(1) } +
            named.query("SELECT audio_object_key FROM voice_query WHERE worker_id = :w", mapOf("w" to workerId)) { rs, _ -> rs.getString(1) }
        named.update("DELETE FROM tts_clip WHERE worker_id = :w", mapOf("w" to workerId))
        named.update(
            """UPDATE voice_query SET transcript_enc = NULL, transcript_en_enc = NULL, audio_deleted_at = coalesce(audio_deleted_at, now()),
                      status = CASE WHEN status IN ('awaiting_upload', 'transcribing') THEN 'failed' ELSE status END,
                      deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, :reason), updated_at = now(), version = version + 1
               WHERE worker_id = :w""",
            mapOf("w" to workerId, "reason" to reason),
        )
        named.update("UPDATE voice_query SET content_dek_enc = NULL WHERE worker_id = :w", mapOf("w" to workerId))
        return keys
    }
}
