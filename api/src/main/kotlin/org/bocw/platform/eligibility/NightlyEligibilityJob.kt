package org.bocw.platform.eligibility

import java.sql.Date
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.enrollment.Biz
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.platform.jobs.JobsProperties
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

data class NightlyResult(
    val date: LocalDate, val lapsedEnrollments: Int, val lapsedWorkers: Int, val recomputed: Int, val unlockNotices: Int, val renewalNotices: Int,
)

/**
 * The nightly eligibility run (cron `bocw.eligibility.nightly-cron`, India time). Guarded by a session-level Postgres advisory lock
 * so that when several api instances fire at the same time only one runs; the others return `null` immediately.
 *
 *  1. Lapse: approved enrollments with `valid_until < today` become `lapsed` (status transition + audit), and a worker whose last valid
 *     registration lapsed becomes `lapsed` (`active -> lapsed`, the same transition the enrollment module uses). Each affected worker is recomputed.
 *  2. Recompute every worker that has an eligibility row with `recheck_on <= today` (a waiting period ended, an age limit was crossed, a rule window opened or closed).
 *     Then everybody who has no row for a benefit that is offered.
 *  3. Notifications as `notification` jobs (de-duplicated through `eligibility_notice`, so re-running is harmless): "scheme unlocked" for rows that
 *     became active on/just before today, and "renewal due" for registrations whose `renewal_due_on <= today <= valid_until`.
 *
 * Re-runnable and idempotent: every step selects work by state, never by "since the last run".
 */
