package org.bocw.platform.jobs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.shared.id.Uuid7
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/** Matches the CHECK on `job.kind`. ocr/asr are handled by the external ml-worker, the rest by in-process [JobHandler]s. */
enum class JobKind(val wire: String) {
    OCR("ocr"), ASR("asr"), ELIGIBILITY_RECOMPUTE("eligibility_recompute"), NOTIFICATION("notification"), ANALYTICS_ROLLUP("analytics_rollup"),

    /** ml-worker: synthesise a tts_clip and PUT it to a presigned URL (voice module). */
    TTS("tts"),

    /** ml-worker: transcribe a worker's spoken question (voice module). */
    ASR_QUERY("asr_query"),

    /** in-process: render missing public clips of the phrase catalog (on deploy and on phrase/scheme change). */
    TTS_PRERENDER("tts_prerender"),

    /** in-process: project change_log into the semantic graph (graph module). */
    GRAPH_PROJECTION("graph_projection"),

    /** in-process: delete stored objects after an erasure, retried with backoff (capture.storage.ObjectDeletions). */
    OBJECT_DELETE("object_delete");

    companion object {
        fun fromWire(v: String): JobKind = entries.firstOrNull { it.wire == v } ?: throw IllegalArgumentException("unknown job kind")
    }
}

@ConfigurationProperties(prefix = "bocw.jobs")
data class JobsProperties(
    /** Turn the in-process poller off (e.g. a node that should only serve HTTP). */
    val runnerEnabled: Boolean = true,
    val pollIntervalMs: Long = 2000,
    val maxConcurrency: Int = 8,
    val leaseSeconds: Long = 120,
    val backoffBaseSeconds: Long = 30,
    val backoffMaxSeconds: Long = 3600,
)

data class ClaimedJob(
    val id: UUID,
    val kind: JobKind,
    val bundleId: UUID?,
    val payload: JsonNode,
    /** 1 on the first run. */
    val attempt: Int,
    val maxAttempts: Int,
    val lockedUntil: Instant,
)

data class FailOutcome(val dead: Boolean, val attempts: Int, val runAfter: Instant?)

/** A job that exhausted its attempts (explicit failure or repeated lease expiry). `lastError` never holds personal data. */
data class DeadJob(val id: UUID, val kind: JobKind, val bundleId: UUID?, val payload: JsonNode, val lastError: String?)

/** Exponential backoff: `base * 2^(attempt-1)` capped at `max`. Mirrors the SQL in [JobQueue.fail]. */
object Backoff {
    fun delay(attempt: Int, base: Duration, max: Duration): Duration {
        require(attempt >= 1)
        val factor = 1L shl (attempt - 1).coerceAtMost(30)
        val secs = (base.seconds.toBigInteger() * factor.toBigInteger()).min(max.seconds.toBigInteger())
        return Duration.ofSeconds(secs.toLong())
    }
}

/**
 * Postgres job queue on table `job`, claimed with `FOR UPDATE SKIP LOCKED` so any number of claimers (api nodes, the
 * ml-worker through the internal endpoint) get disjoint jobs without blocking each other.
 *
 * Lifecycle: queued -> running (lease, attempts + 1) -> done | queued again after a failure (exponential backoff) |
 * dead (attempts exhausted). A running job whose lease ran out (worker crashed) is re-queued, or killed when out of attempts.
 * All times come from the injected [Clock] (tests control them).
 */
