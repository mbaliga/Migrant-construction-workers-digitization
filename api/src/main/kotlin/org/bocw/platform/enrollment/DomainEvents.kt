package org.bocw.platform.enrollment

import java.time.Clock
import java.util.UUID
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Domain events through a transactional outbox: the event is a row in the `job` table written in the SAME transaction as
 * the change that caused it, so it is committed (or rolled back) together with it and a consumer can never see an event
 * for a change that did not happen, nor miss one that did. The queue (FOR UPDATE SKIP LOCKED) is the delivery mechanism.
 *
 * `eligibility_recompute` payload: `{"worker_id": uuid, "reason": "<entity>.<change>", "at": iso-instant}`. Jobs are
 * coalesced per worker (`dedupe_key = eligibility:<worker_id>` while queued/running); the consumer must recompute from the
 * current database state, never from the payload.
 */
@Component
class DomainEvents(private val queue: JobQueue, private val clock: Clock) {
    /** Must run inside the transaction of the change; refuses otherwise (an outbox row outside the transaction is not an outbox). */
    fun eligibilityRecompute(workerId: UUID, reason: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "domain events must be published inside the transaction of the change" }
        queue.enqueue(
            JobKind.ELIGIBILITY_RECOMPUTE,
            payload = mapOf("worker_id" to workerId.toString(), "reason" to reason, "at" to clock.instant().toString()),
            dedupeKey = "eligibility:$workerId",
        )
    }
}
