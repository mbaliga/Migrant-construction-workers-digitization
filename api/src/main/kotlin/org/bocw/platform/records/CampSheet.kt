package org.bocw.platform.records

import java.time.LocalDate
import java.time.YearMonth
import org.bocw.shared.text.TextNormalizer
import org.bocw.shared.validation.Phone

/** What the board has said about the worker's card, as far as the NGO's sheet knows. */
enum class CardStatus(val wire: String) {
    APPROVED("approved"), RENEWAL("renewal"), WAITING("waiting"), NOT_APPROVED("not_approved"), REJECTED("rejected");

    companion object { fun fromWire(v: String) = entries.first { it.wire == v } }
}

/** Blank in the sheet is [UNKNOWN], never "no": some districts did not fill the column in. */
enum class CardReceived(val wire: String) { YES("yes"), NO("no"), UNKNOWN("unknown") }

data class Camp(val date: LocalDate?, val district: String, val mandal: String?, val site: String?, val fieldWorker: String?)

/** One usable line of the workbook after cleaning. [ref] ("RR!120") is how a report points at it without naming anybody. */
data class CampRow(
    val ref: String, val district: String, val name: String, val phone: String?, val village: String?, val camp: Camp,
    val receiptNo: String?, val registrationNo: String?, val status: CardStatus, val received: CardReceived, val renewal: Boolean,
    val eshram: Boolean?, val pmsby: Boolean?, val healthScreening: Boolean?,
)

/** Something the importer could not read. Never holds the value, only where it is and what is wrong. */
data class Finding(val ref: String, val code: String)

class CleanSheet(val rows: List<CampRow>, val findings: List<Finding>, val tabs: Map<String, Int>)

/**
 * The NGO's camp workbook: one tab for each district, one line for each worker at a camp. Columns are found by their headings (which carry
 * typing errors), so a moved column does not shift data into the wrong field.
 */
class CampSheet(private val today: LocalDate) {
    private enum class Col { DATE, MONTH, SITE, MANDAL, FIELD_WORKER, NAME, MOBILE, VILLAGE, RECEIPT, APPROVED, REGISTRATION, RECEIVED, ESHRAM, PMSBY, HEALTH }

    fun clean(tabs: List<SheetTab>): CleanSheet {
        val findings = ArrayList<Finding>()
        val rows = ArrayList<CampRow>()
        val counts = LinkedHashMap<String, Int>()
        for (tab in tabs) {
            val district = DISTRICT_OF_TAB[tab.name.uppercase()]
            val header = tab.rows.take(5).firstOrNull { r -> columns(r).let { Col.NAME in it && Col.MOBILE in it } }
            if (header == null) continue                                  // the index tab, notes
            if (district == null) { findings += Finding(tab.name, "tab.unknown_district"); continue }
            val at = columns(header)
            val before = rows.size
            for (r in tab.rows) if (r.number > header.number) row(tab.name, district, r, at, findings)?.let { rows += it }
            counts[tab.name] = rows.size - before
        }
        return CleanSheet(oneSpelling(rows), findings, counts)
    }

    private fun columns(r: SheetRow): Map<Col, Int> {
        val out = HashMap<Col, Int>()
        for ((c, text) in r.cells.toSortedMap()) {
            val h = text.lowercase().filter { it in 'a'..'z' }
            val col = when {
                h.startsWith("dateofthecamp") -> Col.DATE
                h == "month" -> Col.MONTH
                "communitysite" in h -> Col.SITE
                h.startsWith("mandal") -> Col.MANDAL
                "filedworker" in h || "fieldworker" in h -> Col.FIELD_WORKER
                h == "nameoftheworker" || h == "workername" -> Col.NAME
                h.startsWith("mobile") -> Col.MOBILE
                "village" in h -> Col.VILLAGE
                h.startsWith("receipt") -> Col.RECEIPT
                "cardapproved" in h -> Col.APPROVED
                h == "registrationno" || h == "registrationnumber" -> Col.REGISTRATION
                "carddelivered" in h -> Col.RECEIVED
                h.startsWith("eshram") -> Col.ESHRAM
                h.startsWith("pmsby") -> Col.PMSBY
                "healthscreening" in h -> Col.HEALTH
                else -> null
            }
            if (col != null) out.putIfAbsent(col, c)
        }
        return out
    }

