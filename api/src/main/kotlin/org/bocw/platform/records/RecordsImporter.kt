package org.bocw.platform.records

import java.sql.Timestamp
import java.time.Clock
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.Biz
import org.bocw.platform.enrollment.WorkerErasureHook
import org.bocw.platform.enrollment.WorkerRepository
import org.bocw.platform.identity.MockOtpSender
import org.bocw.platform.identity.OtpSender
import org.bocw.platform.identity.WorkerRecordSignIn
import org.bocw.shared.id.Uuid7
import org.bocw.shared.text.TextNormalizer
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service

/** Why an import may not run. The message is for the person at the keyboard. */
class ImportRefused(message: String) : IllegalStateException(message)

/**
 * Real people's details go only onto a server that real people sign in to: profile `prod`, codes that really arrive by SMS, no shared tester
 * code or password login, and somebody at the NGO who has agreed to it. Everywhere else only the made-up sheet may be loaded.
 */
@Component
class ImportGuard(private val env: Environment, private val props: AppProperties, private val sender: OtpSender) {
    fun real(privacyApprovedBy: String?) {
        val stops = buildList {
            if (!env.acceptsProfiles(Profiles.of("prod & !beta & !dev"))) add("this is a test server (it needs the profile prod alone)")
            if (props.identity.testerOtp.isNotEmpty()) add("a shared tester code can sign in as anybody")
            if (props.identity.devAdminLogin.enabled) add("the test password login for the office is on")
            if (sender is MockOtpSender) add("sign-in codes are not sent by SMS yet")
            if (privacyApprovedBy.isNullOrBlank() || privacyApprovedBy.trim().length < 3) add("nobody at the NGO is named as having approved it (--privacy-approved-by)")
        }
        if (stops.isNotEmpty()) throw ImportRefused("Real records may not be loaded here: ${stops.joinToString("; ")}.")
    }

    fun sample() {
        if (env.acceptsProfiles(Profiles.of("prod"))) throw ImportRefused("Made-up records may not be loaded on the real server.")
    }
}

/** What an import did, in counts and sheet positions. Holds nothing that says who anybody is. */
class ImportReport(
    val lines: Map<String, Int>, val workers: Int, val added: Int, val changed: Int, val unchanged: Int, val skipped: Int,
    val sharedPhones: Int, val withoutPhone: Int, val findings: List<Finding>,
) {
    fun text(): String = buildString {
        appendLine("Lines read: ${lines.values.sum()} (${lines.entries.joinToString { "${it.key} ${it.value}" }})")
        appendLine("Workers after joining the same people: $workers")
        appendLine("Added $added, changed $changed, already up to date $unchanged, left out $skipped")
        appendLine("Mobiles used by several workers: $sharedPhones. Workers without a usable mobile: $withoutPhone")
        appendLine(if (findings.isEmpty()) "Nothing to check." else "To check (the list says where in the sheet):")
        findings.groupingBy { it.code }.eachCount().entries.sortedByDescending { it.value }.forEach { appendLine("  ${it.key}: ${it.value}") }
    }

    fun csv(): String = findings.joinToString("\n", "sheet_line,what\n", "\n") { "${it.ref},${it.code}" }
}

/**
 * Loads the NGO's workbook into camp_record / camp_visit, on the server itself. Safe to run again with a newer copy: people are found again by
 * registration number or by name with mobile, receipt or camp, unchanged ones are left alone, and what staff typed in later is not overwritten.
 */
