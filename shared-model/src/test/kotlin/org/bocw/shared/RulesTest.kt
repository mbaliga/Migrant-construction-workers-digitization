package org.bocw.shared

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.Relation
import org.bocw.shared.text.TextNormalizer
import org.bocw.shared.validation.AgeRules
import org.bocw.shared.validation.Ifsc
import org.bocw.shared.validation.NomineeRules
import org.bocw.shared.validation.Percent2
import org.bocw.shared.validation.Phone
import org.bocw.shared.validation.RationCard
import org.bocw.shared.validation.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RulesTest {
    private fun d(y: Int, m: Int, day: Int) = LocalDate(y, m, day)

    // ---------- phone ----------
    @Test
    fun phoneAcceptedFormsNormaliseToE164() {
        val inputs = listOf(
            "9876543210", "+91 98765 43210", "+919876543210", "09876543210", "919876543210", "0091 9876543210",
            "98765-43210", "(98765) 43210", "౯౮౭౬౫౪౩౨౧౦", // Telugu digits
            "９８７６５４３２１０", // full-width
        )
        for (i in inputs) assertEquals("+919876543210", Phone.normaliseE164(i), i)
    }

    @Test
    fun phoneRejections() {
        val cases = mapOf(
            "" to "phone.format", "12345" to "phone.length", "98765432101" to "phone.length",
            "5876543210" to "phone.prefix", "0123456789" to "phone.prefix", "+14155552671" to "phone.length",
            "+91 12345 67890" to "phone.prefix", "abcdefghij" to "phone.format", "98765x3210" to "phone.format",
        )
        for ((input, code) in cases) {
            val r = Phone.validate(input, "worker.phone")
            assertFalse(r.isValid, input)
            assertEquals(code, r.errors.single().code, input)
        }
        assertFalse(Phone.validate(null).isValid)
        assertNull(Phone.forBlindIndex("nope"))
    }

    @Test
    fun phoneToStringIsMasked() {
        assertEquals("+91XXXXXX3210", Phone.validate("9876543210").value.toString())
    }

    // ---------- IFSC ----------
    @Test
    fun ifscTable() {
        for (ok in listOf("SBIN0001234", "HDFC0ABC123", "sbin0001234", " SBIN 0001234 ")) assertTrue(Ifsc.validate(ok).isValid, ok)
        assertEquals("SBIN0001234", Ifsc.validate("sbin0001234").value)
        for (bad in listOf("SBIN1001234", "SBI00001234", "SBIN000123", "SBIN00012345", "1234A001234", "", "SBIN0001-34!")) {
            val r = Ifsc.validate(bad, "worker.ifsc")
            assertFalse(r.isValid, bad)
            assertEquals("ifsc.format", r.errors.single().code)
        }
        assertFalse(Ifsc.validate(null).isValid)
    }

    // ---------- age ----------
    private val ref = d(2026, 6, 15)

    @Test
    fun ageBoundariesOnTheExactBirthday() {
        // turns 18 exactly on ref
        assertTrue(AgeRules.validateWorker(d(2008, 6, 15), null, ref).isValid)
        // one day short of 18 -> 17
        val young = AgeRules.validateWorker(d(2008, 6, 16), null, ref)
        assertEquals(listOf("age.too_young"), young.errors.map { it.code })
        // turns 60 exactly on ref: still valid
        assertEquals(60, AgeRules.validateWorker(d(1966, 6, 15), null, ref).value)
        // day before the 60th birthday: 59
        assertEquals(59, AgeRules.validateWorker(d(1966, 6, 16), null, ref).value)
        // turns 61 exactly on ref: rejected
        assertEquals(listOf("age.too_old"), AgeRules.validateWorker(d(1965, 6, 15), null, ref).errors.map { it.code })
        // day before the 61st birthday: still 60, valid
        assertEquals(60, AgeRules.validateWorker(d(1965, 6, 16), null, ref).value)
    }

    @Test
    fun declaredAgeTable() {
        val cases = listOf(17 to false, 18 to true, 35 to true, 60 to true, 61 to false)
        for ((age, ok) in cases) assertEquals(ok, AgeRules.validateWorker(null, age, ref).isValid, "age $age")
        assertEquals("age.implausible", AgeRules.validateWorker(null, 200, ref).errors.single().code)
        assertEquals("age.implausible", AgeRules.validateWorker(null, -1, ref).errors.single().code)
    }

    @Test
    fun eitherDobOrAgeIsRequired() {
        val r = AgeRules.validateWorker(null, null, ref)
        assertEquals("age.required", r.errors.single().code)
        assertTrue(AgeRules.validateWorker(d(1990, 1, 1), null, ref).isValid)
        assertTrue(AgeRules.validateWorker(null, 30, ref).isValid)
    }

    @Test
    fun futureDobAndMismatch() {
        assertEquals("dob.future", AgeRules.validateWorker(d(2027, 1, 1), null, ref).errors.single().code)
        val mismatch = AgeRules.validateWorker(d(1990, 1, 1), 50, ref)
        assertTrue(mismatch.isValid)
        assertEquals(listOf("age.dob_mismatch" to Severity.WARNING), mismatch.issues.map { it.code to it.severity })
        assertTrue(AgeRules.validateWorker(d(1990, 1, 1), 36, ref).issues.isEmpty()) // 36 on ref; consistent
        assertTrue(AgeRules.validateWorker(d(1990, 1, 1), 35, ref).issues.isEmpty()) // within a year
    }

    // ---------- nominee shares ----------
    @Test
    fun sharesSumExactlyTo100OnTwoDecimals() {
        fun shares(vararg s: String) = s.map { Percent2.parse(it)!! }
        assertTrue(NomineeRules.validateShares(shares("33.33", "33.33", "33.34")).isEmpty())
        assertTrue(NomineeRules.validateShares(shares("100")).isEmpty())
        assertTrue(NomineeRules.validateShares(shares("50", "25.50", "24.5")).isEmpty())
        assertEquals("nominee.shares_sum", NomineeRules.validateShares(shares("33.33", "33.33", "33.33")).single().code)
        assertEquals("nominee.shares_sum", NomineeRules.validateShares(shares("33.33", "33.33", "33.35")).single().code)
        assertEquals("nominee.shares_sum", NomineeRules.validateShares(shares("99.99")).single().code)
        assertEquals("nominee.shares_missing", NomineeRules.validateShares(emptyList()).single().code)
        val zero = NomineeRules.validateShares(shares("0", "100"))
        assertEquals(listOf("nominees[0].share_percent"), zero.map { it.field })
        assertTrue(NomineeRules.validateShares(listOf(Percent2(10100))).any { it.code == "nominee.share_range" })
    }

    @Test
    fun percentParsing() {
        assertEquals(3333, Percent2.parse("33.33")!!.hundredths)
        assertEquals(5000, Percent2.parse("50")!!.hundredths)
        assertEquals(1250, Percent2.parse("12.5%")!!.hundredths)
        assertNull(Percent2.parse("33.333"))
        assertNull(Percent2.parse("-5"))
        assertNull(Percent2.parse("abc"))
        assertEquals("33.05", Percent2(3305).toString())
        assertEquals("100.00", Percent2.FULL.toString())
    }

    @Test
    fun minorNomineeNeedsGuardian() {
        assertEquals("nominee.guardian_required", NomineeRules.validateGuardian(17, false, null, "nominee[0]").single().code)
        assertEquals("nominee[0].guardian_name", NomineeRules.validateGuardian(10, false, "  ", "nominee[0]").single().field)
        assertEquals(1, NomineeRules.validateGuardian(null, true, null).size)
        assertTrue(NomineeRules.validateGuardian(17, false, "Guardian Name").isEmpty())
        assertTrue(NomineeRules.validateGuardian(18, false, null).isEmpty()) // 18 is an adult
        assertTrue(NomineeRules.validateGuardian(null, false, null).isEmpty())
        assertTrue(NomineeRules.isMinor(17)); assertFalse(NomineeRules.isMinor(18)); assertFalse(NomineeRules.isMinor(null))
    }

    @Test
    fun spouseRuleIsAWarningNeverAnError() {
        val w = NomineeRules.spouseRule(listOf(Relation.SPOUSE, Relation.SON), Relation.SON)
        assertEquals(listOf("nominee.not_spouse" to Severity.WARNING), w.map { it.code to it.severity })
        assertEquals(1, NomineeRules.spouseRule(listOf(Relation.SPOUSE), null).size)
        assertTrue(NomineeRules.spouseRule(listOf(Relation.SPOUSE), Relation.SPOUSE).isEmpty())
        assertTrue(NomineeRules.spouseRule(listOf(Relation.SON, Relation.MOTHER), Relation.MOTHER).isEmpty()) // no spouse -> anyone
        assertTrue(NomineeRules.spouseRule(emptyList(), Relation.SON).isEmpty())
    }

    // ---------- normalisers ----------
    @Test
    fun nameNormalisationForBlindIndex() {
        val cases = listOf(
            "  Sri  Ramesh   KUMAR " to "ramesh kumar",
            "Smt. Lakshmi Devi" to "lakshmi devi",
            "MR. Ravi" to "ravi",
            "Late Sri Ramaiah" to "ramaiah",
            "Ramesh Kumar garu" to "ramesh kumar",
            "Ramesh-Kumar" to "ramesh kumar",
            "Ｒａｍｅｓｈ   Kumar" to "ramesh kumar", // full-width + nbsp
            "Ram​esh" to "ramesh", // zero-width space
            "Sri" to "sri", // an honorific alone is kept
            "" to "",
            "శ్రీ రమేష్" to "రమేష్", // Telugu Sri + name, marks preserved
        )
        for ((input, expected) in cases) assertEquals(expected, TextNormalizer.nameForBlindIndex(input), input)
        assertEquals(TextNormalizer.nameForBlindIndex("Sri Ramesh Kumar"), TextNormalizer.nameForBlindIndex("ramesh   kumar"))
    }

    @Test
    fun otherBlindIndexNormalisers() {
        assertEquals("AB1234567", TextNormalizer.rationCardForBlindIndex(" ab-123 4567 "))
        assertEquals("1234", TextNormalizer.asciiDigits("१२३४"))
        assertEquals("a b", TextNormalizer.collapseWhitespace("  a \n\t b "))
        assertEquals("ffi", TextNormalizer.compat("ﬃ"))
    }

    @Test
    fun rationCardIsLenient() {
        assertTrue(RationCard.validate("WAP 1234567").isValid)
        assertEquals("WAP1234567", RationCard.validate("wap-1234567").value)
        val bad = RationCard.validate("12")
        assertTrue(bad.isValid, "format problems are warnings, not errors")
        assertEquals(Severity.WARNING, bad.issues.single().severity)
        assertEquals(Severity.WARNING, RationCard.validate(null).issues.single().severity)
    }
}
