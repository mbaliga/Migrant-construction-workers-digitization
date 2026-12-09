package org.bocw.platform.jobs

import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

/**
 * One kind of `notification` job, selected by the payload's `type`. Payloads carry ids only (never phone numbers, codes or
 * message text): the sender re-reads and decrypts what it needs when it runs, so the job table holds no personal data.
 */
interface NotificationSender {
    /** The `payload.type` values this sender delivers. */
    val types: Set<String>

    /** Deliver; throw [JobFailure] (safe message) or any exception to retry with backoff. */
    fun deliver(job: ClaimedJob)

    /** Called once the job ran out of attempts. */
    fun onDead(job: DeadJob) {}
}

/**
 * The single in-process handler for job kind `notification` (JobRunner maps each kind to ONE handler); dispatches on `payload.type`
 * to the [NotificationSender] that declares it (eligibility notices, field-tech invites, ...).
 */
@Component
class NotificationJobHandler(private val senders: ObjectProvider<NotificationSender>) : JobHandler, DeadJobListener {
    override val kinds = setOf(JobKind.NOTIFICATION)

    private fun senderFor(type: String?): NotificationSender? = senders.orderedStream().toList().firstOrNull { type in it.types }

    override fun handle(job: ClaimedJob) {
        val type = job.payload.path("type").asText(null)
        val sender = senderFor(type) ?: throw JobFailure("unknown notification type", retryable = false)
        sender.deliver(job)
    }

    override fun onDead(job: DeadJob) {
        if (job.kind != JobKind.NOTIFICATION) return
        senderFor(job.payload.path("type").asText(null))?.onDead(job)
    }
}