    private fun row(tab: String, district: String, r: SheetRow, at: Map<Col, Int>, findings: MutableList<Finding>): CampRow? {
        fun cell(c: Col): String? = at[c]?.let { r.cells[it] }?.replace(SPACES, " ")?.trim()?.takeIf { it.isNotEmpty() }
        val ref = "$tab!${r.number}"
        val note = { code: String -> findings += Finding(ref, code) }
        val name = cell(Col.NAME)?.trim('.', ',', '-', ' ')?.takeIf { n -> n.count { it.isLetter() } >= 2 }
        if (name == null) {
            if (cell(Col.MOBILE) != null || cell(Col.REGISTRATION) != null) note("name.missing")
            return null
        }
        val phone = cell(Col.MOBILE)?.let { raw ->
            Phone.normaliseE164(raw.trim('`', '\''))?.takeUnless { e -> e.takeLast(9).toSet().size == 1 } ?: null.also { note("mobile.unusable") }
        }
        val date = campDate(cell(Col.DATE), cell(Col.MONTH))
        if (date == null) note(if (cell(Col.DATE) == null) "date.missing" else "date.unreadable")

        var receipt = cell(Col.RECEIPT)
        var registration = cell(Col.REGISTRATION)
        var renewal = false
        if (receipt != null && receipt.none { it.isDigit() }) { renewal = receipt.looksLike("renewal"); receipt = null }
        if (receipt != null && Registration.isOne(receipt)) {             // typed one column too early
            if (registration == null) { registration = receipt; note("registration.in_receipt_column") }
            receipt = null
        }
        if (registration != null && registration.none { it.isDigit() }) { renewal = renewal || registration.looksLike("renewal"); registration = null }
        registration = registration?.let { raw -> Registration.clean(raw).also { if (!Registration.isOne(it)) note("registration.odd") } }

        val approved = cell(Col.APPROVED)
        val status = status(approved) ?: CardStatus.WAITING.also { if (approved != null) note("approved.unreadable") }
        val delivered = cell(Col.RECEIVED)
        val received = received(delivered) ?: CardReceived.UNKNOWN.also { if (delivered != null) note("received.unreadable") }
        return CampRow(
            ref, district, name, phone, cell(Col.VILLAGE), Camp(date, district, cell(Col.MANDAL), cell(Col.SITE), cell(Col.FIELD_WORKER)),
            receipt, registration, status, received, renewal || status == CardStatus.RENEWAL,
            yesNo(cell(Col.ESHRAM)), yesNo(cell(Col.PMSBY)), yesNo(cell(Col.HEALTH)),
        )
    }

    /** The same place or person written with other capitals, spaces or dots becomes the spelling used most. Different letters stay different. */
    private fun oneSpelling(rows: List<CampRow>): List<CampRow> {
        fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        fun table(pick: (CampRow) -> String?): (CampRow) -> String? {
            val used = HashMap<Pair<String, String>, HashMap<String, Int>>()
            for (r in rows) pick(r)?.let { used.getOrPut(r.district to key(it)) { HashMap() }.merge(it, 1, Int::plus) }
            val best = used.mapValues { (_, v) -> v.entries.sortedWith(compareBy({ -it.value }, { it.key == it.key.uppercase() }, { it.key })).first().key }
            return { r -> pick(r)?.let { best[r.district to key(it)] } }
        }
        val site = table { it.camp.site }
        val mandal = table { it.camp.mandal }
        val worker = table { it.camp.fieldWorker }
        val village = table { it.village }
        return rows.map { r -> r.copy(village = village(r), camp = r.camp.copy(site = site(r), mandal = mandal(r), fieldWorker = worker(r))) }
    }

    /**
     * An Excel date, 21/07/2025, 21-7-25, "21st July 2025", "25th & 26th July -2025" (the first day counts). When the month column names the
     * month and only the swapped reading fits it, day and month were typed the other way round. A date before the project or in the future is
     * a typing error: no date is better than a wrong one.
     */
    fun campDate(raw: String?, monthCell: String?): LocalDate? {
        if (raw == null) return null
        val said = monthOf(monthCell)
        val found: LocalDate? = SERIAL.matchEntire(raw)?.let { LocalDate.of(1899, 12, 30).plusDays(raw.substringBefore('.').toLong()) }
            ?: NUMERIC.matchEntire(raw)?.let { m ->
                val (a, b, y) = m.destructured
                val year = if (y.length == 2) 2000 + y.toInt() else y.toInt()
                date(year, b.toInt(), a.toInt()) ?: date(year, a.toInt(), b.toInt())
            }
            ?: WORDS.find(raw)?.let { m ->
                val year = YEAR.find(raw)?.value?.toInt() ?: return@let null
                val month = MONTHS.indexOfFirst { p -> LETTERS.findAll(raw.lowercase()).any { it.value.length >= 3 && it.value.startsWith(p) } } + 1
                if (month == 0) null else date(year, month, m.groupValues[1].toInt())
            }
        val swapped = found?.takeIf { it.dayOfMonth <= 12 }?.let { date(it.year, it.dayOfMonth, it.monthValue) }
        val settled = if (said != null && found != null && found.monthValue != said && swapped?.monthValue == said) swapped else found
        return settled?.takeIf { it >= FIRST_CAMP && it <= today }
    }

    private fun monthOf(cell: String?): Int? {
        if (cell == null) return null
        SERIAL.matchEntire(cell)?.let { return LocalDate.of(1899, 12, 30).plusDays(cell.substringBefore('.').toLong()).monthValue }
        return LETTERS.find(cell.lowercase())?.value?.let { w -> MONTHS.indexOfFirst { w.startsWith(it) } + 1 }?.takeIf { it > 0 }
    }

    private fun date(y: Int, m: Int, d: Int): LocalDate? = if (m in 1..12 && d in 1..YearMonth.of(y, m).lengthOfMonth()) LocalDate.of(y, m, d) else null