@Component
class NightlyEligibilityJob(
    private val dataSource: DataSource,
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val recompute: EligibilityRecomputeService,
    private val queue: JobQueue,
    private val audit: AuditService,
    private val clock: Clock,
    private val props: EligibilityProperties,
    private val jobs: JobsProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        /** Advisory lock key: stable, arbitrary, unique to this job. */
        const val LOCK_KEY = 0x0B0C_E115_0001L

        /** A form that nobody has sent to the board by then has probably been forgotten: the worker is reminded of the date after all. */
        const val FORM_REST_DAYS = 7
    }

    @Scheduled(cron = "\${bocw.eligibility.nightly-cron:0 30 1 * * *}", zone = "Asia/Kolkata")
    fun scheduled() {
        if (!jobs.runnerEnabled) return // same switch as the job poller: nodes that only serve HTTP (and tests) do not run background work
        try {
            run()
        } catch (e: Exception) {
            log.error("nightly eligibility run failed type={}", e.javaClass.simpleName)
        }
    }

    /** Runs the job now. Returns null when another instance holds the lock. */
    fun run(): NightlyResult? {
        dataSource.connection.use { lockConn ->
            val got = lockConn.prepareStatement("SELECT pg_try_advisory_lock(?)").use { ps -> ps.setLong(1, LOCK_KEY); ps.executeQuery().use { it.next() && it.getBoolean(1) } }
            if (!got) { log.info("nightly eligibility run skipped: another instance holds the lock"); return null }
            try {
                return doRun()
            } finally {
                lockConn.prepareStatement("SELECT pg_advisory_unlock(?)").use { ps -> ps.setLong(1, LOCK_KEY); ps.executeQuery().use { } }
            }
        }
    }

    private fun doRun(): NightlyResult {
        val today = Biz.todayJava(clock)
        val (lapsedEnrollments, lapsedWorkers) = lapseExpired(today)
        val recomputed = recomputeDue(today) + fillGaps(today)
        val unlock = noticeUnlocked(today)
        val renewal = noticeRenewals(today)
        log.info("nightly eligibility run date={} lapsedEnrollments={} lapsedWorkers={} recomputed={} unlockNotices={} renewalNotices={}", today, lapsedEnrollments, lapsedWorkers, recomputed, unlock, renewal)
        return NightlyResult(today, lapsedEnrollments, lapsedWorkers, recomputed, unlock, renewal)
    }

    // ------------------------------------------------------------------ 1. lapse

    private fun lapseExpired(today: LocalDate): Pair<Int, Int> {
        var enrollments = 0
        var workers = 0
        while (true) {
            val batch = tx.run(RlsContext.system()) {
                val rows = named.query(
                    """SELECT id, worker_id FROM enrollment WHERE status = 'approved' AND valid_until < :today AND deleted_at IS NULL
                       ORDER BY id LIMIT :n FOR UPDATE SKIP LOCKED""",
                    MapSqlParameterSource().addValue("today", Date.valueOf(today)).addValue("n", props.batchSize),
                ) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }
                val lapsedWorkers = mutableListOf<UUID>()
                rows.forEach { (id, workerId) ->
                    named.update("UPDATE enrollment SET status = 'lapsed', version = version + 1 WHERE id = :id AND status = 'approved'", mapOf("id" to id))
                    val stillValid = named.queryForObject(
                        "SELECT count(*) FROM enrollment WHERE worker_id = :w AND status = 'approved' AND valid_until >= :today AND deleted_at IS NULL",
                        mapOf("w" to workerId, "today" to Date.valueOf(today)), Int::class.java,
                    )!!
                    if (stillValid == 0 && named.update("UPDATE worker SET status = 'lapsed', version = version + 1 WHERE id = :w AND status = 'active'", mapOf("w" to workerId)) == 1) {
                        lapsedWorkers += workerId
                    }
                    // recomputed in the same transaction: the stored state never shows a lapsed enrollment with a still-active benefit
                    recompute.recomputeInTx(workerId, today)
                }
                Triple(rows, lapsedWorkers, rows.size)
            }
            batch.first.forEach { (id, workerId) -> audit.recordAs(AuditActor.SYSTEM, "enrollment.lapsed", "enrollment", id, detail = mapOf("worker_id" to workerId.toString())) }
            batch.second.forEach { audit.recordAs(AuditActor.SYSTEM, "worker.lapsed", "worker", it) }
            enrollments += batch.third
            workers += batch.second.size
            if (batch.third < props.batchSize) break
        }
        return enrollments to workers
    }

    // ------------------------------------------------------------------ 2. recompute

    private fun recomputeDue(today: LocalDate): Int {
        var after: UUID? = null
        var n = 0
        while (true) {
            val ids = tx.run(RlsContext.system()) {
                named.query(
                    "SELECT DISTINCT worker_id FROM eligibility WHERE recheck_on <= :today AND (CAST(:after AS uuid) IS NULL OR worker_id > CAST(:after AS uuid)) ORDER BY worker_id LIMIT :n",
                    MapSqlParameterSource().addValue("today", Date.valueOf(today)).addValue("after", after?.toString()).addValue("n", props.batchSize),
                ) { rs, _ -> rs.getObject(1, UUID::class.java) }
            }
            ids.forEach { recompute.recompute(it, today) }
            n += ids.size
            if (ids.size < props.batchSize) break
            after = ids.last()
        }
        return n
    }

    /** Whoever has no answer yet for a benefit that is offered: an update brought a new one, or the record came in some other way. */
    private fun fillGaps(today: LocalDate): Int {
        var after: UUID? = null
        var n = 0
        while (true) {
            val ids = tx.run(RlsContext.system()) {
                named.query(
                    """SELECT w.id FROM worker w
                        WHERE w.deleted_at IS NULL AND (CAST(:after AS uuid) IS NULL OR w.id > CAST(:after AS uuid))
                          AND EXISTS (SELECT 1 FROM scheme s WHERE s.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM eligibility e WHERE e.worker_id = w.id AND e.scheme_id = s.id))
                        ORDER BY w.id LIMIT :n""",
                    MapSqlParameterSource().addValue("after", after?.toString()).addValue("n", props.batchSize),
                ) { rs, _ -> rs.getObject(1, UUID::class.java) }
            }
            ids.forEach { recompute.recompute(it, today) }
            n += ids.size
            if (ids.size < props.batchSize) break
            after = ids.last()
        }
        return n
    }

    // ------------------------------------------------------------------ 3. notifications

    private fun noticeUnlocked(today: LocalDate): Int {
        var total = 0
        while (true) {
            val n = tx.run(RlsContext.system()) {
                val rows = named.query(
                    """INSERT INTO eligibility_notice (worker_id, kind, ref_id, ref_date)
                       SELECT e.worker_id, 'scheme_unlocked', e.scheme_id, e.unlocks_on
                         FROM eligibility e JOIN worker ON worker.id = e.worker_id JOIN scheme ON scheme.id = e.scheme_id AND NOT scheme.when_needed
                        WHERE e.state = 'active' AND e.unlocks_on BETWEEN :from AND :today AND worker.deleted_at IS NULL AND worker.status <> 'deceased' AND ${EligibilityRecomputeService.TRACKED}
                          AND NOT EXISTS (SELECT 1 FROM eligibility_notice n WHERE n.worker_id = e.worker_id AND n.kind = 'scheme_unlocked'
                                           AND n.ref_id = e.scheme_id AND n.ref_date = e.unlocks_on)
                        ORDER BY e.worker_id, e.scheme_id LIMIT :n
                       ON CONFLICT DO NOTHING RETURNING worker_id, ref_id, ref_date""",
                    MapSqlParameterSource().addValue("from", Date.valueOf(today.minusDays(props.unlockNoticeWindowDays.toLong()))).addValue("today", Date.valueOf(today)).addValue("n", props.batchSize),
                ) { rs, _ -> Triple(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getDate(3).toLocalDate()) }
                rows.forEach { (worker, scheme, date) ->
                    queue.enqueue(
                        JobKind.NOTIFICATION,
                        payload = mapOf("type" to "scheme_unlocked", "worker_id" to worker.toString(), "scheme_id" to scheme.toString(), "unlocks_on" to date.toString()),
                        dedupeKey = "notice:scheme_unlocked:$worker:$scheme:$date",
                    )
                }
                rows.size
            }
            total += n
            if (n < props.batchSize) break
        }
        return total
    }

    private fun noticeRenewals(today: LocalDate): Int {
        var total = 0
        while (true) {
            val n = tx.run(RlsContext.system()) {
                val rows = named.query(
                    """INSERT INTO eligibility_notice (worker_id, kind, ref_id, ref_date)
                       SELECT en.worker_id, 'renewal_due', en.id, en.valid_until
                         FROM enrollment en JOIN worker ON worker.id = en.worker_id
                        WHERE en.status = 'approved' AND en.deleted_at IS NULL AND en.renewal_due_on <= :today AND en.valid_until >= :today
                          AND worker.deleted_at IS NULL AND worker.status <> 'deceased' AND ${EligibilityRecomputeService.TRACKED}
                          AND NOT EXISTS (SELECT 1 FROM enrollment w WHERE w.worker_id = en.worker_id AND w.deleted_at IS NULL
                                           AND (w.status = 'submitted' OR (w.status = 'captured' AND w.created_at >= CAST(:today AS date) - $FORM_REST_DAYS)))
                          AND NOT EXISTS (SELECT 1 FROM eligibility_notice n WHERE n.worker_id = en.worker_id AND n.kind = 'renewal_due'
                                           AND n.ref_id = en.id AND n.ref_date = en.valid_until)
                        ORDER BY en.id LIMIT :n
                       ON CONFLICT DO NOTHING RETURNING worker_id, ref_id, ref_date""",
                    MapSqlParameterSource().addValue("today", Date.valueOf(today)).addValue("n", props.batchSize),
                ) { rs, _ -> Triple(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getDate(3).toLocalDate()) }
                rows.forEach { (worker, enrollment, validUntil) ->
                    queue.enqueue(
                        JobKind.NOTIFICATION,
                        payload = mapOf("type" to "renewal_due", "worker_id" to worker.toString(), "enrollment_id" to enrollment.toString(), "valid_until" to validUntil.toString()),
                        dedupeKey = "notice:renewal_due:$worker:$enrollment:$validUntil",
                    )
                }
                rows.size
            }
            total += n
            if (n < props.batchSize) break
        }
        return total
    }
}
