package org.bocw.shared

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.membership.MembershipPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MembershipPolicyTest {
    private fun d(y: Int, m: Int, day: Int) = LocalDate(y, m, day)

    @Test
    fun feesTable() {
        assertEquals(MembershipTerm.ONE_YEAR, MembershipPolicy.termForFees(50, 12))
        assertEquals(MembershipTerm.FIVE_YEARS, MembershipPolicy.termForFees(50, 60))
        for ((r, m) in listOf(50 to 11, 50 to 13, 50 to 0, 49 to 12, 60 to 12, 12 to 50, 50 to 72, 62 to 0)) {
            assertNull(MembershipPolicy.termForFees(r, m), "$r+$m")
        }
        assertNull(MembershipPolicy.termForFees(null, 12)); assertNull(MembershipPolicy.termForFees(50, null))
        assertEquals(62, MembershipPolicy.totalFee(MembershipTerm.ONE_YEAR)); assertEquals(110, MembershipPolicy.totalFee(MembershipTerm.FIVE_YEARS))
    }

    @Test
    fun validateFeesAgainstTerm() {
        assertTrue(MembershipPolicy.validateFees(MembershipTerm.ONE_YEAR, 50, 12).isEmpty())
        assertTrue(MembershipPolicy.validateFees(MembershipTerm.FIVE_YEARS, null, null).isEmpty())
        assertEquals("fees.membership_mismatch", MembershipPolicy.validateFees(MembershipTerm.ONE_YEAR, 50, 60).single().code)
        assertEquals("fees.registration", MembershipPolicy.validateFees(MembershipTerm.FIVE_YEARS, 40, 60).single().code)
    }

    @Test
    fun validUntilAndRenewalDates() {
        val s1 = MembershipPolicy.schedule(d(2026, 3, 10), MembershipTerm.ONE_YEAR)
        assertEquals(d(2027, 3, 10), s1.validUntil); assertEquals(d(2027, 2, 8), s1.renewalDueOn)
        val s5 = MembershipPolicy.schedule(d(2026, 3, 10), MembershipTerm.FIVE_YEARS)
        assertEquals(d(2031, 3, 10), s5.validUntil); assertEquals(d(2031, 2, 8), s5.renewalDueOn)
        assertEquals(d(2026, 12, 25), MembershipPolicy.renewalDueOn(d(2027, 1, 24)))
    }

    @Test
    fun feb29TermMath() {
        // leap-day enrolment: 1y -> 28 Feb next year; 5y from 2024 lands on a non-leap year too
        assertEquals(d(2025, 2, 28), MembershipPolicy.validUntil(d(2024, 2, 29), MembershipTerm.ONE_YEAR))
        assertEquals(d(2029, 2, 28), MembershipPolicy.validUntil(d(2024, 2, 29), MembershipTerm.FIVE_YEARS))
        assertEquals(d(2025, 1, 29), MembershipPolicy.renewalDueOn(d(2025, 2, 28)))
        // leap-year landing: from 2023-02-28 + 1y = 2024-02-28 (not the 29th)
        assertEquals(d(2024, 2, 28), MembershipPolicy.validUntil(d(2023, 2, 28), MembershipTerm.ONE_YEAR))
        // 2020-02-29 + 5y = 2025-02-28; renewal 30 days earlier
        val s = MembershipPolicy.schedule(d(2020, 2, 29), MembershipTerm.FIVE_YEARS)
        assertEquals(d(2025, 2, 28), s.validUntil); assertEquals(d(2025, 1, 29), s.renewalDueOn)
        // renewal date crossing a leap day
        assertEquals(d(2024, 2, 1), MembershipPolicy.renewalDueOn(d(2024, 3, 2)))
    }
}
