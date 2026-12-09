package org.bocw.platform.voice

import com.fasterxml.jackson.databind.ObjectMapper
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.capture.storage.S3Storage
import org.bocw.platform.common.TooManyRequestsException
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.shared.id.Uuid7
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/** One `tts_clip` row. [text] only for public clips (non-PII by construction); worker clips keep their text encrypted. */
class ClipRow(
    val id: UUID, val scope: String, val workerId: UUID?, val cacheKey: ByteArray, val phraseId: String?, val text: String?, val textEnc: ByteArray?,
    val lang: String, val voice: String, val objectKey: String, val contentType: String, val status: String, val bytes: Long?, val sha256: String?,
    val durationMs: Long?, val version: Int, val contentDekEnc: ByteArray? = null,
)

/** What the in-call rate limit does when the caller's daily synthesis budget is spent. */
enum class Budget { STRICT, SOFT, NONE }

/**
 * The `tts_clip` store. Cache key = HMAC-SHA256 under the blind-index key (domain `tts_clip`) over
 * `v1|public|phrase_id|phrase_version|canonical params|lang|voice|engine_label` or `v1|worker|worker_id|lang|voice|engine_label|text`, so
 * neither the key nor the object name (`tts/public/<hex>.wav`, `tts/w/<worker_id>/<hex>.wav`) carries clear text. A miss inserts a queued
 * clip and a `tts` job for the ml-worker; the phrase version in the key means an edited phrase gets a new clip instead of stale audio.
 * Call inside a transaction.
 */
