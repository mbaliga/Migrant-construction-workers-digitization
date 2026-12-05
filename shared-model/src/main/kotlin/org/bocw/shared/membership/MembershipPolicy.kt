package org.bocw.shared.membership

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.validation.ValidationIssue

data class MembershipSchedule(val enrolledOn: LocalDate, val validUntil: LocalDate, val renewalDueOn: LocalDate)

/** Form XXVII fees: registration 50 plus membership 12 (1 year) or 60 (5 years). */
object MembershipPolicy {
    const val REGISTRATION_FEE_INR = 50
    const val RENEWAL_NOTICE_DAYS = 30

    fun membershipFee(term: MembershipTerm): Int = term.membershipFeeInr

    fun totalFee(term: MembershipTerm): Int = REGISTRATION_FEE_INR + term.membershipFeeInr

    /** The term implied by a fee pair, or null for any other combination. */
    fun termForFees(registrationFee: Int?, membershipFee: Int?): MembershipTerm? =
        if (registrationFee != REGISTRATION_FEE_INR) null else MembershipTerm.entries.firstOrNull { it.membershipFeeInr == membershipFee }

    fun validateFees(term: MembershipTerm, registrationFee: Int?, membershipFee: Int?, field: String = "enrollment"): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        if (registrationFee != null && registrationFee != REGISTRATION_FEE_INR) {
            issues += ValidationIssue.error("$field.registration_fee_inr", "fees.registration", "Registration fee must be 50.")
        }
        if (membershipFee != null && membershipFee != term.membershipFeeInr) {
            issues += ValidationIssue.error("$field.membership_fee_inr", "fees.membership_mismatch", "Membership fee does not match the selected term (12 for 1 year, 60 for 5 years).")
        }
        return issues
    }

    /** enrolled_on plus 1 or 5 calendar years; 29 Feb rolls to 28 Feb in non-leap years. */
    fun validUntil(enrolledOn: LocalDate, term: MembershipTerm): LocalDate = enrolledOn.plusYears(term.years)

    fun renewalDueOn(validUntil: LocalDate): LocalDate = validUntil.minusDays(RENEWAL_NOTICE_DAYS)

    fun schedule(enrolledOn: LocalDate, term: MembershipTerm): MembershipSchedule {
        val until = validUntil(enrolledOn, term)
        return MembershipSchedule(enrolledOn, until, renewalDueOn(until))
    }
}
