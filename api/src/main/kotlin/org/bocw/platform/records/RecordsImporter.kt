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
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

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
        val hidden = hiddenPeople()
        val used = LinkedHashSet<UUID>()
        val claimed = takenBy(merged.workers, twice)
        val joined = ArrayList<Finding>()
        val done = HashMap<Outcome, Int>()
        for (chunk in merged.workers.chunked(CHUNK)) {
            // counted and remembered only after the commit, so a chunk is either loaded or not
            val part = rls.run(RlsContext.system()) {
                jdbc.queryForList("SELECT set_config('app.quiet_changes', 'on', true)")
                chunk.map { w ->
                    // whatever is odd about one line, the others are loaded: it is put back as it was, and named in the report
                    jdbc.execute("SAVEPOINT one_line")
                    val said = joined.size; val people = used.size
                    try {
                        one(w, regions.getValue(w.district), checksOf(w, twice), hidden, used, claimed, joined).also { jdbc.execute("RELEASE SAVEPOINT one_line") }
                    } catch (e: RuntimeException) {
                        log.warn("line not loaded at={} type={}", w.refs.first(), e.javaClass.simpleName)
                        jdbc.execute("ROLLBACK TO SAVEPOINT one_line")
                        while (joined.size > said) joined.removeAt(joined.lastIndex)
                        if (used.size > people) used.remove(used.last())
                        joined += Finding(w.refs.first(), "line_not_loaded")
                        Outcome.SKIPPED
                    }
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

    private fun checksOf(w: CampWorker, twice: Set<String>) = (w.checks + if (w.refs.any { it in twice }) setOf("maybe_twice") else emptySet()).sorted()

    /** Whoever a line of this copy names for sure, or says the same about as before. A line that only looks like them does not get their record. */
    private fun takenBy(all: List<CampWorker>, twice: Set<String>): Set<UUID> = all.chunked(500).flatMapTo(HashSet()) { part ->
        val sure = part.flatMap { keysOf(it).sure }
        val numbers = part.mapNotNull { w -> w.registrationNo?.let(Registration::signInKey)?.let { WorkerRecordSignIn.registrationIndex(blind, it) } }
        val marks = part.map { blind.hash("camp_mark", describe(it, checksOf(it, twice))) }
        rls.run(RlsContext.system()) {
            jdbc.query("SELECT worker_id FROM camp_record WHERE person_keys && $HASHES OR source_mark = ANY($HASHES) OR registration_bidx = ANY($HASHES)", { rs, _ -> rs.getObject(1, UUID::class.java) }, hex(sure), hex(marks), hex(numbers))
        }
    }

    private class Known(val workerId: UUID, val recordId: UUID?, val mark: ByteArray?, val removed: Boolean, val imported: Boolean, val name: ByteArray?, val byStaff: Boolean = false)

    private fun one(w: CampWorker, regionId: UUID, checks: List<String>, hidden: List<Hidden>, used: MutableSet<UUID>, claimed: Set<UUID>, joined: MutableList<Finding>): Outcome {
        fun left(why: String = "removed_earlier"): Outcome { joined += Finding(w.refs.first(), why); return Outcome.SKIPPED }
        val name = TextNormalizer.nameForBlindIndex(w.name)
        val key = w.registrationNo?.let(Registration::signInKey)
        val registration = key?.let { WorkerRecordSignIn.registrationIndex(blind, it) }
        val keys = keysOf(w)
        val mobile = blind.phone(w.phone)
        val erased = keys.sure.any(::suppressed) || (registration != null && suppressed(registration)) || RemovedPerson.withMobile(blind, blind.name(w.name), mobile)?.let(::suppressed) == true
        // somebody who came back by their own wish, or whose second record was the one that was erased, has a living record: the line belongs to that one
        if (erased && !lives(keys, name, key, registration, mobile)) {
            // a card number alone can have been on the wrong person, so that is only a guess
            val surely = keys.sure.any(::suppressed) || RemovedPerson.withMobile(blind, blind.name(w.name), mobile)?.let(::suppressed) == true
            return left(if (surely) "removed_earlier" else "maybe_removed_earlier")
        }

        val gone = seen(hidden, w, name, key, mobile)
        var clash = false
        var known: Known? = null
        if (registration != null) {
            known = find("r.registration_bidx = ?", registration).firstOrNull()
            if (known != null && known.workerId in used) {
                // another line of this copy is that person already, and has the number
                joined += Finding(w.refs.first(), if (known.byStaff) "registration.kept_by_staff" else "registration.on_different_names")
                known = null; clash = true
            } else if (known != null && known.removed && !agrees(known, name)) {
                known = null      // the number was written on the wrong person, who is hidden: it goes to whoever this line names
            } else if (known != null && !known.removed && !agrees(known, name)) {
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
                val typed = withNumber(key!!)
                if (typed != null && typed.workerId !in used && agrees(typed, name)) known = typed else if (typed != null) clash = true
            }
        }
        val flags = if (clash && "registration_clash" !in checks) (checks + "registration_clash").sorted() else checks
        val index = registration.takeUnless { clash }
        val mark = blind.hash("camp_mark", describe(w, flags))
        // A hidden record can be the second one of somebody who has another: then the line belongs to the one that is in use. Where somebody of this
        // line was hidden or erased, a relative with a similar name on the same phone must not get what it says.
        if (known == null || known.removed) {
            val same = keys.sure.flatMap(::byKey).filter { it.workerId !in used }
            val exact = erased || known != null || same.any { it.removed } || (gone != null && gone <= Seen.MOBILE)
            val inUse = same.firstOrNull { !it.removed }
                ?: mobile?.let { m -> alreadyOnPlatform(m, name, w, index, exact) { it !in used && it !in claimed } }
                ?: key?.takeIf { exact && !clash }?.let(::withNumber)?.takeIf { it.workerId !in used && sameName(it, name) }
            known = inUse ?: known ?: same.firstOrNull()
        }
        if (known == null) {
            val alike = keys.camps.flatMap(::byKey).distinctBy { it.workerId }.filter { it.workerId !in used }
            val free = alike.filter { it.workerId !in claimed && fits(it, w, index) }; val here = free.filter { !it.removed }
            // the mobile or the receipt is new. Same name, village and camp, and nobody else in this copy is that person: it is them
            known = if (keys.sure.isEmpty()) alike.firstOrNull { BlindIndex.equal(it.mark, mark) } ?: here.firstOrNull() else here.singleOrNull()?.takeIf { keys.campsAreEnough }
            if (known == null && gone == Seen.SAME) return left(hiddenOr(name, mobile))
            if (known == null && gone == Seen.SIMILAR) return left("maybe_removed_earlier")
            // somebody of this name from this village, or at this camp on that day, was erased or is hidden: left out, and the report says that it is a guess
            if (known == null && here.isNotEmpty()) joined += Finding(w.refs.first(), "maybe_here_already")
            if (known == null && (keys.telling.any(::suppressed) || (keys.sure.isEmpty() && keys.camps.any(::suppressed)) || (free.any { it.removed } && (keys.sure.isEmpty() || keys.campsAreEnough)))) return left("maybe_removed_earlier")
            // only the name and the district are the same, which says little: added, and the report says so, because an erased person must not come back unseen
            if (known == null && (gone == Seen.NAME || free.any { it.removed } || RemovedPerson.inDistrict(blind, blind.name(w.name), w.district)?.let(::suppressed) == true)) joined += Finding(w.refs.first(), "added_but_name_was_removed")
            // the same mobile under another name: a family shares phones, or it is the same person written differently
            if (known == null && (gone == Seen.MOBILE || RemovedPerson.mobile(blind, mobile)?.let(::suppressed) == true)) joined += Finding(w.refs.first(), "added_but_mobile_was_removed")
            if (known == null && gone == Seen.CARD) joined += Finding(w.refs.first(), "added_but_card_was_removed")
        }
        if (known?.removed == true) return left(hiddenOr(name, mobile))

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
        // two records cannot hold one number, and it opens nothing for a hidden one; when that one is brought back, somebody has to look at it
        if (index != null) jdbc.update(
            """UPDATE camp_record r SET registration_bidx = NULL, needs_check = array_append(array_remove(r.needs_check, 'registration_clash'), 'registration_clash'), version = r.version + 1
                 FROM worker h WHERE h.id = r.worker_id AND h.deleted_at IS NOT NULL AND r.registration_bidx = ? AND r.worker_id <> ?""", index, id,
        )
        record(known?.recordId, id, w, index, keys.sure + keys.camps, mark, flags)
        jdbc.update("DELETE FROM camp_visit WHERE worker_id = ?", id)
        jdbc.batchUpdate(
            "INSERT INTO camp_visit (id, worker_id, camp_date, district, mandal, site, field_worker) VALUES (?, ?, ?, ?, ?, ?, ?)",
            w.camps.map { c -> arrayOf<Any?>(UUID.fromString(Uuid7.generate()), id, c.date?.let(java.sql.Date::valueOf), c.district, c.mandal, c.site, c.fieldWorker) },
        )
        // their first look at the app is not an empty page: what they can get, or what is missing for it, is worked out here and now
        eligibility.recomputeInTx(id, Biz.todayJava(clock))
        return if (known == null) Outcome.ADDED else Outcome.CHANGED
    }

    private fun record(existing: UUID?, workerId: UUID, w: CampWorker, registration: ByteArray?, keys: List<ByteArray>, mark: ByteArray, checks: List<String>) {
        val id = existing ?: UUID.fromString(Uuid7.generate())
        val rc = columns.forRow("camp_record", id, workerId)
        jdbc.update(
            """INSERT INTO camp_record (id, worker_id, registration_no_enc, registration_bidx, receipt_no_enc, village_enc, card_status, card_received, is_renewal,
                                        has_eshram, has_pmsby, health_screened, needs_check, person_key, person_keys, source_mark, imported_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, string_to_array(?, ','), ?, $HASHES, ?, ?)
               ON CONFLICT (id) DO UPDATE SET registration_no_enc = CASE WHEN camp_record.number_by_staff THEN camp_record.registration_no_enc ELSE excluded.registration_no_enc END,
                   registration_bidx = CASE WHEN camp_record.number_by_staff THEN camp_record.registration_bidx ELSE excluded.registration_bidx END,
                   receipt_no_enc = excluded.receipt_no_enc, village_enc = excluded.village_enc, card_status = excluded.card_status, card_received = excluded.card_received,
                   is_renewal = excluded.is_renewal, has_eshram = excluded.has_eshram, has_pmsby = excluded.has_pmsby, health_screened = excluded.health_screened,
                   needs_check = excluded.needs_check, person_key = excluded.person_key,
                   person_keys = ARRAY(SELECT DISTINCT k FROM unnest(camp_record.person_keys || excluded.person_keys) k), source_mark = excluded.source_mark, imported_at = excluded.imported_at,
                   version = camp_record.version + 1""",
            id, workerId, rc.enc("registration_no_enc", w.registrationNo), registration, rc.enc("receipt_no_enc", w.receiptNo), rc.enc("village_enc", w.village),
            w.status.wire, w.received.wire, w.renewal, w.eshram, w.pmsby, w.healthScreening, checks.joinToString(","), keys.first(), hex(keys), mark, Timestamp.from(clock.instant()),
        )
    }

    private fun find(where: String, key: ByteArray): List<Known> = jdbc.query(
        """SELECT w.id, r.id, r.source_mark, w.deleted_at IS NOT NULL, w.record_source = 'import', w.full_name_enc, coalesce(r.number_by_staff, false)
             FROM camp_record r JOIN worker w ON w.id = r.worker_id WHERE $where ORDER BY r.id""",
        { rs, _ -> Known(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBytes(3), rs.getBoolean(4), rs.getBoolean(5), rs.getBytes(6), rs.getBoolean(7)) }, key,
    )

    private fun byKey(key: ByteArray) = find("r.person_keys @> ARRAY[?]::bytea[]", key)

    /** Nothing on record says that it is somebody else: another card number, or another receipt. */
    private fun fits(k: Known, w: CampWorker, registration: ByteArray?): Boolean {
        if (k.recordId == null) return true
        val rc = columns.forRow("camp_record", k.recordId, k.workerId)
        return jdbc.query("SELECT registration_bidx, receipt_no_enc, registration_no_enc FROM camp_record WHERE id = ?", { rs, _ ->
            // a hidden record may have given its number up, but it still says which one it was
            val number = rs.getBytes(1) ?: if (k.removed) rc.dec("registration_no_enc", rs.getBytes(3))?.let(Registration::signInKey)?.let { WorkerRecordSignIn.registrationIndex(blind, it) } else null
            val receipt = rc.dec("receipt_no_enc", rs.getBytes(2))
            (number == null || registration == null || BlindIndex.equal(number, registration)) && (receipt == null || w.receiptNo == null || receipt == w.receiptNo)
        }, k.recordId).all { it }
    }

    /** Whoever has this number on a form that was filled in here. */
    private fun withNumber(key: String): Known? = jdbc.query(
        """SELECT w.id, r.id, r.source_mark, w.deleted_at IS NOT NULL, w.record_source = 'import', w.full_name_enc, coalesce(r.number_by_staff, false) FROM enrollment e JOIN worker w ON w.id = e.worker_id
             LEFT JOIN camp_record r ON r.worker_id = w.id WHERE e.registration_key = ? AND e.deleted_at IS NULL AND w.deleted_at IS NULL ORDER BY e.created_at DESC LIMIT 1""",
        { rs, _ -> Known(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBytes(3), rs.getBoolean(4), rs.getBoolean(5), rs.getBytes(6), rs.getBoolean(7)) }, key,
    ).firstOrNull()

    /** Somebody a field tech registered already, with an agreeing name; or somebody from the list whose new mobile staff wrote down first, with the same name. */
    private fun alreadyOnPlatform(phone: ByteArray, name: String, w: CampWorker, registration: ByteArray?, exact: Boolean, free: (UUID) -> Boolean): Known? = jdbc.query(
        """SELECT w.id, r.id, r.source_mark, w.record_source = 'import', w.full_name_enc, coalesce(r.number_by_staff, false)
             FROM worker w LEFT JOIN camp_record r ON r.worker_id = w.id WHERE w.phone_bidx = ? AND w.deleted_at IS NULL ORDER BY w.id""",
        { rs, _ -> Known(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBytes(3), removed = false, imported = rs.getBoolean(4), name = rs.getBytes(5), byStaff = rs.getBoolean(6)) }, phone,
    ).firstOrNull { free(it.workerId) && if (it.recordId == null && !exact) agrees(it, name) else sameName(it, name) && fits(it, w, registration) }

    private fun sameName(k: Known, name: String) = columns.forRow("worker", k.workerId, k.workerId).dec("full_name_enc", k.name)?.let(TextNormalizer::nameForBlindIndex) == name

    private fun agrees(k: Known, name: String): Boolean {
        val theirs = columns.forRow("worker", k.workerId, k.workerId).dec("full_name_enc", k.name) ?: return false
        return MergeRows.samePerson(TextNormalizer.nameForBlindIndex(theirs), name)
    }

    /** Somebody who is hidden. Their mobile has left the lookups, so all of them are read once at the start; there are few. */
    private class Hidden(val name: String, val mobile: ByteArray?, val districts: Set<String>, val cards: Set<String>)
    private enum class Seen { SAME, SIMILAR, MOBILE, CARD, NAME }

    private fun hiddenPeople(): List<Hidden> = rls.run(RlsContext.system()) {
        val cards = HashMap<UUID, MutableSet<String>>()
        jdbc.query(
            "SELECT e.worker_id, e.registration_key FROM enrollment e JOIN worker w ON w.id = e.worker_id WHERE w.deleted_at IS NOT NULL AND e.registration_key IS NOT NULL",
            org.springframework.jdbc.core.RowCallbackHandler { rs -> cards.getOrPut(rs.getObject(1, UUID::class.java)) { HashSet() } += rs.getString(2) },
        )
        jdbc.query(
            """SELECT w.id, w.full_name_enc, w.phone_enc, w.present_district, g.district, r.id, r.registration_no_enc FROM worker w LEFT JOIN region g ON g.id = w.region_id
                 LEFT JOIN camp_record r ON r.worker_id = w.id WHERE w.deleted_at IS NOT NULL AND w.name_bidx IS NOT NULL""",
            { rs, _ ->
                val id = rs.getObject(1, UUID::class.java); val line = rs.getObject(6, UUID::class.java)
                try {
                    val rc = columns.forRow("worker", id, id)
                    val listed = line?.let { columns.forRow("camp_record", it, id).dec("registration_no_enc", rs.getBytes(7)) }?.let(Registration::signInKey)
                    listOf(Hidden(
                        rc.dec("full_name_enc", rs.getBytes(2))?.let(TextNormalizer::nameForBlindIndex).orEmpty(), blind.phone(rc.dec("phone_enc", rs.getBytes(3))),
                        listOfNotNull(rs.getString(4), rs.getString(5)).map { it.lowercase() }.toSet(), cards[id].orEmpty() + listOfNotNull(listed),
                    ))
                } catch (e: org.bocw.platform.crypto.CryptoException) {
                    log.info("hidden record cannot be read worker={} type={}", id, e.javaClass.simpleName)
                    emptyList()
                }
            },
        ).flatten()
    }

    /** What a line has in common with somebody who is hidden, the strongest first. */
    private fun seen(hidden: List<Hidden>, w: CampWorker, name: String, key: String?, mobile: ByteArray?): Seen? = hidden.mapNotNull { h ->
        val sameMobile = BlindIndex.equal(h.mobile, mobile); val sameCard = key != null && key in h.cards
        when {
            (sameMobile || sameCard) && h.name == name -> Seen.SAME
            (sameMobile || sameCard) && MergeRows.samePerson(h.name, name) -> Seen.SIMILAR
            sameMobile -> Seen.MOBILE
            sameCard -> Seen.CARD
            h.name == name && w.district.lowercase() in h.districts -> Seen.NAME
            else -> null
        }
    }.minOrNull()

    /** Is there a record that is not hidden or erased, and that this line names for sure? */
    private fun lives(keys: Keys, name: String, key: String?, registration: ByteArray?, mobile: ByteArray?): Boolean =
        keys.sure.any { k -> byKey(k).any { !it.removed } } ||
            (registration != null && find("r.registration_bidx = ?", registration).any { !it.removed && agrees(it, name) }) || (key != null && withNumber(key)?.let { agrees(it, name) } == true) ||
            onMobile(mobile).any { sameName(it, name) }

    private fun onMobile(mobile: ByteArray?): List<Known> = if (mobile == null) emptyList() else jdbc.query(
        "SELECT id, full_name_enc FROM worker WHERE phone_bidx = ? AND deleted_at IS NULL",
        { rs, _ -> Known(rs.getObject(1, UUID::class.java), null, null, removed = false, imported = false, name = rs.getBytes(2)) }, mobile,
    )

    /** Why the line of a hidden record is left out. Somebody in use on that mobile with nearly the same name may be the one it is about. */
    private fun hiddenOr(name: String, mobile: ByteArray?) = if (onMobile(mobile).any { agrees(it, name) }) "removed_but_similar_in_use" else "removed_earlier"

    private fun suppressed(mark: ByteArray) = jdbc.queryForObject("SELECT count(*) FROM camp_suppressed WHERE mark = ?", Int::class.java, mark)!! > 0

    /**
     * [sure]: the name with the mobile or the receipt. [camps]: the name with the village and a camp, which two people can have in common.
     * [telling]: those of the camps that say more than the name and the district, because the village is there, or the day and the site.
     */
    private class Keys(val sure: List<ByteArray>, val camps: List<ByteArray>, val telling: List<ByteArray>, val campsAreEnough: Boolean)

    private fun keysOf(w: CampWorker): Keys {
        val name = TextNormalizer.nameForBlindIndex(w.name)
        fun key(rest: String) = blind.hash("camp_person", "$name|$rest")
        val camps = w.camps.ifEmpty { listOf(null) }
        val marks = camps.map { c -> key("c|${w.district}|${w.village.orEmpty().lowercase()}|${c?.let { "${it.date}|${it.site.orEmpty().lowercase()}" }}") }
        return Keys(
            listOfNotNull(w.phone?.let { key("m|$it") }, w.receiptNo?.takeIf { it.length >= 5 }?.let { key("r|$it") }),
            marks, marks.filterIndexed { i, _ -> !w.village.isNullOrBlank() || camps[i]?.let { it.date != null && !it.site.isNullOrBlank() } == true },
            !w.village.isNullOrBlank() && camps.all { it != null && it.date != null && !it.site.isNullOrBlank() },
        )
    }

    private fun hex(all: List<ByteArray>) = all.joinToString(",") { b -> b.joinToString("") { "%02x".format(it) } }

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

    private companion object {
        const val CHUNK = 100
        const val HASHES = "ARRAY(SELECT decode(x, 'hex') FROM unnest(string_to_array(?, ',')) x)"
    }
}

/** More marks of somebody who was erased, made of lookups that are keyed hashes already: also for those who never were on the NGO's list. */
private object RemovedPerson {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun withMobile(blind: BlindIndex, name: ByteArray?, phone: ByteArray?) = if (name == null || phone == null) null else blind.hash("removed_person", hex(name) + "|m|" + hex(phone))
    fun mobile(blind: BlindIndex, phone: ByteArray?) = if (phone == null) null else blind.hash("removed_person", "m|" + hex(phone))
    fun inDistrict(blind: BlindIndex, name: ByteArray?, district: String?) = if (name == null || district.isNullOrBlank()) null else blind.hash("removed_person", hex(name) + "|d|" + district.trim().lowercase())
}

/** Erasure: the worker's key is destroyed already; what is left are the lookups, the camps, and the marks that stop the next import. */
@Component
class CampRecordErasure(private val jdbc: JdbcTemplate, private val columns: EncryptedColumns) : WorkerErasureHook {
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    /** Name and mobile are read once more, because the lookups of a hidden record are empty. A record whose keys are gone already has its marks from then. */
    override fun beforeErase(workerId: UUID) {
        val rc = columns.forRow("worker", workerId, workerId); val blind = columns.blind
        val camps = jdbc.queryForList("SELECT DISTINCT district FROM camp_visit WHERE worker_id = ? AND district IS NOT NULL", String::class.java, workerId)
        val marks = jdbc.query(
            "SELECT w.full_name_enc, w.phone_enc, w.present_district, g.district FROM worker w LEFT JOIN region g ON g.id = w.region_id WHERE w.id = ?",
            { rs, _ ->
                try {
                    val name = blind.name(rc.dec("full_name_enc", rs.getBytes(1))); val phone = blind.phone(rc.dec("phone_enc", rs.getBytes(2)))
                    val districts = listOf(rs.getString(3), rs.getString(4)) + camps
                    listOfNotNull(RemovedPerson.withMobile(blind, name, phone), RemovedPerson.mobile(blind, phone)) + districts.mapNotNull { RemovedPerson.inDistrict(blind, name, it) }
                } catch (e: org.bocw.platform.crypto.CryptoException) {
                    // anything else stops the deletion, which is tried again: without the marks they could come back
                    if (e !is org.bocw.platform.crypto.KeyDestroyedException && e !is org.bocw.platform.crypto.KeyNotFoundException) throw e
                    log.info("erased before, no new marks worker={} type={}", workerId, e.javaClass.simpleName)
                    emptyList()
                }
            }, workerId,
        ).flatten() + jdbc.queryForList("SELECT DISTINCT registration_key FROM enrollment WHERE worker_id = ? AND registration_key IS NOT NULL", String::class.java, workerId).map { WorkerRecordSignIn.registrationIndex(blind, it) }
        for (m in marks) jdbc.update("INSERT INTO camp_suppressed (mark) VALUES (?) ON CONFLICT DO NOTHING", m)
    }

    override fun eraseWorker(workerId: UUID): List<String> {
        jdbc.update(
            """INSERT INTO camp_suppressed (mark) SELECT m FROM camp_record r, LATERAL unnest(r.person_keys || r.person_key || r.registration_bidx) m
                WHERE r.worker_id = ? AND m IS NOT NULL ON CONFLICT DO NOTHING""", workerId,
        )
        jdbc.update(
            """UPDATE camp_record SET registration_no_enc = NULL, registration_bidx = NULL, receipt_no_enc = NULL, village_enc = NULL, person_key = NULL, person_keys = '{}', source_mark = '',
                      needs_check = '{}', deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), version = version + 1 WHERE worker_id = ?""",
            workerId,
        )
        jdbc.update("DELETE FROM camp_visit WHERE worker_id = ?", workerId)
        jdbc.update("DELETE FROM worker_signin_code WHERE worker_id = ?", workerId)
        return emptyList()
    }
}