@Component
class TtsClips(
    private val named: NamedParameterJdbcTemplate,
    private val blind: BlindIndex,
    private val columns: EncryptedColumns,
    private val queue: JobQueue,
    private val storage: S3Storage,
    private val props: VoiceProperties,
    private val catalog: PhraseCatalog,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    companion object {
        const val CONTENT_TYPE = "audio/wav"
        const val DEFAULT_VOICE = "default"
        val VOICE = Regex("^[a-z0-9_-]{1,20}$")
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun audioPath(clipId: UUID) = "/v1/voice/tts/$clipId/audio"
        private const val COLS = "id, scope, worker_id, cache_key, phrase_id, text, text_enc, lang, voice, object_key, content_type, status, bytes, sha256, duration_ms, version, content_dek_enc"
    }

    private fun map(rs: ResultSet) = ClipRow(
        rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3, UUID::class.java), rs.getBytes(4), rs.getString(5), rs.getString(6), rs.getBytes(7),
        rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12), rs.getLong(13).takeUnless { rs.wasNull() }, rs.getString(14),
        rs.getLong(15).takeUnless { rs.wasNull() }, rs.getInt(16), rs.getBytes(17),
    )

    fun publicKey(phrase: Phrase, params: Map<String, String>, voice: String): ByteArray =
        blind.hash("tts_clip", "v1|public|${phrase.phraseId}|${phrase.version}|${catalog.canonicalString(params)}|${phrase.lang}|$voice|${props.engineLabel}")

    fun workerKey(workerId: UUID, text: String, lang: String, voice: String): ByteArray =
        blind.hash("tts_clip", "v1|worker|$workerId|$lang|$voice|${props.engineLabel}|$text")

    fun byId(id: UUID): ClipRow? = named.query("SELECT $COLS FROM tts_clip WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id)) { rs, _ -> map(rs) }.firstOrNull()

    fun byIdForUpdate(id: UUID): ClipRow? = named.query("SELECT $COLS FROM tts_clip WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ -> map(rs) }.firstOrNull()

    fun byKey(key: ByteArray): ClipRow? = named.query("SELECT $COLS FROM tts_clip WHERE cache_key = :k AND deleted_at IS NULL", mapOf("k" to key)) { rs, _ -> map(rs) }.firstOrNull()

    /** The public clip of [phrase] with [params] (already canonical), created and queued on a miss. Null when a SOFT budget is spent. */
    fun ensurePublic(phrase: Phrase, params: Map<String, String>, voice: String, creator: UUID?, budget: Budget): ClipRow? {
        val key = publicKey(phrase, params, voice)
        byKey(key)?.let { return requeueIfFailed(it, creator, budget) }
        if (!withinBudget(creator, budget)) return null
        val id = UUID.fromString(Uuid7.generate())
        val text = catalog.render(phrase, params)
        return insert(
            id, key, "tts/public/${hex(key)}.wav", creator,
            MapSqlParameterSource().addValue("scope", "public").addValue("worker", null).addValue("phrase", phrase.phraseId).addValue("pv", phrase.version)
                .addValue("params", mapper.writeValueAsString(params)).addValue("text", text).addValue("enc", null).addValue("lang", phrase.lang).addValue("voice", voice),
        )
    }

    /** A clip of free text for one worker (scope worker, text encrypted under the worker's key). */
    fun ensureWorker(workerId: UUID, text: String, lang: String, voice: String, creator: UUID, budget: Budget): ClipRow? {
        val key = workerKey(workerId, text, lang, voice)
        byKey(key)?.let { return requeueIfFailed(it, creator, budget) }
        if (!withinBudget(creator, budget)) return null
        val id = UUID.fromString(Uuid7.generate())
        val enc = columns.forRow("tts_clip", id, workerId).enc("text_enc", text)
        return insert(
            id, key, "tts/w/$workerId/${hex(key)}.wav", creator,
            MapSqlParameterSource().addValue("scope", "worker").addValue("worker", workerId).addValue("phrase", null).addValue("pv", null)
                .addValue("params", null).addValue("text", null).addValue("enc", enc).addValue("lang", lang).addValue("voice", voice),
        )
    }

    private fun insert(id: UUID, key: ByteArray, objectKey: String, creator: UUID?, p: MapSqlParameterSource): ClipRow {
        val inserted = named.query(
            """INSERT INTO tts_clip (id, scope, worker_id, cache_key, phrase_id, phrase_version, params, text, text_enc, lang, voice, engine_label, object_key, content_type, status, created_by)
               VALUES (:id, :scope, :worker, :key, :phrase, :pv, CAST(:params AS jsonb), :text, :enc, :lang, :voice, :label, :obj, :ct, 'queued', :creator)
               ON CONFLICT (cache_key) DO NOTHING RETURNING id""",
            p.addValue("id", id).addValue("key", key).addValue("label", props.engineLabel).addValue("obj", objectKey).addValue("ct", CONTENT_TYPE).addValue("creator", creator),
        ) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
        if (inserted != null) enqueue(id, if (p.getValue("scope") == "worker") S3Storage.stagingKey(objectKey) else null)
        return byKey(key)!!
    }

    /**
     * [stagingKey]: worker clips only. Kept in the job so the plaintext the ml-worker PUT there can still be deleted when the clip row is gone
     * (the worker was erased while the job was in flight). Ids and a keyed hash only: never the text.
     */
    private fun enqueue(clipId: UUID, stagingKey: String?) {
        val payload = buildMap { put("tts_clip_id", clipId.toString()); stagingKey?.let { put("staging_key", it) } }
        val job = queue.enqueue(JobKind.TTS, payload, dedupeKey = "tts:$clipId", maxAttempts = 3)
        named.update("UPDATE tts_clip SET job_id = :j WHERE id = :id", mapOf("j" to job, "id" to clipId))
    }

    /** A failed clip asked for again is queued again (counts as a miss). */
    private fun requeueIfFailed(c: ClipRow, creator: UUID?, budget: Budget): ClipRow? {
        if (c.status != "failed") return c
        if (!withinBudget(creator, budget)) return c
        named.update(
            "UPDATE tts_clip SET status = 'queued', staging_cleared_at = NULL, updated_at = now(), version = version + 1 WHERE id = :id AND status = 'failed'", mapOf("id" to c.id),
        )
        enqueue(c.id, if (c.scope == "worker") S3Storage.stagingKey(S3Storage.baseKey(c.objectKey)) else null)
        return byId(c.id)
    }

    /** Daily synthesis budget per caller (misses only). STRICT answers 429 `voice_rate_limited`. */
    private fun withinBudget(creator: UUID?, budget: Budget): Boolean {
        if (budget == Budget.NONE || creator == null) return true
        val since = java.sql.Timestamp.from(Instant.now(clock).minus(Duration.ofDays(1)))
        val used = named.queryForObject("SELECT count(*) FROM tts_clip WHERE created_by = :c AND created_at > :since", mapOf("c" to creator, "since" to since), Int::class.java)!!
        if (used < props.ttsMissesPerDay) return true
        if (budget == Budget.STRICT) throw TooManyRequestsException("Daily voice limit reached", "voice_rate_limited", Duration.ofHours(1).seconds)
        return false
    }

    /** Marks clips as used (for a later clean-up of unused clips); at most once a day per clip. */
    fun touch(ids: Collection<UUID>) {
        if (ids.isEmpty()) return
        named.update("UPDATE tts_clip SET last_used_at = now() WHERE id IN (:ids) AND (last_used_at IS NULL OR last_used_at < now() - interval '1 day')", mapOf("ids" to ids))
    }

    fun view(c: ClipRow): ClipView {
        val ready = c.status == "ready"
        val ttl = Duration.ofSeconds(if (c.scope == "public") props.publicUrlTtlSeconds else props.workerUrlTtlSeconds)
        return ClipView(
            clipId = c.id, scope = c.scope, status = c.status, lang = c.lang, voice = c.voice,
            // worker clips are stored encrypted: the api decrypts them for their worker (GET /v1/voice/tts/{id}/audio, bearer token)
            url = if (!ready) null else if (c.scope == "public") storage.presignPublicGet(c.objectKey, ttl) else audioPath(c.id),
            expiresAt = if (ready) Instant.now(clock).plus(ttl) else null,
            contentType = c.contentType, durationMs = c.durationMs, bytes = c.bytes, sha256 = c.sha256,
            cacheKeyHex = if (c.scope == "public") hex(c.cacheKey) else null,
            text = c.text, retryAfterSeconds = if (c.status == "queued") 5 else null,
        )
    }
}
