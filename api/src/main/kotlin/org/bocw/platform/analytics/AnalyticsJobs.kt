package org.bocw.platform.analytics

import java.time.Clock
import java.time.LocalDate
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.JobFailure
import org.bocw.platform.jobs.JobHandler
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.platform.jobs.JobsProperties
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Handles `analytics_rollup` jobs. Payload: `{"days": 1..400 (default rollupDays), "social_category": true|false (default true)}`. */
@Component
class AnalyticsRollupHandler(private val rollup: AnalyticsRollupService, private val props: AnalyticsProperties) : JobHandler {
    override val kinds = setOf(JobKind.ANALYTICS_ROLLUP)

    override fun handle(job: ClaimedJob) {
        val days = job.payload.path("days").asInt(props.rollupDays)
        if (days !in 1..400) throw JobFailure("invalid payload", retryable = false)
        rollup.runAll(days, job.payload.path("social_category").asBoolean(true))
    }
}

/** Queues the nightly rollup (India time). De-duplicated per day, so several api instances enqueue one job. */
@Component
class NightlyAnalyticsJob(
    private val queue: JobQueue,
    private val clock: Clock,
    private val jobs: JobsProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "\${bocw.analytics.nightly-cron:0 30 2 * * *}", zone = "Asia/Kolkata")
    fun scheduled() {
        if (!jobs.runnerEnabled) return
        try {
            enqueue()
        } catch (e: Exception) {
            log.error("analytics rollup enqueue failed type={}", e.javaClass.simpleName)
        }
    }

    fun enqueue() = queue.enqueue(
        JobKind.ANALYTICS_ROLLUP,
        payload = mapOf("social_category" to true),
        dedupeKey = "analytics-rollup:" + LocalDate.now(clock.withZone(AnalyticsRollupService.ZONE)),
    )
}
