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

/**
 * SMS texts of the eligibility notifications, in the eight languages of the apps. They come from Ankita, never from the welfare board, and
 * don't say which benefit it is, since a phone is often shared. English is the source, the others are drafts for a native speaker; the
 * wording has to be approved by the NGO and registered for SMS (docs/TODO-PRODUCTION.md).
 */
object EligibilityMessages {
    private val UNLOCKED = mapOf(
        "en" to "Ankita: you can ask for a benefit now that you could not ask for before. Open the Ankita app or ask our field worker.",
        "te" to "Ankita: ఇప్పుడు మీరు ఒక కొత్త ప్రయోజనం అడగవచ్చు. Ankita యాప్ తెరవండి లేదా మా ఫీల్డ్ వర్కర్‌ను అడగండి.",
        "hi" to "Ankita: अब आप एक नया लाभ माँग सकते हैं। Ankita ऐप खोलिए या हमारे फ़ील्ड वर्कर से पूछिए।",
        "bho" to "Ankita: अब रउआ एगो नया लाभ माँग सकत बानी। Ankita ऐप खोलीं भा हमनी के फील्ड वर्कर से पूछीं।",
        "kn" to "Ankita: ಈಗ ನೀವು ಒಂದು ಹೊಸ ಸೌಲಭ್ಯ ಕೇಳಬಹುದು. Ankita ಆ್ಯಪ್ ತೆರೆಯಿರಿ ಅಥವಾ ನಮ್ಮ ಫೀಲ್ಡ್ ವರ್ಕರ್ ಅವರನ್ನು ಕೇಳಿ.",
        "ta" to "Ankita: இப்போது நீங்கள் ஒரு புதிய உதவியைக் கேட்கலாம். Ankita செயலியைத் திறங்கள் அல்லது எங்கள் களப் பணியாளரிடம் கேளுங்கள்.",
        "or" to "Ankita: ଏବେ ଆପଣ ଗୋଟିଏ ନୂଆ ସୁବିଧା ମାଗିପାରିବେ। Ankita ଆପ୍ ଖୋଲନ୍ତୁ କିମ୍ବା ଆମ ଫିଲ୍ଡ କର୍ମୀଙ୍କୁ ପଚାରନ୍ତୁ।",
        "ur" to "Ankita: اب آپ ایک نیا فائدہ مانگ سکتے ہیں۔ Ankita ایپ کھولیے یا ہمارے فیلڈ ورکر سے پوچھیے۔",
    )
    private val RENEWAL = mapOf(
        "en" to "Ankita: the date on your labour card ends on {date}. Renew it before that day. Our field worker helps you.",
        "te" to "Ankita: మీ లేబర్ కార్డు గడువు {date} న ముగుస్తుంది. ఆ రోజు కంటే ముందే రెన్యూ చేయించుకోండి. మా ఫీల్డ్ వర్కర్ మీకు సహాయం చేస్తారు.",
        "hi" to "Ankita: आपके लेबर कार्ड की तारीख {date} को खत्म होगी। उससे पहले उसे रिन्यू कराइए। हमारे फ़ील्ड वर्कर आपकी मदद करेंगे।",
        "bho" to "Ankita: रउआ लेबर कार्ड के तारीख {date} के खतम होई। ओकरा से पहिले रिन्यू कराईं। हमनी के फील्ड वर्कर रउआ मदद करी।",
        "kn" to "Ankita: ನಿಮ್ಮ ಲೇಬರ್ ಕಾರ್ಡ್ ಅವಧಿ {date} ರಂದು ಮುಗಿಯುತ್ತದೆ. ಅದಕ್ಕೂ ಮೊದಲು ನವೀಕರಿಸಿ. ನಮ್ಮ ಫೀಲ್ಡ್ ವರ್ಕರ್ ನಿಮಗೆ ಸಹಾಯ ಮಾಡುತ್ತಾರೆ.",
        "ta" to "Ankita: உங்கள் தொழிலாளர் அட்டையின் தேதி {date} அன்று முடிகிறது. அதற்கு முன் புதுப்பியுங்கள். எங்கள் களப் பணியாளர் உதவுவார்.",
        "or" to "Ankita: ଆପଣଙ୍କ ଲେବର କାର୍ଡର ତାରିଖ {date} ରେ ସରିବ। ତା ଆଗରୁ ନବୀକରଣ କରନ୍ତୁ। ଆମ ଫିଲ୍ଡ କର୍ମୀ ଆପଣଙ୍କୁ ସାହାଯ୍ୟ କରିବେ।",
        "ur" to "Ankita: آپ کے لیبر کارڈ کی تاریخ {date} کو ختم ہوگی۔ اس سے پہلے اسے رینیو کرائیے۔ ہمارے فیلڈ ورکر آپ کی مدد کریں گے۔",
    )
    /** The form takes nobody of 60 or more, so "renew it" alone could send them for nothing; the pension needs the card they still have. The board has not said yet which it is. */
    private val PENSION = mapOf(
        "en" to "Ankita: the date on your labour card ends on {date}. Before that day ask our field worker: at 60 it may be the pension instead of a new card.",
        "te" to "Ankita: మీ లేబర్ కార్డు గడువు {date} న ముగుస్తుంది. ఆ రోజు కంటే ముందే మా ఫీల్డ్ వర్కర్‌ను అడగండి: 60 ఏళ్ళకు కొత్త కార్డు బదులు పెన్షన్ రావచ్చు.",
        "hi" to "Ankita: आपके लेबर कार्ड की तारीख {date} को खत्म होगी। उससे पहले हमारे फ़ील्ड वर्कर से पूछिए: 60 साल पर नए कार्ड की जगह पेंशन हो सकती है।",
        "bho" to "Ankita: रउआ लेबर कार्ड के तारीख {date} के खतम होई। ओकरा से पहिले हमनी के फील्ड वर्कर से पूछीं: 60 साल पर नया कार्ड के जगह पेंशन हो सकेला।",
        "kn" to "Ankita: ನಿಮ್ಮ ಲೇಬರ್ ಕಾರ್ಡ್ ಅವಧಿ {date} ರಂದು ಮುಗಿಯುತ್ತದೆ. ಅದಕ್ಕೂ ಮೊದಲು ನಮ್ಮ ಫೀಲ್ಡ್ ವರ್ಕರ್ ಅವರನ್ನು ಕೇಳಿ: 60 ವರ್ಷಕ್ಕೆ ಹೊಸ ಕಾರ್ಡ್ ಬದಲು ಪಿಂಚಣಿ ಇರಬಹುದು.",
        "ta" to "Ankita: உங்கள் தொழிலாளர் அட்டையின் தேதி {date} அன்று முடிகிறது. அதற்கு முன் எங்கள் களப் பணியாளரிடம் கேளுங்கள்: 60 வயதில் புதிய அட்டைக்குப் பதில் ஓய்வூதியம் இருக்கலாம்.",
        "or" to "Ankita: ଆପଣଙ୍କ ଲେବର କାର୍ଡର ତାରିଖ {date} ରେ ସରିବ। ତା ଆଗରୁ ଆମ ଫିଲ୍ଡ କର୍ମୀଙ୍କୁ ପଚାରନ୍ତୁ: 60 ବର୍ଷରେ ନୂଆ କାର୍ଡ ବଦଳରେ ପେନସନ ହୋଇପାରେ।",
        "ur" to "Ankita: آپ کے لیبر کارڈ کی تاریخ {date} کو ختم ہوگی۔ اس سے پہلے ہمارے فیلڈ ورکر سے پوچھیے: 60 سال پر نئے کارڈ کی جگہ پنشن ہو سکتی ہے۔",
    )
    private val DATE = java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy")

