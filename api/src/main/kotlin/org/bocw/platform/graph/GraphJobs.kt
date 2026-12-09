package org.bocw.platform.graph

import java.util.UUID
import org.bocw.platform.enrollment.WorkerErasureHook
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.JobHandler
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.platform.jobs.JobsProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@ConfigurationProperties(prefix = "bocw.graph")
data class GraphProperties(
    /** How often a `graph_projection` job is queued (deduplicated: at most one queued or running at a time). */
    val projectionIntervalMs: Long = 30_000,
    /** change_log rows per projection transaction. */
    val batchSize: Int = 500,
    /** Batches one job may run before it yields (the next scheduled job continues from the cursor). */
    val maxBatchesPerJob: Int = 20,
    /** Upper bound of edges a neighbourhood query returns (`truncated` says when it was hit). */
    val neighbourhoodMaxEdges: Int = 500,
)

/** Queues the projection periodically; the job itself drains `change_log` from the stored cursor. */
@Component
class GraphProjectionScheduler(private val queue: JobQueue, private val jobs: JobsProperties) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${bocw.graph.projection-interval-ms:30000}", initialDelayString = "\${bocw.graph.projection-interval-ms:30000}")
    fun tick() {
        if (!jobs.runnerEnabled) return
        try {
            queue.enqueue(JobKind.GRAPH_PROJECTION, mapOf("source" to "change_log"), dedupeKey = "graph_projection", maxAttempts = 3)
        } catch (e: Exception) {
            log.warn("graph projection enqueue failed type={}", e.javaClass.simpleName)
        }
    }
}

@Component
class GraphProjectionJobHandler(private val projector: GraphProjector, private val props: GraphProperties) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override val kinds = setOf(JobKind.GRAPH_PROJECTION)

    override fun handle(job: ClaimedJob) {
        var rows = 0
        var workers = 0
        for (i in 0 until props.maxBatchesPerJob.coerceAtLeast(1)) {
            val r = projector.projectPending(props.batchSize.coerceIn(1, 10_000))
            rows += r.changeRows; workers += r.workers
            if (!r.more) break
        }
        if (rows > 0) log.info("graph projection rows={} workers={}", rows, workers)
    }
}

/** Erasure: the worker's nodes and edges are hard-deleted inside the erasure transaction (no objects to delete). */
@Component
class GraphErasure(private val projector: GraphProjector) : WorkerErasureHook {
    override fun eraseWorker(workerId: UUID): List<String> {
        projector.deleteWorkerInTx(workerId)
        return emptyList()
    }
}
