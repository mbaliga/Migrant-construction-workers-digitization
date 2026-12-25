package org.bocw.platform.identity

import java.time.Clock
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.crypto.FieldRef
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.DeadJob
import org.bocw.platform.jobs.JobFailure
import org.bocw.platform.jobs.NotificationSender
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/**
 * Sends a field-tech invite (notification type `tech_invite`) as TWO separate SMS: first the deep link
 * (`<invite-link-base>?e=<employee_code>`), then the one-time enrolment code. The job payload holds the invite id only; phone and
 * code are decrypted here, and the encrypted code is wiped as soon as it was handed to the SMS gateway. Nothing personal is
 * logged: the SMS port logs a masked number, job errors carry fixed texts.
 */
@Component
class TechInviteSender(
    private val jdbc: JdbcTemplate,
    private val rls: RlsTransactions,
    private val cipher: FieldCipher,
    private val sms: SmsSender,
    private val audit: AuditService,
    private val clock: Clock,
    private val props: AppProperties,
) : NotificationSender {
    override val types = setOf(TYPE)

    private class Row(val techId: UUID, val codeEnc: ByteArray?, val status: String, val phoneEnc: ByteArray?, val employeeCode: String, val techStatus: String, val codeId: UUID?)

    override fun deliver(job: ClaimedJob) {
        val inviteId = runCatching { UUID.fromString(job.payload.path("invite_id").asText()) }.getOrNull()
            ?: throw JobFailure("invalid tech_invite payload", retryable = false)
        val row = rls.run(RlsContext.system()) {
            jdbc.query(
                """SELECT i.tech_id, i.code_enc, i.delivery_status, t.phone_enc, t.employee_code, t.status, i.enrollment_code_id
                     FROM tech_invite i JOIN field_tech t ON t.id = i.tech_id WHERE i.id = ?""",
                { rs, _ ->
                    Row(rs.getObject(1, UUID::class.java), rs.getBytes(2), rs.getString(3), rs.getBytes(4), rs.getString(5), rs.getString(6), rs.getObject(7, UUID::class.java))
                }, inviteId,
            ).firstOrNull()
        } ?: return                                        // purged meanwhile
        if (row.status != "queued" || row.codeEnc == null) return  // revoked by a newer invite / exit, or already sent
        if (row.techStatus !in TechDeviceService.ENROLLABLE) {
            markRevoked(inviteId)
            return
        }
        val owner = KeyOwner.fieldTech(row.techId)
        val phone = row.phoneEnc?.let { cipher.decryptString(owner, KeyPurpose.STAFF_DATA, FieldRef("field_tech", "phone_enc", row.techId), it) }
            ?: throw JobFailure("field tech has no phone on record", retryable = false)
        val code = cipher.decryptString(owner, KeyPurpose.STAFF_DATA, FieldRef("tech_invite", "code_enc", inviteId), row.codeEnc)
        sms.send(phone, linkMessage(TechAdminService.inviteLink(props, row.employeeCode)))
        sms.send(phone, codeMessage(code, props.identity.enrollmentCodeTtlHours))
        rls.run(RlsContext.system()) {
            jdbc.update(
                "UPDATE tech_invite SET delivery_status = 'sent', sent_at = ?, code_enc = NULL, version = version + 1 WHERE id = ? AND delivery_status = 'queued'",
                ts(clock.instant()), inviteId,
            )
        }
        audit.recordAs(AuditActor.SYSTEM, "tech.invite_sent", "field_tech", row.techId, detail = mapOf("invite_id" to inviteId.toString(), "messages" to "2"))
    }

    /** Out of attempts: the invite is marked failed, its code wiped and revoked (the admin re-invites). */
    override fun onDead(job: DeadJob) {
        val inviteId = runCatching { UUID.fromString(job.payload.path("invite_id").asText()) }.getOrNull() ?: return
        rls.run(RlsContext.system()) {
            jdbc.update(
                """UPDATE tech_enrollment_code SET revoked_at = ? WHERE id = (SELECT enrollment_code_id FROM tech_invite WHERE id = ?)
                     AND used_at IS NULL AND revoked_at IS NULL""",
                ts(clock.instant()), inviteId,
            )
            jdbc.update("UPDATE tech_invite SET delivery_status = 'failed', code_enc = NULL, version = version + 1 WHERE id = ? AND delivery_status = 'queued'", inviteId)
        }
    }

    private fun markRevoked(inviteId: UUID) = rls.run(RlsContext.system()) {
        jdbc.update("UPDATE tech_invite SET delivery_status = 'revoked', code_enc = NULL, version = version + 1 WHERE id = ?", inviteId)
    }

    companion object {
        const val TYPE = "tech_invite"

        /** SMS 1 of 2: the link only (no code). */
        fun linkMessage(link: String) =
            "Ankita Field app invite: open $link on your phone to install the app and join. Your one-time code comes in a separate SMS."

        /** SMS 2 of 2: the code only (no link). */
        fun codeMessage(code: String, ttlHours: Long) =
            "Ankita Field app one-time enrolment code: $code (valid $ttlHours h). Type it in the app. Never share it with anyone."
    }
}
