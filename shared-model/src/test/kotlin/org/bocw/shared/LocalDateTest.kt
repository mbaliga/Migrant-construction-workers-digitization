package org.bocw.shared

import org.bocw.shared.date.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalDateTest {
    private fun d(y: Int, m: Int, day: Int) = LocalDate(y, m, day)

    @Test
    fun epochDayKnownValues() {
        assertEquals(0, d(1970, 1, 1).toEpochDay())
        assertEquals(19_723, d(2024, 1, 1).toEpochDay())
        assertEquals(-1, d(1969, 12, 31).toEpochDay())
        assertEquals(d(2000, 2, 29), LocalDate.ofEpochDay(d(2000, 2, 29).toEpochDay()))
    }

    @Test
    fun epochRoundTripOverAWideRange() {
        var day = d(1899, 12, 25)
        repeat(60_000) {
            assertEquals(day, LocalDate.ofEpochDay(day.toEpochDay()))
            day = day.plusDays(1)
        }
    }

    @Test
    fun leapYearsAndLengths() {
        assertTrue(LocalDate.isLeap(2000)); assertTrue(LocalDate.isLeap(2024))
        assertEquals(false, LocalDate.isLeap(1900)); assertEquals(false, LocalDate.isLeap(2023))
        assertEquals(29, LocalDate.lengthOfMonth(2024, 2)); assertEquals(28, LocalDate.lengthOfMonth(2025, 2))
    }

    @Test
    fun plusYearsClampsFeb29() {
        assertEquals(d(2025, 2, 28), d(2024, 2, 29).plusYears(1))
        assertEquals(d(2028, 2, 29), d(2024, 2, 29).plusYears(4))
        assertEquals(d(2029, 2, 28), d(2024, 2, 29).plusYears(5))
    }

    @Test
    fun plusMonthsAndDays() {
        assertEquals(d(2025, 2, 28), d(2024, 12, 31).plusMonths(2))
        assertEquals(d(2023, 11, 30), d(2024, 1, 30).plusMonths(-2))
        assertEquals(d(2024, 3, 1), d(2024, 2, 29).plusDays(1))
        assertEquals(d(2023, 12, 31), d(2024, 1, 1).minusDays(1))
        assertEquals(366, d(2024, 1, 1).daysUntil(d(2025, 1, 1)))
    }

    @Test
    fun yearsUntilCountsCompletedYears() {
        val dob = d(2000, 6, 15)
        assertEquals(23, dob.yearsUntil(d(2024, 6, 14)))
        assertEquals(24, dob.yearsUntil(d(2024, 6, 15)))
        assertTrue(d(2024, 6, 15).yearsUntil(d(2023, 1, 1)) < 0)
        // 29 Feb birthdays are reached on 1 Mar in non-leap years
        assertEquals(1, d(2020, 2, 29).yearsUntil(d(2021, 3, 1)))
    }

    @Test
    fun parsingAndFormatting() {
        assertEquals("0999-01-05", d(999, 1, 5).toString())
        assertEquals(d(2024, 2, 29), LocalDate.parseIsoOrNull("2024-02-29"))
        assertNull(LocalDate.parseIsoOrNull("2023-02-29"))
        assertNull(LocalDate.parseIsoOrNull("2023-13-01"))
        assertEquals(d(1990, 4, 7), LocalDate.parseFlexibleOrNull("07/04/1990"))
        assertEquals(d(1990, 4, 7), LocalDate.parseFlexibleOrNull("7-4-1990"))
        assertNull(LocalDate.parseFlexibleOrNull("07/04/90"))
        assertNull(LocalDate.parseFlexibleOrNull("garbage"))
    }

    @Test
    fun invalidDatesRejected() {
        assertFailsWith<IllegalArgumentException> { LocalDate(2023, 2, 29) }
        assertFailsWith<IllegalArgumentException> { LocalDate(2023, 0, 1) }
        assertTrue(d(2024, 1, 1) < d(2024, 1, 2))
        assertTrue(d(2023, 12, 31) < d(2024, 1, 1))
    }
}