@Component
class JobQueue(
    private val jdbc: JdbcTemplate,
    private val clock: Clock,
    private val props: JobsProperties,
) {
    private val named = NamedParameterJdbcTemplate(jdbc)
    private val json = ObjectMapper()

    private fun now(): Instant = Instant.now(clock)

    /**
     * Adds a job. With a [dedupeKey], an identical job (same kind + key) that is still queued/running is reused instead of
     * duplicated (partial unique index `job_dedupe_uq`); the id of the existing job is returned then.
     */
    fun enqueue(
        kind: JobKind,
        payload: Any = emptyMap<String, Any>(),
        runAfter: Instant? = null,
        dedupeKey: String? = null,
        bundleId: UUID? = null,
        maxAttempts: Int = 5,
    ): UUID {
        require(maxAttempts >= 1)
        val id = UUID.fromString(Uuid7.generate())
        val inserted = named.query(
            """INSERT INTO job (id, kind, status, bundle_id, payload, dedupe_key, run_after, max_attempts, created_at, updated_at)
               VALUES (:id, :kind, 'queued', :bundle, CAST(:payload AS jsonb), :dedupe, :runAfter, :max, :now, :now)
               ON CONFLICT (kind, dedupe_key) WHERE dedupe_key IS NOT NULL AND status IN ('queued', 'running') DO NOTHING
               RETURNING id""",
            MapSqlParameterSource()
                .addValue("id", id).addValue("kind", kind.wire).addValue("bundle", bundleId)
                .addValue("payload", json.writeValueAsString(payload)).addValue("dedupe", dedupeKey)
                .addValue("runAfter", Timestamp.from(runAfter ?: now())).addValue("max", maxAttempts).addValue("now", Timestamp.from(now())),
        ) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
        if (inserted != null) return inserted
        return named.query(
            "SELECT id FROM job WHERE kind = :kind AND dedupe_key = :dedupe AND status IN ('queued', 'running') LIMIT 1",
            mapOf("kind" to kind.wire, "dedupe" to dedupeKey),
        ) { rs, _ -> rs.getObject(1, UUID::class.java) }.first()
    }

    /**
     * Claims up to [max] due jobs of [kinds] for [workerId] with a lease. Expired leases are recovered first. Each claimed job
     * has `attempts` incremented. Safe under any concurrency: rows locked by another claimer are skipped, never waited for.
     */
    fun claim(kinds: Collection<JobKind>, workerId: String, max: Int, lease: Duration = Duration.ofSeconds(props.leaseSeconds)): List<ClaimedJob> {
        if (kinds.isEmpty() || max <= 0) return emptyList()
        val now = now()
        recoverExpired()
        return named.query(
            """UPDATE job SET status = 'running', locked_by = :worker, locked_until = :until, attempts = attempts + 1,
                      updated_at = :now, version = version + 1
               WHERE id IN (SELECT id FROM job WHERE status = 'queued' AND run_after <= :now AND kind IN (:kinds)
                            ORDER BY run_after, id LIMIT :max FOR UPDATE SKIP LOCKED)
               RETURNING id, kind, bundle_id, payload::text, attempts, max_attempts, locked_until""",
            MapSqlParameterSource()
                .addValue("worker", workerId).addValue("until", Timestamp.from(now.plus(lease))).addValue("now", Timestamp.from(now))
                .addValue("kinds", kinds.map { it.wire }).addValue("max", max),
        ) { rs, _ ->
            ClaimedJob(
                id = rs.getObject(1, UUID::class.java), kind = JobKind.fromWire(rs.getString(2)), bundleId = rs.getObject(3, UUID::class.java),
                payload = json.readTree(rs.getString(4)), attempt = rs.getInt(5), maxAttempts = rs.getInt(6), lockedUntil = rs.getTimestamp(7).toInstant(),
            )
        }.sortedBy { it.id }
    }

    /**
     * Marks a running job done. False when it was not running (already done, unknown). With [evenIfRequeued] a job that was
     * re-queued after its lease expired (but not claimed again) is closed too: the work evidently finished.
     */
    fun complete(jobId: UUID, evenIfRequeued: Boolean = false): Boolean = jdbc.update(
        "UPDATE job SET status = 'done', locked_by = NULL, locked_until = NULL, last_error = NULL, updated_at = ?, version = version + 1 WHERE id = ? AND status IN ('running'" +
            (if (evenIfRequeued) ", 'queued'" else "") + ")",
        Timestamp.from(now()), jobId,
    ) == 1

    /** Pushes the lease of a running job (long jobs). False when the job is no longer running for [workerId]. */
    fun extendLease(jobId: UUID, workerId: String, lease: Duration = Duration.ofSeconds(props.leaseSeconds)): Boolean = jdbc.update(
        "UPDATE job SET locked_until = ?, updated_at = ? WHERE id = ? AND status = 'running' AND locked_by = ?",
        Timestamp.from(now().plus(lease)), Timestamp.from(now()), jobId, workerId,
    ) == 1

    /**
     * Records a failed attempt: re-queued with exponential backoff, or `dead` when attempts are exhausted (or [retry] is false).
     * Returns null when the job was not running. [error] must not contain personal data.
     */
    fun fail(jobId: UUID, error: String, retry: Boolean = true): FailOutcome? {
        val now = now()
        return named.query(
            """UPDATE job SET
                   status = CASE WHEN :retry AND attempts < max_attempts THEN 'queued' ELSE 'dead' END,
                   run_after = CASE WHEN :retry AND attempts < max_attempts
                                    THEN CAST(:now AS timestamptz) + make_interval(secs => LEAST(CAST(:maxSecs AS double precision), CAST(:baseSecs AS double precision) * power(2, attempts - 1)))
                                    ELSE run_after END,
                   locked_by = NULL, locked_until = NULL, last_error = :error, updated_at = :now, version = version + 1
               WHERE id = :id AND status = 'running'
               RETURNING status, attempts, run_after""",
            MapSqlParameterSource()
                .addValue("id", jobId).addValue("retry", retry).addValue("now", Timestamp.from(now)).addValue("error", error.take(500))
                .addValue("baseSecs", props.backoffBaseSeconds).addValue("maxSecs", props.backoffMaxSeconds),
        ) { rs, _ -> FailOutcome(rs.getString(1) == "dead", rs.getInt(2), rs.getTimestamp(3).toInstant()) }.firstOrNull()
    }

    /**
     * Lease-expiry recovery: running jobs whose `locked_until` passed go back to `queued` (immediately due) or to `dead` when
     * out of attempts. Returns the jobs that died so callers can react.
     */
    fun recoverExpired(): List<DeadJob> {
        val now = Timestamp.from(now())
        val rows = jdbc.query(
            """UPDATE job SET status = CASE WHEN attempts >= max_attempts THEN 'dead' ELSE 'queued' END,
                      run_after = CASE WHEN attempts >= max_attempts THEN run_after ELSE ? END,
                      locked_by = NULL, locked_until = NULL, last_error = 'lease expired', updated_at = ?, version = version + 1
               WHERE status = 'running' AND locked_until < ?
               RETURNING id, kind, bundle_id, payload::text, status""",
            { rs, _ -> if (rs.getString(5) == "dead") DeadJob(rs.getObject(1, UUID::class.java), JobKind.fromWire(rs.getString(2)), rs.getObject(3, UUID::class.java), json.readTree(rs.getString(4)), "lease expired") else null },
            now, now, now,
        )
        return rows.filterNotNull()
    }

    fun status(jobId: UUID): String? = jdbc.query("SELECT status FROM job WHERE id = ?", { rs, _ -> rs.getString(1) }, jobId).firstOrNull()
}