    fun unlocked(language: String) = UNLOCKED.getValue(language)
    fun renewal(language: String, validUntil: LocalDate, birthYear: Int? = null) = (if (birthYear != null && validUntil.year - birthYear >= 60) PENSION else RENEWAL).getValue(language).replace("{date}", DATE.format(validUntil))
}

/** Sends the notification jobs queued by the nightly job (dispatched by type from the shared `notification` handler). */
@Component
class EligibilityNotifications(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val columns: EncryptedColumns,
    private val sms: SmsSender,
) : org.bocw.platform.jobs.NotificationSender {
    override val types = setOf("scheme_unlocked", "renewal_due")

    override fun deliver(job: ClaimedJob) = handle(job)

    private class Target(val phoneEnc: ByteArray?, val language: String?, val status: String, val tracked: Boolean, val birthYear: Int?)

    fun handle(job: ClaimedJob) {
        val type = job.payload.path("type").asText("")
        val workerId = job.payload.path("worker_id").asText(null)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw JobFailure("invalid payload", retryable = false)
        if (type != "scheme_unlocked" && type != "renewal_due") throw JobFailure("unknown notification type", retryable = false)
        val prepared = tx.run(RlsContext.system()) {
            val t = named.query("SELECT phone_enc, preferred_language, status, ${EligibilityRecomputeService.TRACKED}, birth_year FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to workerId)) { rs, _ ->
                Target(rs.getBytes(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), (rs.getObject(5) as Number?)?.toInt())
            }.firstOrNull()
            if (t == null || t.phoneEnc == null || t.status == "deceased" || !t.tracked) return@run null
            val language = ReceiptTemplates.languageFor(t.language)
            val phone = runCatching { columns.forRow("worker", workerId, workerId).dec("phone_enc", t.phoneEnc) }.getOrNull() ?: return@run null // erased
            val text = if (type == "scheme_unlocked") {
                EligibilityMessages.unlocked(language)
            } else {
                val until = job.payload.path("valid_until").asText(null)?.let { LocalDate.parse(it) } ?: throw JobFailure("invalid payload", retryable = false)
                EligibilityMessages.renewal(language, until, t.birthYear)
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