    companion object {
        /** Neuland and APF are camps at two employers in Medchal, kept on tabs of their own. */
        val DISTRICT_OF_TAB = mapOf(
            "VKB" to "Vikarabad", "MBNR" to "Mahabubnagar", "HYD" to "Hyderabad", "RR" to "Rangareddy",
            "MDCL" to "Medchal-Malkajgiri", "NEULAND" to "Medchal-Malkajgiri", "APF" to "Medchal-Malkajgiri",
        )

        /** Columns whose merged blocks mean "the same for all these lines": date, month, site, mandal, field worker. */
        val SHARED_COLUMNS = setOf(1, 2, 5, 6, 7)

        private val FIRST_CAMP = LocalDate.of(2023, 1, 1)
        private val SPACES = Regex("\\s+")
        private val SERIAL = Regex("[34]\\d{4}(\\.\\d+)?|5[0-4]\\d{3}(\\.\\d+)?")
        private val NUMERIC = Regex("\\s*(\\d{1,2})\\s*[/.\\-]+\\s*(\\d{1,2})\\s*[/.\\-]+\\s*(\\d{4}|\\d{2})\\s*[/.\\-]*\\s*")
        private val WORDS = Regex("(?<!\\d)(\\d{1,2})\\s*(?:st|nd|rd|th)?(?!\\d)", RegexOption.IGNORE_CASE)
        private val YEAR = Regex("20\\d{2}")
        private val LETTERS = Regex("[a-z]+")
        private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

        fun status(raw: String?): CardStatus? {
            val w = raw?.lowercase()?.filter { it in 'a'..'z' || it == ' ' }?.trim() ?: return null
            return when {
                w == "yes" || w.looksLike("approved") -> CardStatus.APPROVED
                w == "no" || (w.startsWith("not") && w.substringAfter("not").trim().looksLike("approved")) -> CardStatus.NOT_APPROVED
                w.looksLike("renewal") -> CardStatus.RENEWAL
                w.looksLike("rejected") -> CardStatus.REJECTED
                "pending" in w -> CardStatus.WAITING
                else -> null
            }
        }

        /** "Yes", "No", or a note such as "Received by a relative". Anything else says nothing certain. */
        fun received(raw: String?): CardReceived? {
            val words = raw?.lowercase()?.let { LETTERS.findAll(it).map { m -> m.value }.toList() } ?: return null
            val got = words.indexOfFirst { it.looksLike("received") }
            return when {
                words.firstOrNull() == "yes" -> CardReceived.YES
                got >= 0 -> if (words.take(got).any { it == "not" || it == "no" }) CardReceived.NO else CardReceived.YES
                words.firstOrNull() in setOf("no", "not") -> CardReceived.NO
                words == listOf("have", "card") -> CardReceived.YES
                else -> null
            }
        }

        private fun yesNo(raw: String?): Boolean? = when (raw?.lowercase()) { "yes", "y" -> true; "no", "n" -> false; else -> null }

        /** Same word with at most two letters missing, extra or different (long words only): "Aproved", "Recived", "Renwal". */
        internal fun String.looksLike(word: String): Boolean = lowercase().let { it == word || (word.length >= 7 && distance(it, word) <= if (word.length >= 8) 2 else 1) }

        fun distance(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1).also { it[0] = i }
                for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = cur
            }
            return prev[b.length]
        }
    }
}

/** The board's registration number: the labour office's code, a year and a running number, "ALOABC/2025/01234". */
object Registration {
    private val SHAPE = Regex("(ALO[A-Z]{2,12}\\d{0,2})/(20\\d{2})/0*(\\d{1,6})")
    private val LOST_SLASH = Regex("(ALO[A-Z]{2,12}\\d{0,2}?)/?(20\\d{2})/?(\\d{4,6})")

    /** Upper case, no spaces, one slash between the parts. A number that still does not fit the pattern is kept as it was written. */
    fun clean(raw: String): String {
        val s = TextNormalizer.compat(raw).uppercase().replace(Regex("[^A-Z0-9/]"), "").replace(Regex("/+"), "/").trim('/')
        if (SHAPE.matches(s)) return s
        return LOST_SLASH.matchEntire(s)?.groupValues?.let { g -> "${g[1]}/${g[2]}/${g[3]}" } ?: s
    }

    fun isOne(raw: String): Boolean = SHAPE.matches(clean(raw))

    /** What makes two numbers the same: leading zeros do not count. Null for a number that does not fit the pattern. */
    fun key(raw: String): String? = SHAPE.matchEntire(clean(raw))?.let { "${it.groupValues[1]}/${it.groupValues[2]}/${it.groupValues[3]}" }

    /** What sign-in compares for a number typed in the office: [key], or the cleaned number itself where it does not fit the pattern. Null for less than four digits. */
    fun signInKey(raw: String): String? = clean(raw).takeIf { c -> c.count { it in '0'..'9' } >= 4 }?.let { key(raw) ?: it }?.take(80)

    /** The last four digits as printed on the card; what a worker types when several people share a mobile. */
    fun lastDigits(raw: String): String? = raw.filter { it in '0'..'9' }.takeIf { it.length >= 4 }?.takeLast(4)
}
