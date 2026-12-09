package org.bocw.platform.capture.storage

import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.DeadJob
import org.bocw.platform.jobs.DeadJobListener
import org.bocw.platform.jobs.JobFailure
import org.bocw.platform.jobs.JobHandler
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Queued, retried deletion of stored objects (`object_delete` jobs). [enqueue] joins the caller's transaction, so the deletion exists
 * exactly when the erasure committed (transactional outbox); the in-process runner deletes the keys and retries with exponential
 * backoff (12 attempts, about 9 h) until every key is gone. Deleting a missing object succeeds, so a retry simply repeats the batch.
 * By default every sealed key's relatives go too: its base key (a plaintext object stored there before V82) and the base key's staging
 * copy (`incoming/<base>`). Payloads hold storage keys only (ids and HMACs, never clear text).
 */
@Component
class ObjectDeletions(
    private val queue: JobQueue,
    private val storage: S3Storage,
    private val audit: AuditService,
) : JobHandler, DeadJobListener {
    private val log = LoggerFactory.getLogger(javaClass)
    override val kinds: Set<JobKind> = setOf(JobKind.OBJECT_DELETE)

    /**
     * Queues the deletion of [keys] (with [withRelatives], also their base and staging keys). Returns the number of jobs created. Call
     * inside the erasing transaction.
     */
    fun enqueue(keys: Collection<String>, reason: String, withRelatives: Boolean = true): Int {
        val all = keys.filter { it.isNotBlank() }
            .flatMap { k ->
                if (!withRelatives || k.startsWith(S3Storage.STAGING_PREFIX)) listOf(k)
                else S3Storage.baseKey(k).let { base -> listOf(k, base, S3Storage.stagingKey(base)) }
            }
            .distinct()
        if (all.isEmpty()) return 0
        val chunks = all.chunked(BATCH)
        chunks.forEach { queue.enqueue(JobKind.OBJECT_DELETE, mapOf("keys" to it, "reason" to reason), maxAttempts = MAX_ATTEMPTS) }
        return chunks.size
    }

    /** Same as [enqueue] for callers outside a transaction (e.g. a staging copy that could not be deleted right away). */
    fun enqueueNow(keys: Collection<String>, reason: String, withRelatives: Boolean = true): Int = enqueue(keys, reason, withRelatives)

    override fun handle(job: ClaimedJob) {
        val keys = job.payload.path("keys").map { it.asText() }.filter { it.isNotBlank() }
        var failed = 0
        keys.forEach { k -> runCatching { storage.delete(k) }.onFailure { failed++ } }
        if (failed > 0) {
            log.warn("object deletion incomplete job={} failed={} of={}", job.id, failed, keys.size)
            throw JobFailure("$failed of ${keys.size} object deletions failed")
        }
        audit.recordAs(AuditActor.SYSTEM, "objects.deleted", "job", job.id, detail = mapOf("objects" to keys.size.toString(), "reason" to job.payload.path("reason").asText("")))
    }

    override fun onDead(job: DeadJob) {
        if (job.kind != JobKind.OBJECT_DELETE) return
        // an operator must look at it (storage outage longer than the retry window): the job row keeps the keys for a manual re-run
        audit.recordAs(AuditActor.SYSTEM, "objects.delete_failed", "job", job.id, reason = "attempts_exhausted", detail = mapOf("objects" to job.payload.path("keys").size().toString()))
    }

    companion object {
        const val BATCH = 200
        const val MAX_ATTEMPTS = 12
    }
}
