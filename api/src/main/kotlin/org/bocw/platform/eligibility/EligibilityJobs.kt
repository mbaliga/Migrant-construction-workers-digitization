package org.bocw.platform.eligibility

import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.ReceiptTemplates
import org.bocw.platform.identity.SmsSender
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.JobFailure
import org.bocw.platform.jobs.JobHandler
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.shared.id.Uuid7
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager

@ConfigurationProperties(prefix = "bocw.eligibility")
data class EligibilityProperties(
    /** Spring cron (seconds first), evaluated in Asia/Kolkata. */
    val nightlyCron: String = "0 30 1 * * *",
    /** Workers per fan-out job and per nightly batch. */
    val batchSize: Int = 500,
    /** "Scheme unlocked" SMS only for unlock dates this many days back (catch-up after a missed night; avoids a flood for backfilled data). */
    val unlockNoticeWindowDays: Int = 3,
)

/**
 * Producers of `eligibility_recompute` work that are not tied to one worker. Per-worker events are published by the enrollment module
 * ([org.bocw.platform.enrollment.DomainEvents]) with the same payload shape.
 *
 * Payloads (kind `eligibility_recompute`):
 *  - `{"worker_id": uuid, "reason": str, "at": iso}`: recompute one worker (coalesced per worker while queued/running)
 *  - `{"fanout": true, "run_id": uuid, "reason": str, "after": uuid|null}`: enqueue one per-worker job for the next batch of workers
 *    after the cursor, then a continuation job; used after a rule change (every worker is affected).
 */
@Component
class EligibilityEvents(private val queue: JobQueue, private val clock: Clock) {
    /** Must run inside the transaction of the change (outbox), like the per-worker events. */
    fun recomputeAll(reason: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "domain events must be published inside the transaction of the change" }
        val run = UUID.randomUUID()
        queue.enqueue(
            JobKind.ELIGIBILITY_RECOMPUTE,
            payload = mapOf("fanout" to true, "run_id" to run.toString(), "reason" to reason, "after" to null, "at" to clock.instant().toString()),
            dedupeKey = "eligibility-fanout:$run:start",
        )
    }
}

/**
 * In-process consumer of `eligibility_recompute` jobs. The `scheme_unlocked` / `renewal_due` notification jobs are delivered by
 * [EligibilityNotifications] through the shared `notification` dispatcher (jobs.NotificationJobHandler; unknown types fail without retry).
 */
@Component
class EligibilityJobHandler(
    private val recompute: EligibilityRecomputeService,
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val props: EligibilityProperties,
    private val clock: Clock,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override val kinds = setOf(JobKind.ELIGIBILITY_RECOMPUTE)   // notifications: jobs.NotificationJobHandler -> EligibilityNotifications

    override fun handle(job: ClaimedJob) {
        when (job.kind) {
            JobKind.ELIGIBILITY_RECOMPUTE -> {
                if (job.payload.path("fanout").asBoolean(false)) fanOut(job) else {
                    val id = job.payload.path("worker_id").asText(null)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw JobFailure("invalid payload", retryable = false)
                    recompute.recompute(id)
                }
            }
            else -> Unit
        }
    }

    private fun fanOut(job: ClaimedJob) {
        val run = job.payload.path("run_id").asText(null) ?: throw JobFailure("invalid payload", retryable = false)
        val reason = job.payload.path("reason").asText("rule.changed")
        val after = job.payload.path("after").asText(null)?.let { UUID.fromString(it) }
        val size = props.batchSize.coerceIn(1, 5000)
        tx.run(RlsContext.system()) {
            val ids = named.query(
                "SELECT id FROM worker WHERE deleted_at IS NULL AND (CAST(:after AS uuid) IS NULL OR id > CAST(:after AS uuid)) ORDER BY id LIMIT :n",
                MapSqlParameterSource().addValue("after", after?.toString()).addValue("n", size),
            ) { rs, _ -> rs.getObject(1, UUID::class.java) }
            val now = Timestamp.from(clock.instant())
            val rows = ids.map {
                MapSqlParameterSource().addValue("id", UUID.fromString(Uuid7.generate())).addValue("payload", """{"worker_id":"$it","reason":"$reason","at":"${clock.instant()}"}""")
                    .addValue("dedupe", "eligibility:$it").addValue("now", now)
            }.toTypedArray()
            if (rows.isNotEmpty()) {
                named.batchUpdate(
                    """INSERT INTO job (id, kind, status, payload, dedupe_key, run_after, max_attempts, created_at, updated_at)
                       VALUES (:id, 'eligibility_recompute', 'queued', CAST(:payload AS jsonb), :dedupe, :now, 5, :now, :now)
                       ON CONFLICT (kind, dedupe_key) WHERE dedupe_key IS NOT NULL AND status IN ('queued', 'running') DO NOTHING""",
                    rows,
                )
            }
            if (ids.size == size) {
                val next = ids.last()
                named.update(
                    """INSERT INTO job (id, kind, status, payload, dedupe_key, run_after, max_attempts, created_at, updated_at)
                       VALUES (:id, 'eligibility_recompute', 'queued', CAST(:payload AS jsonb), :dedupe, :now, 5, :now, :now)
                       ON CONFLICT (kind, dedupe_key) WHERE dedupe_key IS NOT NULL AND status IN ('queued', 'running') DO NOTHING""",
                    MapSqlParameterSource().addValue("id", UUID.fromString(Uuid7.generate()))
                        .addValue("payload", """{"fanout":true,"run_id":"$run","reason":"$reason","after":"$next"}""")
                        .addValue("dedupe", "eligibility-fanout:$run:$next").addValue("now", now),
                )
            }
        }
        log.info("eligibility fan-out run={} enqueued={}", run, size)
    }
}