@Service
class RecordsImporter(
    private val jdbc: JdbcTemplate, private val rls: RlsTransactions, private val columns: EncryptedColumns, private val workers: WorkerRepository,
    private val audit: AuditService, private val guard: ImportGuard, private val clock: Clock,
    private val eligibility: org.bocw.platform.eligibility.EligibilityRecomputeService, private val tokens: org.bocw.platform.identity.TokenService,
) {
    private val blind: BlindIndex get() = columns.blind

    fun importReal(tabs: List<SheetTab>, privacyApprovedBy: String?): ImportReport {
        guard.real(privacyApprovedBy)
        return load(tabs, "real", "privacy approved by: ${privacyApprovedBy!!.trim().take(120)}")
    }

    fun importSample(tabs: List<SheetTab>): ImportReport {
        guard.sample()
        return load(tabs, "sample", null)
    }

    private enum class Outcome { ADDED, CHANGED, UNCHANGED, SKIPPED }

    private fun load(tabs: List<SheetTab>, kind: String, reason: String?): ImportReport {
        val sheet = CampSheet(Biz.todayJava(clock)).clean(tabs)
        val merged = MergeRows.merge(sheet.rows)
        val findings = sheet.findings.toMutableList()
        merged.clashes.forEach { refs -> refs.forEach { findings += Finding(it, "registration.on_different_names") } }
        merged.doubtful.forEach { (a, b) -> findings += Finding("$a+$b", "maybe_the_same_person") }
        val twice = merged.doubtful.flatMap { listOf(it.first, it.second) }.toSet()
        audit.recordAs(AuditActor.SYSTEM, "records.import.start", "camp_record", null, reason, mapOf("kind" to kind, "workers" to merged.workers.size.toString()))

        val regions = rls.run(RlsContext.system()) { merged.workers.map { it.district }.distinct().associateWith(::region) }
        val used = HashSet<UUID>()
        val joined = ArrayList<Finding>()
        val done = HashMap<Outcome, Int>()
        for (chunk in merged.workers.chunked(CHUNK)) {
            // counted and remembered only after the commit, so a chunk is either loaded or not
            val part = rls.run(RlsContext.system()) {
                jdbc.queryForList("SELECT set_config('app.quiet_changes', 'on', true)")
                chunk.map { w ->
                    val checks = (w.checks + if (w.refs.any { it in twice }) setOf("maybe_twice") else emptySet()).sorted()
                    one(w, regions.getValue(w.district), checks, used, joined).also { if (it == Outcome.SKIPPED) findings += Finding(w.refs.first(), "removed_earlier") }
                }
            }
            part.forEach { done.merge(it, 1, Int::plus) }
        }
        findings += joined
        val phones = merged.workers.mapNotNull { it.phone }.groupingBy { it }.eachCount()
        val report = ImportReport(
            sheet.tabs, merged.workers.size, done[Outcome.ADDED] ?: 0, done[Outcome.CHANGED] ?: 0, done[Outcome.UNCHANGED] ?: 0, done[Outcome.SKIPPED] ?: 0,
            phones.values.count { it > 1 }, merged.workers.count { it.phone == null }, findings,
        )
        audit.recordAs(
            AuditActor.SYSTEM, "records.import.done", "camp_record", null, reason,
            mapOf("kind" to kind, "added" to report.added.toString(), "changed" to report.changed.toString(), "unchanged" to report.unchanged.toString(), "skipped" to report.skipped.toString()),
        )
        return report
    }

    private class Known(val workerId: UUID, val recordId: UUID?, val mark: ByteArray?, val removed: Boolean, val imported: Boolean, val name: ByteArray?, val byStaff: Boolean = false)

    private fun one(w: CampWorker, regionId: UUID, checks: List<String>, used: MutableSet<UUID>, joined: MutableList<Finding>): Outcome {
        val name = TextNormalizer.nameForBlindIndex(w.name)
        val registration = w.registrationNo?.let(Registration::signInKey)?.let { WorkerRecordSignIn.registrationIndex(blind, it) }
        val person = blind.hash("camp_person", personKey(w, name))
        if (suppressed(person) || (registration != null && suppressed(registration))) return Outcome.SKIPPED

        var clash = false
        var known: Known? = null
        if (registration != null) {
            known = find("r.registration_bidx = ?", registration).firstOrNull { it.workerId !in used }
            if (known != null && !known.removed && !agrees(known, name)) {
                // the number is already on somebody else here: it proves nothing about either of them any more, unless staff read it off the card
                if (known.byStaff) joined += Finding(w.refs.first(), "registration.kept_by_staff")
                else jdbc.update(
                    "UPDATE camp_record SET registration_bidx = NULL, needs_check = array_append(array_remove(needs_check, 'registration_clash'), 'registration_clash'), version = version + 1 WHERE id = ?",
                    known.recordId,
                )
                known = null; clash = true
            }
            // staff may have written the number down already for somebody who was enrolled in the app
            if (known == null && !clash) {
                val typed = withNumber(Registration.signInKey(w.registrationNo)!!)
                if (typed != null && agrees(typed, name)) known = typed.takeIf { it.workerId !in used } else if (typed != null) clash = true
            }
        }
        if (known == null) known = find("r.person_key = ?", person).firstOrNull { it.workerId !in used }
        if (known == null && w.phone != null) known = alreadyOnPlatform(blind.phone(w.phone)!!, name)?.takeIf { it.workerId !in used }
        if (known?.removed == true) return Outcome.SKIPPED

        val flags = if (clash && "registration_clash" !in checks) (checks + "registration_clash").sorted() else checks
        val index = registration.takeUnless { clash }
        val mark = blind.hash("camp_mark", describe(w, flags))
        val id = known?.workerId ?: UUID.fromString(Uuid7.generate())
        used += id
        if (known != null && BlindIndex.equal(known.mark, mark)) return Outcome.UNCHANGED

        val phone = w.phone?.let { blind.phone(it) }
        // whoever has the number already shares it from now on; the unique index would refuse the second one otherwise
        val shared = phone != null && jdbc.queryForObject("SELECT count(*) FROM worker WHERE phone_bidx = ? AND id <> ? AND deleted_at IS NULL", Int::class.java, phone, id)!! > 0
        // whoever had it alone until now can no longer get in by SMS alone: the report says so, because they may need a code from staff
        if (shared && jdbc.update("UPDATE worker SET phone_shared = true WHERE phone_bidx = ? AND id <> ? AND NOT phone_shared", phone, id) > 0) joined += Finding(w.refs.first(), "mobile.now_shared")
        val before = if (known?.imported == true) jdbc.query("SELECT phone_bidx FROM worker WHERE id = ?", { rs, _ -> java.util.Optional.ofNullable(rs.getBytes(1)) }, id).firstOrNull()?.orElse(null) else null
        val cols = workers.columnsFor(id, mapOf("full_name" to w.name, "phone" to w.phone, "present_district" to w.district)).also {
            it["phone_shared"] = shared; it["record_source"] = "import"
        }
        if (known == null) workers.insert(id, regionId, null, cols + ("is_migrant" to false))
        else if (known.imported) {   // a person staff have edited since keeps the staff's version
            workers.update(id, workers.currentVersion(id)!!, cols)
            if (before != null && (phone == null || !BlindIndex.equal(before, phone))) tokens.revokeForSubject("worker", id, "phone_changed")      // whoever holds the old phone
        }
        record(known?.recordId, id, w, index, person, mark, flags)
        jdbc.update("DELETE FROM camp_visit WHERE worker_id = ?", id)
        jdbc.batchUpdate(
            "INSERT INTO camp_visit (id, worker_id, camp_date, district, mandal, site, field_worker) VALUES (?, ?, ?, ?, ?, ?, ?)",
            w.camps.map { c -> arrayOf<Any?>(UUID.fromString(Uuid7.generate()), id, c.date?.let(java.sql.Date::valueOf), c.district, c.mandal, c.site, c.fieldWorker) },
        )
        // their first look at the app is not an empty page: what they can get, or what is missing for it, is worked out here and now
        eligibility.recomputeInTx(id, Biz.todayJava(clock))
        return if (known == null) Outcome.ADDED else Outcome.CHANGED
    }

    private fun record(existing: UUID?, workerId: UUID, w: CampWorker, registration: ByteArray?, person: ByteArray, mark: ByteArray, checks: List<String>) {
        val id = existing ?: UUID.fromString(Uuid7.generate())
        val rc = columns.forRow("camp_record", id, workerId)
        jdbc.update(
            """INSERT INTO camp_record (id, worker_id, registration_no_enc, registration_bidx, receipt_no_enc, village_enc, card_status, card_received, is_renewal,
                                        has_eshram, has_pmsby, health_screened, needs_check, person_key, source_mark, imported_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, string_to_array(?, ','), ?, ?, ?)
               ON CONFLICT (id) DO UPDATE SET registration_no_enc = CASE WHEN camp_record.number_by_staff THEN camp_record.registration_no_enc ELSE excluded.registration_no_enc END,
                   registration_bidx = CASE WHEN camp_record.number_by_staff THEN camp_record.registration_bidx ELSE excluded.registration_bidx END,
                   receipt_no_enc = excluded.receipt_no_enc, village_enc = excluded.village_enc, card_status = excluded.card_status, card_received = excluded.card_received,
                   is_renewal = excluded.is_renewal, has_eshram = excluded.has_eshram, has_pmsby = excluded.has_pmsby, health_screened = excluded.health_screened,
                   needs_check = excluded.needs_check, person_key = excluded.person_key, source_mark = excluded.source_mark, imported_at = excluded.imported_at,
                   version = camp_record.version + 1""",
            id, workerId, rc.enc("registration_no_enc", w.registrationNo), registration, rc.enc("receipt_no_enc", w.receiptNo), rc.enc("village_enc", w.village),
            w.status.wire, w.received.wire, w.renewal, w.eshram, w.pmsby, w.healthScreening, checks.joinToString(","), person, mark, Timestamp.from(clock.instant()),
        )
    }

    private fun find(where: String, key: ByteArray): List<Known> = jdbc.query(
        """SELECT w.id, r.id, r.source_mark, w.deleted_at IS NOT NULL, w.record_source = 'import', w.full_name_enc, coalesce(r.number_by_staff, false)
             FROM camp_record r JOIN worker w ON w.id = r.worker_id WHERE $where ORDER BY r.id""",
        { rs, _ -> Known(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBytes(3), rs.getBoolean(4), rs.getBoolean(5), rs.getBytes(6), rs.getBoolean(7)) }, key,
    )

    /** Whoever has this number on a form that was filled in here. */
    private fun withNumber(key: String): Known? = jdbc.query(
        """SELECT w.id, r.id, r.source_mark, w.deleted_at IS NOT NULL, w.record_source = 'import', w.full_name_enc, coalesce(r.number_by_staff, false) FROM enrollment e JOIN worker w ON w.id = e.worker_id
             LEFT JOIN camp_record r ON r.worker_id = w.id WHERE e.registration_key = ? AND e.deleted_at IS NULL AND w.deleted_at IS NULL ORDER BY e.created_at DESC LIMIT 1""",
        { rs, _ -> Known(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBytes(3), rs.getBoolean(4), rs.getBoolean(5), rs.getBytes(6), rs.getBoolean(7)) }, key,
    ).firstOrNull()

    /** Somebody a field tech registered already: same mobile and an agreeing name. */
    private fun alreadyOnPlatform(phone: ByteArray, name: String): Known? = jdbc.query(
        """SELECT w.id, w.full_name_enc FROM worker w WHERE w.phone_bidx = ? AND w.deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM camp_record r WHERE r.worker_id = w.id) ORDER BY w.id""",
        { rs, _ -> Known(rs.getObject(1, UUID::class.java), null, null, removed = false, imported = false, name = rs.getBytes(2)) }, phone,
    ).firstOrNull { agrees(it, name) }

    private fun agrees(k: Known, name: String): Boolean {
        val theirs = columns.forRow("worker", k.workerId, k.workerId).dec("full_name_enc", k.name) ?: return false
        return MergeRows.samePerson(TextNormalizer.nameForBlindIndex(theirs), name)
    }

    private fun suppressed(mark: ByteArray) = jdbc.queryForObject("SELECT count(*) FROM camp_suppressed WHERE mark = ?", Int::class.java, mark)!! > 0

    private fun personKey(w: CampWorker, name: String): String = when {
        w.phone != null -> "$name|m|${w.phone}"
        w.receiptNo != null -> "$name|r|${w.receiptNo}"
        else -> "$name|c|${w.district}|${w.village.orEmpty().lowercase()}|${w.camps.firstOrNull()?.let { "${it.date}|${it.site.orEmpty().lowercase()}" }}"
    }

    /** Everything that is stored, so a changed cell is noticed and an unchanged line costs one lookup. */
    private fun describe(w: CampWorker, checks: List<String>): String = listOf(
        w.name, w.phone, w.district, w.village, w.receiptNo, w.registrationNo, w.status.wire, w.received.wire, w.renewal, w.eshram, w.pmsby, w.healthScreening, checks,
        w.camps.joinToString(";") { "${it.date},${it.district},${it.mandal},${it.site},${it.fieldWorker}" },
    ).joinToString("\u0001")

    private fun region(district: String): UUID {
        fun find(sql: String, vararg a: Any): UUID? = jdbc.query(sql, { rs, _ -> rs.getObject(1, UUID::class.java) }, *a).firstOrNull()
        find("SELECT id FROM region WHERE lower(district) = lower(?) AND deleted_at IS NULL ORDER BY (state = 'Telangana') DESC, created_at, id LIMIT 1", district)?.let { return it }
        val state = find("SELECT id FROM region WHERE state = 'Telangana' AND district IS NULL AND deleted_at IS NULL ORDER BY created_at, id LIMIT 1")
            ?: UUID.randomUUID().also { jdbc.update("INSERT INTO region (id, state, district) VALUES (?, 'Telangana', NULL)", it) }
        return UUID.randomUUID().also { jdbc.update("INSERT INTO region (id, state, district, parent_id) VALUES (?, 'Telangana', ?, ?)", it, district, state) }
    }

    private companion object { const val CHUNK = 100 }
}

/** Erasure: the worker's key is destroyed already; what is left are the lookups, the camps, and the marks that stop the next import. */
@Component
class CampRecordErasure(private val jdbc: JdbcTemplate) : WorkerErasureHook {
    override fun eraseWorker(workerId: UUID): List<String> {
        jdbc.update(
            """INSERT INTO camp_suppressed (mark) SELECT m FROM camp_record r, LATERAL (VALUES (r.person_key), (r.registration_bidx)) v (m)
                WHERE r.worker_id = ? AND m IS NOT NULL ON CONFLICT DO NOTHING""", workerId,
        )
        jdbc.update(
            """UPDATE camp_record SET registration_no_enc = NULL, registration_bidx = NULL, receipt_no_enc = NULL, village_enc = NULL, person_key = NULL, source_mark = '',
                      needs_check = '{}', deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), version = version + 1 WHERE worker_id = ?""",
            workerId,
        )
        jdbc.update("DELETE FROM camp_visit WHERE worker_id = ?", workerId)
        jdbc.update("DELETE FROM worker_signin_code WHERE worker_id = ?", workerId)
        return emptyList()
    }
}
