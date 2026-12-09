package org.bocw.platform.voice

import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.capture.BundleRequestParser
import org.bocw.platform.capture.storage.EncryptedObjects
import org.bocw.platform.capture.storage.ObjectOwner
import org.bocw.platform.capture.storage.S3Storage
import org.bocw.platform.capture.storage.SealOutcome
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.common.TooManyRequestsException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * Keyword intent matcher for spoken questions (on the English translation, plus a few te/hi words of the original). Deliberately small and
 * explainable; an LLM classifier can replace it behind the same four intents later.
 */
object IntentMatcher {
    val INTENTS = listOf("call_ngo", "renewal", "claim_status", "my_schemes")
    private val RULES: List<Pair<String, List<String>>> = listOf(
        "call_ngo" to listOf("ngo", "call", "talk to", "speak to", "helpline", "help line", "phone", "संस्था", "बात", "సంస్థ", "మాట్లాడ"),
        "renewal" to listOf("renew", "renewal", "expire", "expiry", "validity", "नवीनीकरण", "रिन्यू", "రెన్యువల్", "పునరుద్ధర"),
        "claim_status" to listOf("claim", "application status", "my money", "payment", "दावा", "दावे", "క్లెయిమ్"),
        "my_schemes" to listOf("scheme", "benefit", "eligible", "entitled", "what can i get", "योजना", "योजनाएँ", "लाभ", "పథకా", "ప్రయోజన"),
    )

    fun match(textEn: String?, textOrig: String?): String {
        val hay = listOfNotNull(textEn, textOrig).joinToString(" ").lowercase()
        return RULES.firstOrNull { (_, words) -> words.any { hay.contains(it) } }?.first ?: "unknown"
    }

    fun actionOf(intent: String?): String? = when (intent) {
        null -> null
        "my_schemes" -> "open_my_schemes"
        "claim_status" -> "open_claims"
        "renewal" -> "open_renewal"
        "call_ngo" -> "call_ngo"
        else -> "none"
    }
}

/**
 * A worker's spoken question: create (presigned PUT bound to size + SHA-256) -> complete (verified, `asr_query` job for the ml-worker) ->
 * transcript + intent. Needs `voice_assist` consent; `bocw.voice.queries-per-worker-per-day` per worker (429 `voice_rate_limited`).
 * The audio is deleted as soon as it is transcribed (and by an S3 lifecycle rule on `vq/`); the transcript is encrypted under the worker's
 * key, never logged, never sent to analytics. Audit `voice.query` carries ids and the language only.
 */
