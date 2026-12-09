package org.bocw.platform.voice

import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.util.UUID
import org.bocw.platform.capture.storage.ObjectDeletions
import org.bocw.platform.capture.storage.S3Storage
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Staging copies deleted by one sweep run. */
data class StagingSweepResult(val queries: Int = 0, val clips: Int = 0, val skipped: Boolean = false)

/**
 * Deletes plaintext staging copies (`incoming/...`) of worker voice audio that no completion will ever seal: spoken questions whose upload
 * window closed (never completed, failed, withdrawn or erased) and failed worker clips (the ml-worker may have PUT before the job died).
 * Runs once no presigned PUT can still write there, and marks each row so it is swept once. Does not rely on the bucket lifecycle rule.
 * One node at a time (advisory lock). Deletion failures are handed to the retried `object_delete` job.
 */
@Component
class VoiceStagingSweep(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val storage: S3Storage,
    private val deletions: ObjectDeletions,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "\${bocw.voice.staging-sweep-cron:0 20 * * * *}", zone = "Asia/Kolkata")
    fun hourly() {
        try {
            sweep()
        } catch (e: Exception) {
            log.warn("voice staging sweep failed type={}", e.javaClass.simpleName)
        }
    }

    fun sweep(): StagingSweepResult {
        val now = clock.instant()
        val result = tx.run(RlsContext.system()) {
            val locked = named.queryForObject("SELECT pg_try_advisory_xact_lock(:k)", mapOf("k" to LOCK_KEY), Boolean::class.java)!!
            if (!locked) return@run StagingSweepResult(skipped = true)
            val queries = named.query(
                "SELECT id, audio_object_key FROM voice_query WHERE staging_cleared_at IS NULL AND expires_at < :now ORDER BY expires_at LIMIT $BATCH FOR UPDATE SKIP LOCKED",
                mapOf("now" to Timestamp.from(now)),
            ) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            val clips = named.query(
                """SELECT id, object_key FROM tts_clip WHERE scope = 'worker' AND status = 'failed' AND staging_cleared_at IS NULL AND updated_at < :before
                   ORDER BY updated_at LIMIT $BATCH FOR UPDATE SKIP LOCKED""",
                mapOf("before" to Timestamp.from(now.minus(CLIP_PUT_GRACE))),
            ) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            discard((queries + clips).map { S3Storage.stagingKey(S3Storage.baseKey(it.second)) })
            if (queries.isNotEmpty()) named.update("UPDATE voice_query SET staging_cleared_at = :now WHERE id IN (:ids)", mapOf("now" to Timestamp.from(now), "ids" to queries.map { it.first }))
            if (clips.isNotEmpty()) named.update("UPDATE tts_clip SET staging_cleared_at = :now WHERE id IN (:ids)", mapOf("now" to Timestamp.from(now), "ids" to clips.map { it.first }))
            StagingSweepResult(queries.size, clips.size)
        }
        if (!result.skipped && result.queries + result.clips > 0) log.info("voice staging sweep queries={} clips={}", result.queries, result.clips)
        return result
    }

    private fun discard(keys: List<String>) {
        val failed = keys.distinct().filter { k -> runCatching { storage.delete(k) }.isFailure }
        if (failed.isNotEmpty()) deletions.enqueue(failed, "voice_staging_sweep", withRelatives = false)
    }

    companion object {
        private const val LOCK_KEY = 0x766f_6963_6573_7467L
        private const val BATCH = 500
        /** Longer than any ml-worker lease (the presigned PUT of a clip lives as long as the lease). */
        val CLIP_PUT_GRACE: Duration = Duration.ofHours(2)
    }
}
