package org.bocw.shared.form

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.validation.Severity
import org.bocw.shared.validation.ValidationIssue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FormXXVIIValidatorTest {
    private val today = Fixtures.TODAY
    private fun validate(f: FormXXVII) = FormXXVIIValidator.validate(f, today)
    private fun List<ValidationIssue>.codes(sev: Severity? = null) = filter { sev == null || it.severity == sev }.map { it.code }
    private fun List<ValidationIssue>.has(code: String, sev: Severity) = any { it.code == code && it.severity == sev }

    @Test
    fun fullFormHasNoErrorsAndNoWarnings() {
        val issues = validate(Fixtures.fullForm())
        assertEquals(emptyList(), issues, issues.toString())
    }

    @Test
    fun emptyFormReportsTheRequiredItems() {
        val issues = validate(FormXXVII())
        val errors = issues.codes(Severity.ERROR)
        assertTrue("name.required" in errors); assertTrue("age.required" in errors); assertTrue("term.required" in errors)
        assertTrue(issues.has("phone.missing", Severity.WARNING))
        assertTrue(issues.has("nominee.missing", Severity.WARNING))
    }

    @Test
    fun eitherDobOrAgeSuffices() {
        val base = Fixtures.fullForm()
        assertTrue(validate(base.copy(item3 = FormItem3Age(dob = LocalDate(1990, 1, 1)))).none { it.code == "age.required" })
        assertTrue(validate(base.copy(item3 = FormItem3Age(age = 30))).none { it.severity == Severity.ERROR })
        assertTrue(validate(base.copy(item3 = FormItem3Age())).has("age.required", Severity.ERROR))
    }

    @Test
    fun ageBandUsesDeclarationDateAsReference() {
        val base = Fixtures.fullForm()
        // turns 18 on the declaration date (2026-06-10)
        assertTrue(validate(base.copy(item3 = FormItem3Age(LocalDate(2008, 6, 10)))).none { it.severity == Severity.ERROR })
        assertTrue(validate(base.copy(item3 = FormItem3Age(LocalDate(2008, 6, 11)))).has("age.too_young", Severity.ERROR))
        assertTrue(validate(base.copy(item3 = FormItem3Age(LocalDate(1965, 6, 10)))).has("age.too_old", Severity.ERROR))
        assertTrue(validate(base.copy(item3 = FormItem3Age(LocalDate(1965, 6, 11)))).none { it.severity == Severity.ERROR })
    }

    @Test
    fun spouseNomineeRuleIsWarningNotError() {
        val base = Fixtures.fullForm()
        val notSpouse = base.copy(item6Nominee = base.item6Nominee.copy(fullName = "Test Child One", relationship = "son", age = 20))
        val issues = validate(notSpouse)
        assertTrue(issues.has("nominee.not_spouse", Severity.WARNING))
        assertFalse(issues.any { it.code == "nominee.not_spouse" && it.severity == Severity.ERROR })
        assertTrue(issues.none { it.severity == Severity.ERROR })
        // no spouse among the dependants: any nominee is fine
        val noSpouse = notSpouse.copy(item5Dependants = base.item5Dependants.drop(1))
        assertTrue(validate(noSpouse).none { it.code == "nominee.not_spouse" })
    }

    @Test
    fun minorNomineeNeedsGuardian() {
        val base = Fixtures.fullForm()
        val minor = base.copy(item6Nominee = base.item6Nominee.copy(fullName = "Test Child One", relationship = "son", age = 8))
        assertTrue(validate(minor).has("nominee.guardian_required", Severity.ERROR))
        val withGuardian = minor.copy(item6Nominee = minor.item6Nominee.copy(guardianName = "Test Guardian"))
        assertTrue(validate(withGuardian).none { it.code == "nominee.guardian_required" })
    }

    @Test
    fun termAndFeeCombinations() {
        val base = Fixtures.fullForm()
        fun enc(term: MembershipTerm?, r: Int?, m: Int?) = base.copy(enclosures = base.enclosures.copy(term = term, registrationFeeInr = r, membershipFeeInr = m))
        assertTrue(validate(enc(MembershipTerm.ONE_YEAR, 50, 12)).none { it.severity == Severity.ERROR })
        assertTrue(validate(enc(MembershipTerm.FIVE_YEARS, 50, 60)).none { it.severity == Severity.ERROR })
        assertTrue(validate(enc(null, 50, 12)).none { it.severity == Severity.ERROR }) // derived from fees
        assertTrue(validate(enc(MembershipTerm.FIVE_YEARS, null, null)).none { it.severity == Severity.ERROR })
        for ((t, r, m) in listOf(Triple(MembershipTerm.ONE_YEAR, 50, 60), Triple(MembershipTerm.FIVE_YEARS, 50, 12), Triple(MembershipTerm.ONE_YEAR, 40, 12), Triple(null, 50, 24), Triple(null, 62, null))) {
            assertTrue(validate(enc(t, r, m)).has("fees.invalid_combination", Severity.ERROR), "$t $r $m")
        }
        assertTrue(validate(enc(null, null, null)).has("term.required", Severity.ERROR))
    }

    @Test
    fun identifierAndBankRules() {
        val base = Fixtures.fullForm()
        val bad = base.copy(
            header = base.header.copy(aadhaarNo = "234567890123", rationCardNo = "12"),
            item1 = base.item1.copy(phone = "12345"),
            item11Bank = base.item11Bank.copy(ifsc = "BAD", accountNo = "12ab"),
        )
        val issues = validate(bad)
        assertTrue(issues.has("aadhaar.checksum", Severity.ERROR))
        assertTrue(issues.has("ration_card.format", Severity.WARNING))
        assertTrue(issues.has("phone.length", Severity.ERROR))
        assertTrue(issues.has("ifsc.format", Severity.ERROR))
        assertTrue(issues.has("bank_account.format", Severity.WARNING))
    }

    @Test
    fun workDurationAndDeclaration() {
        val base = Fixtures.fullForm()
        val short = base.copy(declaration = base.declaration.copy(workDurationValue = 60, workDurationUnit = org.bocw.shared.enums.DurationUnit.DAYS))
        assertTrue(validate(short).has("work_duration.below_90_days", Severity.WARNING))
        val ok = base.copy(declaration = base.declaration.copy(workDurationValue = 3, workDurationUnit = org.bocw.shared.enums.DurationUnit.MONTHS))
        assertTrue(validate(ok).none { it.code.startsWith("work_duration") })
        assertTrue(validate(base.copy(declaration = base.declaration.copy(workDurationValue = 0))).has("work_duration.invalid", Severity.ERROR))
        assertTrue(validate(base.copy(declaration = base.declaration.copy(date = LocalDate(2026, 7, 1)))).has("declaration.date_future", Severity.ERROR))
        assertTrue(validate(base.copy(declaration = base.declaration.copy(signatureType = null))).has("signature.missing", Severity.WARNING))
    }

    @Test
    fun tradeAndDependantRows() {
        val base = Fixtures.fullForm()
        assertTrue(validate(base.copy(item10NatureOfWork = "welder")).none { it.code.startsWith("trade") })
        assertTrue(validate(base.copy(item10NatureOfWork = "qwerty")).has("trade.unrecognised", Severity.WARNING))
        assertTrue(validate(base.copy(item10NatureOfWork = null)).has("trade.missing", Severity.WARNING))
        val rows = base.item5Dependants + FormDependantRow(null, null, null) + FormDependantRow("Test Person", "cousin", 400)
        val issues = validate(base.copy(item5Dependants = rows))
        assertTrue(issues.has("age.implausible", Severity.ERROR))
        assertTrue(issues.has("relation.unrecognised", Severity.WARNING))
        assertEquals("dependant[3].age", issues.first { it.code == "age.implausible" }.field) // blank row skipped in numbering
    }

    @Test
    fun issuesNeverEchoValues() {
        val secret = "SECRETVALUE99"
        val bad = Fixtures.fullForm().copy(
            header = FormHeader(aadhaarNo = "99$secret", rationCardNo = secret),
            item1 = FormItem1Name(secret, secret),
            item10NatureOfWork = secret,
            item11Bank = FormItem11Bank(secret, ifsc = secret),
        )
        val text = validate(bad).joinToString { "${it.field} ${it.code} ${it.message}" }
        assertFalse(text.contains(secret))
        assertFalse(text.contains("99"))
    }
}