@Service
class VoiceQueryService(
    private val tx: RlsTransactions,
    private val named: NamedParameterJdbcTemplate,
    private val storage: S3Storage,
    private val queue: JobQueue,
    private val columns: EncryptedColumns,
    private val voice: VoiceService,
    private val props: VoiceProperties,
    private val audit: AuditService,
    private val clock: Clock,
    private val objects: EncryptedObjects,
) {
    private class Row(
        val id: UUID, val workerId: UUID, val key: String, val contentType: String, val size: Long, val sha256: String, val hint: String?, val status: String,
        val transcriptEnc: ByteArray?, val transcriptEnEnc: ByteArray?, val detected: String?, val intent: String?, val createdAt: Instant, val expiresAt: Instant,
    )

    private val cols = "id, worker_id, audio_object_key, content_type, size_bytes, sha256, language_hint, status, transcript_enc, transcript_en_enc, detected_language, intent, created_at, expires_at"

    private fun load(id: UUID, workerId: UUID, lock: Boolean): Row? = named.query(
        "SELECT $cols FROM voice_query WHERE id = :id AND worker_id = :w AND deleted_at IS NULL" + if (lock) " FOR UPDATE" else "", mapOf("id" to id, "w" to workerId),
    ) { rs, _ ->
        Row(
            rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8),
            rs.getBytes(9), rs.getBytes(10), rs.getString(11), rs.getString(12), rs.getTimestamp(13).toInstant(), rs.getTimestamp(14).toInstant(),
        )
    }.firstOrNull()

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val LANG = Regex("^[a-z]{2,3}$")

    fun create(req: VoiceQueryRequest): VoiceQueryView {
        val actor = CurrentActor.require(Role.WORKER)
        val errors = mutableListOf<Pair<String, String>>()
        val ct = (req.contentType?.trim()?.lowercase() ?: BundleRequestParser.DEFAULT_AUDIO_TYPE)
        if (ct !in BundleRequestParser.AUDIO_TYPES) errors += "content_type" to "content_type.unsupported"
        val size = req.size
        if (size == null || size < 1 || size > props.queryMaxBytes) errors += "size" to "size.out_of_range"
        val sha = req.sha256?.trim()?.lowercase()
        if (sha == null || !HEX64.matches(sha)) errors += "sha256" to "sha256.invalid"
        val hint = req.languageHint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (hint != null && !LANG.matches(hint)) errors += "language_hint" to "language_hint.invalid"
        if (errors.isNotEmpty()) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))

        val id = UUID.fromString(Uuid7.generate())
        val key = "vq/${actor.subject}/$id"
        val now = Instant.now(clock)
        val expires = now.plus(Duration.ofDays(1))
        tx.runAsCurrent {
            voice.requireVoiceAssist(actor.subject)
            // serialise concurrent creates of one worker so the daily count cannot be raced past
            named.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))", mapOf("k" to "voice_query:${actor.subject}"))
            val used = named.queryForObject(
                "SELECT count(*) FROM voice_query WHERE worker_id = :w AND created_at > :since", mapOf("w" to actor.subject, "since" to Timestamp.from(now.minus(Duration.ofDays(1)))), Int::class.java,
            )!!
            if (used >= props.queriesPerWorkerPerDay) throw TooManyRequestsException("Daily limit of spoken questions reached", "voice_rate_limited", Duration.ofHours(1).seconds)
            named.update(
                """INSERT INTO voice_query (id, worker_id, audio_object_key, content_type, size_bytes, sha256, language_hint, status, expires_at, created_at, updated_at, created_by)
                   VALUES (:id, :w, :key, :ct, :size, :sha, :hint, 'awaiting_upload', :exp, :now, :now, :w)""",
                MapSqlParameterSource().addValue("id", id).addValue("w", actor.subject).addValue("key", key).addValue("ct", ct).addValue("size", size)
                    .addValue("sha", sha).addValue("hint", hint).addValue("exp", Timestamp.from(expires)).addValue("now", Timestamp.from(now)),
            )
        }
        // the phone uploads plaintext to the staging key only; complete() seals it under the worker's key
        val put = storage.presignPut(S3Storage.stagingKey(key), ct, size!!, sha!!, Duration.ofSeconds(props.uploadTtlSeconds))
        audit.record("voice.query", "voice_query", id, detail = mapOf("lang" to (hint ?: "auto")))
        return VoiceQueryView(id, "awaiting_upload", hint, null, null, null, null, null, null, VoiceUpload(put.url, put.headers, put.expiresAt), now, expires)
    }

    /**
     * The recording is in storage: verify size, type and digest, encrypt it under the worker's key (a per-object key kept in
     * `content_dek_enc`), then queue the transcription. Idempotent. The row stays locked while sealing (one small file), so concurrent
     * calls cannot seal twice; the plaintext staging copy is deleted after commit.
     */
    fun complete(id: UUID): VoiceQueryView {
        val actor = CurrentActor.require(Role.WORKER)
        var sealed: SealOutcome.Sealed? = null
        var committed = false
        var withdrawnKey: String? = null
        try {
            tx.runAsCurrent {
                val r = load(id, actor.subject, lock = true) ?: throw NotFoundException("Voice query not found", "voice_query_not_found")
                if (r.status != "awaiting_upload") return@runAsCurrent
                if (!voice.hasVoiceAssist(actor.subject)) {
                    // voice_assist was withdrawn after create: nothing is sealed, sent or transcribed; the upload is deleted below
                    named.update("UPDATE voice_query SET status = 'failed', updated_at = now(), version = version + 1 WHERE id = :id", mapOf("id" to id))
                    withdrawnKey = r.key
                    return@runAsCurrent
                }
                if (Instant.now(clock).isAfter(r.expiresAt)) throw ConflictException("The upload window has closed; record the question again", "voice_query_expired")
                val o = storage.head(S3Storage.stagingKey(r.key)) ?: throw ConflictException("The recording has not been uploaded", "upload_missing")
                var problem = when {
                    o.size != r.size -> "size_mismatch"
                    o.contentType != null && !o.contentType.equals(r.contentType, ignoreCase = true) -> "content_type_mismatch"
                    o.sha256Hex != null && !o.sha256Hex.equals(r.sha256, ignoreCase = true) -> "hash_mismatch"
                    else -> null
                }
                if (problem == null) {
                    // the digest is computed from the bytes themselves while sealing
                    when (val out = objects.sealStaged(r.key, r.size, r.sha256, ObjectOwner(KeyOwner.worker(r.workerId), KeyPurpose.WORKER_DATA, "voice_query", r.id))) {
                        is SealOutcome.Sealed -> sealed = out
                        is SealOutcome.Rejected -> problem = out.state
                    }
                }
                if (problem == "missing") throw ConflictException("The recording has not been uploaded", "upload_missing")
                if (problem != null) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "upload_mismatch", "The uploaded recording does not match what was declared", mapOf("state" to problem))
                val s = sealed!!
                val job = queue.enqueue(JobKind.ASR_QUERY, mapOf("voice_query_id" to id.toString()), dedupeKey = "vq:$id", maxAttempts = 3)
                named.update(
                    "UPDATE voice_query SET status = 'transcribing', job_id = :j, audio_object_key = :key, content_dek_enc = :dek, updated_at = now(), version = version + 1 WHERE id = :id",
                    mapOf("j" to job, "id" to id, "key" to s.storageKey, "dek" to s.dekEnc),
                )
            }
            committed = sealed != null
        } finally {
            sealed?.let { s -> if (committed) objects.discardStaging(s.storageKey, "voice_query_sealed") else objects.discardSealed(s.storageKey) }
        }
        withdrawnKey?.let { k ->
            objects.discardStaging(k, "voice_query_consent_withdrawn")
            throw org.bocw.platform.common.ForbiddenException("The worker has not consented to voice assistance", "voice_assist_consent_required")
        }
        return view(id, actor.subject, audited = false)
    }

    fun get(id: UUID): VoiceQueryView {
        val actor = CurrentActor.require(Role.WORKER)
        return view(id, actor.subject, audited = true)
    }

    private fun view(id: UUID, workerId: UUID, audited: Boolean): VoiceQueryView {
        var readTranscript = false
        val out = tx.runAsCurrent {
            val r = load(id, workerId, lock = false) ?: throw NotFoundException("Voice query not found", "voice_query_not_found")
            val rc = columns.forRow("voice_query", r.id, r.workerId)
            val transcript = r.transcriptEnc?.let { runCatching { rc.dec("transcript_enc", it) }.getOrNull() }
            val transcriptEn = r.transcriptEnEnc?.let { runCatching { rc.dec("transcript_en_enc", it) }.getOrNull() }
            readTranscript = transcript != null
            val lang = listOfNotNull(r.detected, r.hint).firstOrNull { it in props.languages } ?: "en"
            val answer = r.intent?.let { voice.segment("intent.$it", emptyMap(), lang, workerId) }
            VoiceQueryView(r.id, r.status, r.hint, r.detected, transcript, transcriptEn, r.intent, IntentMatcher.actionOf(r.intent), answer, null, r.createdAt, r.expiresAt)
        }
        if (audited && readTranscript) audit.record("voice.query.read", "voice_query", id, detail = mapOf("lang" to (out.detectedLanguage ?: "unknown")))
        return out
    }
}
