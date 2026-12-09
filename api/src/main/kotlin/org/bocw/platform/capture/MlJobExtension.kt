package org.bocw.platform.capture

import com.fasterxml.jackson.databind.JsonNode
import java.time.Duration
import java.util.UUID
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.DeadJob
import org.bocw.platform.jobs.JobKind

/** Decrypted job input for the ml-worker. Never logged. */
class JobContent(val bytes: ByteArray, val contentType: String)

/**
 * More job kinds served by the ml-worker through the same internal endpoints (e.g. the voice module's `tts` and `asr_query`).
 * [MlJobService] keeps the transport (claim lease, 204/404/409 semantics, failure backoff); the extension owns the payload and the result.
 */
interface MlJobExtension {
    val kinds: Set<JobKind>

    /**
     * The payload the ml-worker receives for a claimed job (may hold decrypted text: it only ever leaves in the claim response, never the
     * `job` table). Null when the job has nothing to do any more (row erased): the job is then completed and not handed out.
     */
    fun claimPayload(job: ClaimedJob, ttl: Duration): JsonNode?

    /** A `done` result for a job of one of [kinds] that is still running/queued. Throw [org.bocw.platform.common.ApiException] for a bad body. */
    fun applyResult(jobId: UUID, payload: JsonNode, req: MlResultRequest)

    /**
     * The decrypted input of a running job of one of [kinds] (served by `GET /internal/v1/jobs/{id}/content` to the lease holder). Null
     * when there is none (gone, erased). May throw [org.bocw.platform.crypto.CryptoException] (answered 410).
     */
    fun content(jobId: UUID, payload: JsonNode): JobContent? = null

    /** The job ran out of attempts. Must be idempotent (it may be called by both the claim path and the in-process runner). */
    fun onDead(job: DeadJob)
}
