package org.bocw.shared.validation

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.Relation
import org.bocw.shared.text.TextNormalizer

object Ifsc {
    private val PATTERN = Regex("^[A-Z]{4}0[A-Z0-9]{6}$")

    /** Upper-cased, trimmed, inner spaces removed. */
    fun normalise(raw: String): String = TextNormalizer.alnumUpper(raw)

    fun isValid(ifsc: String): Boolean = PATTERN.matches(ifsc)

    fun validate(raw: String?, field: String = "ifsc"): ValidationResult<String> {
        val n = raw?.let(::normalise).orEmpty()
        return if (isValid(n)) ValidationResult.ok(n)
        else ValidationResult.failure(ValidationIssue.error(field, "ifsc.format", "IFSC must be 4 letters, a zero, then 6 letters or digits."))
    }
}

/** Worker eligibility age band on the reference date: 18 completed and 60 not completed (BOCW Act 1996, section 12), so 18 to 59. */
object AgeRules {
    const val MIN_WORKER_AGE = 18
    const val MAX_WORKER_AGE = 59
    const val MAX_PLAUSIBLE_AGE = 120

    /**
     * Exactly one of [dob] / [declaredAge] is enough; neither is an ERROR. The age on [reference] must be within
     * 18..59: a person is 18 on their 18th birthday and still 59 until the day before the 60th. When both are given and
     * disagree by more than one year, a WARNING is added. Returns the resolved age.
     */
    fun validateWorker(
        dob: LocalDate?,
        declaredAge: Int?,
        reference: LocalDate,
        dobField: String = "worker.dob",
        ageField: String = "worker.age_declared",
    ): ValidationResult<Int> {
        if (dob == null && declaredAge == null) {
            return ValidationResult.failure(ValidationIssue.error(dobField, "age.required", "Either date of birth or age is required."))
        }
        val issues = mutableListOf<ValidationIssue>()
        var dobAge: Int? = null
        if (dob != null) {
            if (dob > reference) {
                issues += ValidationIssue.error(dobField, "dob.future", "Date of birth is in the future.")
            } else {
                dobAge = dob.yearsUntil(reference)
            }
        }
        if (declaredAge != null && declaredAge !in 0..MAX_PLAUSIBLE_AGE) {
            issues += ValidationIssue.error(ageField, "age.implausible", "Age is not plausible.")
        }
        val declaredOk = declaredAge?.takeIf { it in 0..MAX_PLAUSIBLE_AGE }
        if (dobAge != null && declaredOk != null && kotlin.math.abs(dobAge - declaredOk) > 1) {
            issues += ValidationIssue.warning(ageField, "age.dob_mismatch", "Declared age differs from the date of birth.")
        }
        val age = dobAge ?: declaredOk
        if (age == null) return ValidationResult.failure(issues)
        if (age < MIN_WORKER_AGE) issues += ValidationIssue.error(if (dobAge != null) dobField else ageField, "age.too_young", "Worker must be at least 18 years old.")
        else if (age > MAX_WORKER_AGE) issues += ValidationIssue.error(if (dobAge != null) dobField else ageField, "age.too_old", "Worker must be under 60 years old.")
        return if (issues.hasErrors()) ValidationResult.failure(issues) else ValidationResult.ok(age, issues)
    }
}

/** Share percentage held in hundredths (33.33 -> 3333) so sums are exact. */
@JvmInline
value class Percent2(val hundredths: Int) {
    override fun toString(): String = "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"

    companion object {
        val FULL = Percent2(10000)

        /** `33.33`, `50`, `12.5%` -> value; more than 2 decimals, negatives or garbage -> null. */
        fun parse(text: String): Percent2? {
            val m = Regex("""(\d{1,3})(?:\.(\d{1,2}))?""").matchEntire(text.trim().removeSuffix("%").trim()) ?: return null
            val frac = (m.groupValues[2] + "00").take(2).toInt()
            return Percent2(m.groupValues[1].toInt() * 100 + frac)
        }
    }
}

object NomineeRules {
    const val MINOR_AGE_LIMIT = 18

    /** Every share > 0 and <= 100, and all shares sum to exactly 100.00. Empty list is an error. */
    fun validateShares(shares: List<Percent2>, field: String = "nominees"): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        if (shares.isEmpty()) {
            issues += ValidationIssue.error(field, "nominee.shares_missing", "At least one nominee share is required.")
            return issues
        }
        shares.forEachIndexed { i, s ->
            if (s.hundredths <= 0 || s.hundredths > Percent2.FULL.hundredths) {
                issues += ValidationIssue.error("$field[$i].share_percent", "nominee.share_range", "Share must be above 0 and at most 100.")
            }
        }
        if (shares.sumOf { it.hundredths.toLong() } != Percent2.FULL.hundredths.toLong()) {
            issues += ValidationIssue.error(field, "nominee.shares_sum", "Nominee shares must add up to exactly 100.")
        }
        return issues
    }

    fun isMinor(age: Int?): Boolean = age != null && age < MINOR_AGE_LIMIT

    /** A minor nominee needs a named guardian. */
    fun validateGuardian(age: Int?, isMinor: Boolean, guardianName: String?, field: String = "nominee"): List<ValidationIssue> =
        if ((isMinor || isMinor(age)) && guardianName.isNullOrBlank()) {
            listOf(ValidationIssue.error("$field.guardian_name", "nominee.guardian_required", "A guardian is required for a minor nominee."))
        } else emptyList()

    /**
     * Form rule: when a spouse is listed as a dependant, the nominee should be the spouse. WARNING only (the
     * board decides), never an error.
     */
    fun spouseRule(dependantRelations: List<Relation?>, nomineeRelation: Relation?, field: String = "nominee.relation"): List<ValidationIssue> =
        if (Relation.SPOUSE in dependantRelations && nomineeRelation != Relation.SPOUSE) {
            listOf(ValidationIssue.warning(field, "nominee.not_spouse", "A spouse is listed as a dependant; the form expects the spouse to be the nominee."))
        } else emptyList()
}

object RationCard {
    /** Lenient: 6-20 letters/digits after stripping separators. Formats differ by state and era. */
    fun validate(raw: String?, field: String = "worker.ration_card_no"): ValidationResult<String> {
        val n = raw?.let(TextNormalizer::rationCardForBlindIndex).orEmpty()
        return if (n.length in 6..20) ValidationResult.ok(n)
        else ValidationResult.failure(ValidationIssue.warning(field, "ration_card.format", "Ration card number looks unusual; please check."))
    }
}
