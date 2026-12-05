package org.bocw.platform.jobs

import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** In-process handler for job kinds that do not go to the ml-worker (eligibility recompute, notification, analytics rollup). */
interface JobHandler {
    val kinds: Set<JobKind>

    /** Throw to fail the attempt (backoff + retry); the message is stored in `job.last_error`, so it must not contain personal data. */
    fun handle(job: ClaimedJob)
}

/** Called when a job runs out of attempts (explicit failure or repeated lease expiry), e.g. to flag the bundle for human review. */
fun interface DeadJobListener {
    fun onDead(job: DeadJob)
}

@Configuration
@EnableScheduling
class JobsSchedulingConfig

/**
 * Generic poller for in-process job kinds: every poll interval it recovers expired leases, claims due jobs of the kinds its
 * [JobHandler]s serve and runs each on a virtual thread (bounded by `bocw.jobs.max-concurrency`). Does nothing when no handler
 * is registered, so ocr/asr jobs (served by the ml-worker through the internal endpoints) are never touched.
 */
@Component
class JobRunner(
    private val queue: JobQueue,
    private val props: JobsProperties,
    handlers: ObjectProvider<JobHandler>,
    private val deadListeners: ObjectProvider<DeadJobListener>,
) : DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)
    private val handlerByKind: Map<JobKind, JobHandler> by lazy {
        handlers.orderedStream().toList().flatMap { h -> h.kinds.map { it to h } }.toMap()
    }
    private val permits = Semaphore(props.maxConcurrency.coerceAtLeast(1))
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val workerId = "api-" + UUID.randomUUID().toString().take(8)

    @Scheduled(fixedDelayString = "\${bocw.jobs.poll-interval-ms:2000}", initialDelayString = "\${bocw.jobs.poll-interval-ms:2000}")
    fun poll() {
        if (!props.runnerEnabled) return
        try {
            notifyDead(queue.recoverExpired())
            if (handlerByKind.isEmpty()) return
            val free = permits.availablePermits()
            if (free == 0) return
            val jobs = queue.claim(handlerByKind.keys, workerId, free)
            for (job in jobs) {
                permits.acquireUninterruptibly()
                executor.submit { try { run(job) } finally { permits.release() } }
            }
        } catch (e: Exception) {
            log.warn("job poll failed type={}", e.javaClass.simpleName)
        }
    }

    /** Claims and runs due jobs on the calling thread until none are left; returns how many were processed. For tests and drains. */
    fun drain(maxJobs: Int = Int.MAX_VALUE): Int {
        var n = 0
        while (n < maxJobs) {
            val batch = queue.claim(handlerByKind.keys, workerId, minOf(10, maxJobs - n))
            if (batch.isEmpty()) break
            batch.forEach { run(it); n++ }
        }
        return n
    }

    private fun run(job: ClaimedJob) {
        val handler = handlerByKind[job.kind] ?: return
        try {
            handler.handle(job)
            queue.complete(job.id)
        } catch (e: Exception) {
            // exception messages may echo values: store the type only unless the handler marked the message as safe
            val message = if (e is JobFailure) e.message ?: "failed" else "${e.javaClass.simpleName} while handling ${job.kind.wire}"
            log.warn("job failed id={} kind={} attempt={} type={}", job.id, job.kind.wire, job.attempt, e.javaClass.simpleName)
            val outcome = queue.fail(job.id, message, retry = !(e is JobFailure && !e.retryable))
            if (outcome?.dead == true) notifyDead(listOf(DeadJob(job.id, job.kind, job.bundleId, job.payload, message)))
        }
    }

    private fun notifyDead(dead: List<DeadJob>) {
        dead.forEach { d -> deadListeners.orderedStream().forEach { it.onDead(d) } }
    }

    override fun destroy() {
        executor.shutdown()
    }
}

/** A handler failure whose message is safe to store/log (no personal data). */
class JobFailure(message: String, val retryable: Boolean = true) : RuntimeException(message)
