package org.bocw.platform.enrollment

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.common.TooManyRequestsException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.identity.SmsSender
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * Receipt SMS texts. Minimal templates in English, Telugu and Hindi; the text carries only the reference number and the date, never a
 * name, address or other personal data. PLACEHOLDER: wording and DLT template ids need NGO / board sign-off (docs/TODO-PRODUCTION.md).
 */
object ReceiptTemplates {
    val LANGUAGES = setOf("en", "te", "hi")
    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")

    private val TEMPLATES = mapOf(
        "en" to "BOCW Welfare Board: your enrolment application has been received. Ref no: {ref}. Date: {date}. Please keep this number for follow-up.",
        "te" to "BOCW సంక్షేమ బోర్డు: మీ నమోదు దరఖాస్తు అందింది. సూచన సంఖ్య: {ref}. తేదీ: {date}. దయచేసి ఈ సంఖ్యను భద్రంగా ఉంచుకోండి.",
        "hi" to "BOCW कल्याण बोर्ड: आपका पंजीकरण आवेदन प्राप्त हुआ। संदर्भ संख्या: {ref}। दिनांक: {date}। कृपया इस संख्या को सुरक्षित रखें।",
    )

    /** The language used for a worker's preferred language: itself when a template exists, else English. */
    fun languageFor(preferred: String?): String = preferred?.lowercase()?.takeIf { it in LANGUAGES } ?: "en"

    fun render(language: String, reference: String, date: java.time.LocalDate): String =
        TEMPLATES.getValue(language).replace("{ref}", reference).replace("{date}", DATE.format(date))
}

/**
 * `POST /v1/enrollments/{id}/receipt`: acknowledgement SMS to the worker through [SmsSender]. 409 until the office numbers exist; the same
 * reference is never sent twice within [REPLAY_WINDOW] (the second call answers `replayed = true` without sending), and at most
 * [MAX_PER_DAY] SMS per enrollment per 24 h (429). Each send is recorded in `enrollment_receipt` (no phone, no text) and audit logged.
 */
@Service
class ReceiptService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
    private val sms: SmsSender,
    private val columns: EncryptedColumns,
    private val consents: ConsentService,
) {
    companion object {
        val REPLAY_WINDOW: Duration = Duration.ofMinutes(10)
        const val MAX_PER_DAY = 5
        private val SENDERS = arrayOf(Role.FIELD_TECH, Role.DISTRICT_COORDINATOR, Role.STATE_ADMIN, Role.SUPER_ADMIN)
    }

    private class Last(val reference: String, val sentAt: Instant, val language: String)

    fun send(enrollmentId: UUID): ReceiptResult {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *SENDERS)
        val now = Instant.now(clock)
        var sentNow = false
        val result = tx.runAsCurrent {
            val e = named.query(
                "SELECT worker_id, application_no, acknowledgement_no FROM enrollment WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to enrollmentId),
            ) { rs, _ -> Triple(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3)) }.firstOrNull() ?: throw NotFoundException("Enrollment not found", "enrollment_not_found")
            val (workerId, appNo, ackNo) = e
            val reference = ackNo ?: appNo ?: throw ConflictException("No acknowledgement or application number has been recorded yet", "no_acknowledgement_yet")
            val worker = named.query(
                "SELECT phone_enc, preferred_language FROM worker WHERE id = :id AND deleted_at IS NULL", mapOf("id" to workerId),
            ) { rs, _ -> rs.getBytes(1) to rs.getString(2) }.firstOrNull() ?: throw NotFoundException("Worker not found", "worker_not_found")
            if (worker.first == null) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "phone_missing", "The worker has no phone number on record",
                mapOf("errors" to listOf(mapOf("field" to "worker.phone", "code" to "phone.missing"))))
            if ("enrollment" !in consents.activePurposes(workerId)) throw consentRequired(listOf("enrollment"))

            val last = named.query(
                "SELECT reference_no, sent_at, language FROM enrollment_receipt WHERE enrollment_id = :e ORDER BY sent_at DESC LIMIT 1", mapOf("e" to enrollmentId),
            ) { rs, _ -> Last(rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getString(3)) }.firstOrNull()
            if (last != null && last.reference == reference && Duration.between(last.sentAt, now) < REPLAY_WINDOW) {
                return@runAsCurrent ReceiptResult(enrollmentId, reference, last.language, smsSent = false, replayed = true, sentAt = last.sentAt)
            }
            val recent = named.queryForObject(
                "SELECT count(*) FROM enrollment_receipt WHERE enrollment_id = :e AND sent_at > :since", mapOf("e" to enrollmentId, "since" to java.sql.Timestamp.from(now.minus(Duration.ofDays(1)))), Int::class.java,
            )!!
            if (recent >= MAX_PER_DAY) throw TooManyRequestsException("Too many receipts were sent for this enrollment", "receipt_rate_limited", Duration.ofHours(1).seconds)

            val phone = columns.forRow("worker", workerId, workerId).dec("phone_enc", worker.first)!!
            val language = ReceiptTemplates.languageFor(worker.second)
            val message = ReceiptTemplates.render(language, reference, java.time.LocalDate.ofInstant(now, Biz.IST))
            try {
                sms.send(phone, message)
            } catch (ex: RuntimeException) {
                // never echo the provider's message: it may contain the number
                throw ApiException(HttpStatus.BAD_GATEWAY, "sms_failed", "The SMS could not be sent")
            }
            named.update(
                "INSERT INTO enrollment_receipt (id, enrollment_id, worker_id, reference_no, language, sent_at, created_by) VALUES (:id, :e, :w, :ref, :l, :at, :by)",
                mapOf("id" to UUID.fromString(Uuid7.generate()), "e" to enrollmentId, "w" to workerId, "ref" to reference, "l" to language, "at" to java.sql.Timestamp.from(now), "by" to actor.subject),
            )
            sentNow = true
            ReceiptResult(enrollmentId, reference, language, smsSent = true, replayed = false, sentAt = now)
        }
        audit.record(if (sentNow) "enrollment.receipt_sent" else "enrollment.receipt_replayed", "enrollment", enrollmentId, detail = mapOf("language" to result.language))
        return result
    }
}
