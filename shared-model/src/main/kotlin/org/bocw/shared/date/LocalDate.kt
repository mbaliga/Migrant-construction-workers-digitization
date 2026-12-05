package org.bocw.shared.date

/**
 * Minimal calendar date (proleptic Gregorian) so shared-model needs neither java.time nor kotlinx-datetime.
 * Month arithmetic follows java.time: `plusYears` clamps Feb 29 to Feb 28 in non-leap years.
 */
data class LocalDate(val year: Int, val month: Int, val day: Int) : Comparable<LocalDate> {
    init {
        require(year in 1..9999) { "year out of range" }
        require(month in 1..12) { "month out of range" }
        require(day in 1..lengthOfMonth(year, month)) { "day out of range" }
    }

    val isLeapYear: Boolean get() = isLeap(year)

    /** Days since 1970-01-01 (negative before). */
    fun toEpochDay(): Int {
        val y = if (month <= 2) year - 1 else year
        val era = y.floorDiv(400)
        val yoe = y - era * 400
        val mp = if (month > 2) month - 3 else month + 9
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    fun plusDays(days: Int): LocalDate = ofEpochDay(toEpochDay() + days)
    fun minusDays(days: Int): LocalDate = plusDays(-days)

    fun plusYears(years: Int): LocalDate {
        val y = year + years
        return LocalDate(y, month, minOf(day, lengthOfMonth(y, month)))
    }

    fun plusMonths(months: Int): LocalDate {
        val total = year * 12 + (month - 1) + months
        val y = total.floorDiv(12)
        val m = total - y * 12 + 1
        return LocalDate(y, m, minOf(day, lengthOfMonth(y, m)))
    }

    fun daysUntil(other: LocalDate): Int = other.toEpochDay() - toEpochDay()

    /**
     * Completed years on [reference] (age if this is a birth date). A 29 Feb birthday is reached on 1 Mar in
     * non-leap years. Negative result means [reference] is before this date.
     */
    fun yearsUntil(reference: LocalDate): Int {
        var years = reference.year - year
        if (reference.month < month || (reference.month == month && reference.day < day)) years--
        return years
    }

    override fun compareTo(other: LocalDate): Int =
        compareValuesBy(this, other, { it.year }, { it.month }, { it.day })

    /** ISO-8601 `yyyy-MM-dd`. */
    override fun toString(): String =
        "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    companion object {
        fun isLeap(year: Int): Boolean = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

        fun lengthOfMonth(year: Int, month: Int): Int = when (month) {
            2 -> if (isLeap(year)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        fun ofEpochDay(epochDay: Int): LocalDate {
            val z = epochDay + 719468
            val era = z.floorDiv(146097)
            val doe = z - era * 146097
            val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = doy - (153 * mp + 2) / 5 + 1
            val m = if (mp < 10) mp + 3 else mp - 9
            val y = yoe + era * 400 + if (m <= 2) 1 else 0
            return LocalDate(y, m, d)
        }

        fun ofOrNull(year: Int, month: Int, day: Int): LocalDate? =
            if (year in 1..9999 && month in 1..12 && day in 1..lengthOfMonth(year, month)) LocalDate(year, month, day) else null

        /** Strict ISO `yyyy-MM-dd`; null when malformed or not a real date. */
        fun parseIsoOrNull(text: String): LocalDate? {
            val m = ISO.matchEntire(text.trim()) ?: return null
            return ofOrNull(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        }

        /**
         * ISO or the day-first forms written on Indian forms (`dd/MM/yyyy`, `dd-MM-yyyy`, `dd.MM.yyyy`).
         * Two-digit years are rejected as ambiguous.
         */
        fun parseFlexibleOrNull(text: String): LocalDate? {
            parseIsoOrNull(text)?.let { return it }
            val m = DAY_FIRST.matchEntire(text.trim()) ?: return null
            return ofOrNull(m.groupValues[3].toInt(), m.groupValues[2].toInt(), m.groupValues[1].toInt())
        }

        private val ISO = Regex("""(\d{4})-(\d{2})-(\d{2})""")
        private val DAY_FIRST = Regex("""(\d{1,2})[/\-.](\d{1,2})[/\-.](\d{4})""")
    }
}