/** SMS texts of the eligibility notifications (en, te, hi). Only the scheme name / a date: no personal data. PLACEHOLDER wording pending NGO sign-off. */
object EligibilityMessages {
    private val UNLOCKED = mapOf(
        "en" to "BOCW Welfare Board: good news, the benefit \"{scheme}\" is now available to you. Please contact your field worker or the NGO helpline to apply.",
        "te" to "BOCW సంక్షేమ బోర్డు: శుభవార్త, \"{scheme}\" ప్రయోజనం ఇప్పుడు మీకు అందుబాటులో ఉంది. దరఖాస్తు కోసం మీ ఫీల్డ్ వర్కర్ లేదా NGO హెల్ప్‌లైన్‌ను సంప్రదించండి.",
        "hi" to "BOCW कल्याण बोर्ड: खुशखबरी, \"{scheme}\" लाभ अब आपके लिए उपलब्ध है। आवेदन के लिए अपने फील्ड वर्कर या NGO हेल्पलाइन से संपर्क करें।",
    )
    private val RENEWAL = mapOf(
        "en" to "BOCW Welfare Board: your registration ends on {date}. Renew before this date to keep all benefits, including the death benefit.",
        "te" to "BOCW సంక్షేమ బోర్డు: మీ నమోదు {date} న ముగుస్తుంది. మరణ ప్రయోజనంతో సహా అన్ని ప్రయోజనాలు కొనసాగడానికి ఈ తేదీలోపు పునరుద్ధరించండి.",
        "hi" to "BOCW कल्याण बोर्ड: आपका पंजीकरण {date} को समाप्त हो रहा है। मृत्यु लाभ सहित सभी लाभ बनाए रखने के लिए इस तिथि से पहले नवीनीकरण करें।",
    )
    private val DATE = java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy")

    fun unlocked(language: String, scheme: String) = UNLOCKED.getValue(language).replace("{scheme}", scheme)
    fun renewal(language: String, validUntil: LocalDate) = RENEWAL.getValue(language).replace("{date}", DATE.format(validUntil))
}

/** Sends the notification jobs queued by the nightly job (dispatched by type from the shared `notification` handler). */
@Component
class EligibilityNotifications(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val columns: EncryptedColumns,
    private val sms: SmsSender,
    private val mapper: com.fasterxml.jackson.databind.ObjectMapper,
) : org.bocw.platform.jobs.NotificationSender {
    override val types = setOf("scheme_unlocked", "renewal_due")

    override fun deliver(job: ClaimedJob) = handle(job)

    private class Target(val phoneEnc: ByteArray?, val language: String?, val status: String)

    fun handle(job: ClaimedJob) {
        val type = job.payload.path("type").asText("")
        val workerId = job.payload.path("worker_id").asText(null)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw JobFailure("invalid payload", retryable = false)
        if (type != "scheme_unlocked" && type != "renewal_due") throw JobFailure("unknown notification type", retryable = false)
        val prepared = tx.run(RlsContext.system()) {
            val t = named.query("SELECT phone_enc, preferred_language, status FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to workerId)) { rs, _ ->
                Target(rs.getBytes(1), rs.getString(2), rs.getString(3))
            }.firstOrNull()
            if (t == null || t.phoneEnc == null || t.status == "deceased") return@run null
            val language = ReceiptTemplates.languageFor(t.language)
            val phone = runCatching { columns.forRow("worker", workerId, workerId).dec("phone_enc", t.phoneEnc) }.getOrNull() ?: return@run null // erased
            val text = if (type == "scheme_unlocked") {
                val schemeId = job.payload.path("scheme_id").asText(null)?.let { UUID.fromString(it) } ?: throw JobFailure("invalid payload", retryable = false)
                val row = named.query("SELECT name_en, names_i18n::text FROM scheme WHERE id = :s", mapOf("s" to schemeId)) { rs, _ -> rs.getString(1) to rs.getString(2) }.firstOrNull() ?: return@run null
                EligibilityMessages.unlocked(language, SchemeNames.localise(row.first, row.second?.let { mapper.readTree(it) }, listOf(language)))
            } else {
                val until = job.payload.path("valid_until").asText(null)?.let { LocalDate.parse(it) } ?: throw JobFailure("invalid payload", retryable = false)
                EligibilityMessages.renewal(language, until)
            }
            phone to text
        } ?: return
        try {
            sms.send(prepared.first, prepared.second)
        } catch (e: RuntimeException) {
            throw JobFailure("sms send failed") // never echo the provider's message: it may contain the number
        }
    }
}

object SchemeNames {
    /** First preferred language that has a name in `names_i18n`, else the English name. */
    fun localise(nameEn: String, i18n: com.fasterxml.jackson.databind.JsonNode?, languages: List<String>): String {
        if (i18n == null || !i18n.isObject) return nameEn
        for (l in languages) i18n.path(l).asText(null)?.takeIf { it.isNotBlank() }?.let { return it }
        return nameEn
    }
}
