package org.bocw.shared.form

import org.bocw.shared.date.LocalDate
import org.bocw.shared.draft.FormXXVIIMapper
import org.bocw.shared.draft.MapperContext
import org.bocw.shared.enums.DocumentAttached
import org.bocw.shared.enums.EnrollmentStatus
import org.bocw.shared.enums.Gender
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.Relation
import org.bocw.shared.enums.SignatureType
import org.bocw.shared.enums.SocialCategory
import org.bocw.shared.enums.Trade
import org.bocw.shared.enums.WorkerStatus
import org.bocw.shared.id.Uuid7
import org.bocw.shared.id.Uuid7Generator
import org.bocw.shared.validation.Percent2
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FormXXVIIMapperTest {
    private val ctx = MapperContext(capturedOn = Fixtures.TODAY, captureBundleId = "bundle-1", currentSiteId = "site-1")
    private fun mapper() = FormXXVIIMapper(Uuid7Generator({ 1_700_000_000_000L }, Random(9)))

    @Test
    fun fullFormMapsEveryColumn() {
        val form = Fixtures.fullForm()
        val m = mapper().map(form, ctx.copy(enrolledOn = LocalDate(2026, 6, 20)))
        val w = m.worker
        assertTrue(Uuid7.isValid(w.id))
        assertEquals("Test Worker One", w.fullName)
        assertEquals("test worker one", w.nameBidxInput)
        assertEquals("+919876543210", w.phone); assertEquals(w.phone, w.phoneBidxInput)
        assertEquals("photos/test.jpg", w.photoObjectKey)
        assertEquals(Fixtures.AADHAAR.takeLast(4), w.aadhaarLast4); assertEquals(Fixtures.AADHAAR, w.aadhaarRef)
        assertEquals("WAP1234567", w.rationCardNo); assertEquals("WAP1234567", w.rationCardBidxInput)
        assertEquals(SocialCategory.BC, w.socialCategory)
        assertEquals(LocalDate(1990, 3, 12), w.dob); assertEquals(36, w.ageDeclared); assertEquals(1990, w.birthYear)
        assertEquals(Gender.MALE, w.gender); assertEquals("Test Father One", w.fatherOrHusband)
        assertEquals("H.No 1-2, Test Village, Test Mandal", w.permanentAddress)
        assertEquals("Hyderabad", w.presentDistrict); assertEquals("site-1", w.currentSiteId)
        assertEquals("Test Builders Pvt Ltd", w.employerName); assertEquals(Trade.MASON, w.trade)
        assertEquals(2, w.workDurationValue); assertEquals(org.bocw.shared.enums.DurationUnit.YEARS, w.workDurationUnit)
        assertEquals("123456789012", w.bankAccount); assertEquals("SBIN0001234", w.ifsc)
        assertEquals(false, w.hasJanashreeBima); assertEquals(true, w.hasAamAadmiBima); assertEquals(true, w.hasAarogyasri)
        assertTrue(w.isMigrant); assertEquals("Odisha", w.originState); assertEquals("Came for work in 2019", w.migrationNotesEn)
        assertEquals("te", w.preferredLanguage); assertEquals(WorkerStatus.DRAFT, w.status)

        assertEquals(3, m.dependants.size)
        assertTrue(m.dependants.all { it.workerId == w.id && it.capturedOn == Fixtures.TODAY && Uuid7.isValid(it.id) })
        assertEquals(listOf("spouse", "son", "daughter"), m.dependants.map { it.relation })
        assertEquals(listOf(32, 8, 5), m.dependants.map { it.ageAtCapture })

        val n = m.nominees.single()
        assertEquals(w.id, n.workerId); assertEquals(m.dependants[0].id, n.dependantId) // linked to the spouse
        assertEquals("spouse", n.relation); assertEquals(Percent2.FULL, n.sharePercent); assertFalse(n.isMinor)
        assertEquals("+919812345678", n.phone); assertEquals("998877665544", n.bankAccount)

        val e = m.enrollment
        assertEquals(w.id, e.workerId); assertEquals("TS-BOCWWB", e.board); assertEquals("TS-FORM-XXVII", e.formCode)
        assertEquals(MembershipTerm.FIVE_YEARS, e.membershipTerm); assertEquals(50, e.registrationFeeInr); assertEquals(60, e.membershipFeeInr)
        assertEquals(LocalDate(2031, 6, 20), e.validUntil); assertEquals(LocalDate(2031, 5, 21), e.renewalDueOn)
        assertEquals("ACK-2026-0042", e.acknowledgementNo); assertEquals("APP-0001", e.applicationNo); assertEquals("REG-0001", e.registrationNo)
        assertEquals(LocalDate(2026, 6, 10), e.declaredOn); assertEquals("Hyderabad", e.declaredPlace)
        assertEquals(SignatureType.THUMB_IMPRESSION, e.signatureType)
        assertEquals(listOf(DocumentAttached.PHOTOS, DocumentAttached.RATION, DocumentAttached.AADHAAR), e.documentsAttached)
        assertEquals("bundle-1", e.captureBundleId); assertEquals(EnrollmentStatus.CAPTURED, e.status)
        assertTrue(m.issues.isEmpty())
    }

    @Test
    fun roundTripFormToDraftsAndBack() {
        val form = Fixtures.fullForm()
        val mapper = mapper()
        val first = mapper.map(form, ctx)
        val back = mapper.toForm(first)
        // ack date/official live only on the paper slip, everything else must survive
        assertEquals(form.copy(acknowledgement = form.acknowledgement.copy(date = null, receivingOfficial = null)), back)
        val second = mapper.map(back, ctx)
        assertEquals(first.worker.copy(id = "", ), second.worker.copy(id = ""))
        assertEquals(first.dependants.map { it.copy(id = "", workerId = "") }, second.dependants.map { it.copy(id = "", workerId = "") })
        assertEquals(first.nominees.map { it.copy(id = "", workerId = "", dependantId = null) }, second.nominees.map { it.copy(id = "", workerId = "", dependantId = null) })
        assertEquals(first.enrollment.copy(id = "", workerId = ""), second.enrollment.copy(id = "", workerId = ""))
    }

    @Test
    fun renewalScheduleOnlyWhenEnrolledOnKnown() {
        val e = mapper().map(Fixtures.fullForm(), ctx).enrollment
        assertNull(e.enrolledOn); assertNull(e.validUntil); assertNull(e.renewalDueOn)
        val leap = mapper().map(Fixtures.fullForm().copy(enclosures = Fixtures.fullForm().enclosures.copy(term = MembershipTerm.ONE_YEAR, membershipFeeInr = 12)), ctx.copy(enrolledOn = LocalDate(2024, 2, 29))).enrollment
        assertEquals(LocalDate(2025, 2, 28), leap.validUntil); assertEquals(LocalDate(2025, 1, 29), leap.renewalDueOn)
    }

    @Test
    fun termDerivedFromFeesAndFeesFromTerm() {
        val base = Fixtures.fullForm()
        val byFees = mapper().map(base.copy(enclosures = FormEnclosures(null, 50, 12)), ctx).enrollment
        assertEquals(MembershipTerm.ONE_YEAR, byFees.membershipTerm); assertEquals(12, byFees.membershipFeeInr)
        val byTerm = mapper().map(base.copy(enclosures = FormEnclosures(MembershipTerm.FIVE_YEARS)), ctx).enrollment
        assertEquals(50, byTerm.registrationFeeInr); assertEquals(60, byTerm.membershipFeeInr)
        val invalid = mapper().map(base.copy(enclosures = FormEnclosures(null, 50, 24)), ctx)
        assertNull(invalid.enrollment.membershipTerm)
        assertTrue(invalid.issues.any { it.code == "fees.invalid_combination" })
    }

    @Test
    fun tradeNormalisedAndBirthYearFromDeclaredAge() {
        val base = Fixtures.fullForm()
        val m = mapper().map(base.copy(item10NatureOfWork = "Raj Mistri", item3 = FormItem3Age(age = 40)), ctx)
        assertEquals(Trade.MASON, m.worker.trade)
        assertNull(m.worker.dob); assertEquals(40, m.worker.ageDeclared)
        assertEquals(2026 - 40, m.worker.birthYear) // reference year = declaration date (2026-06-10)
        assertEquals(Trade.OTHER, mapper().map(base.copy(item10NatureOfWork = "welder"), ctx).worker.trade)
        assertNull(mapper().map(base.copy(item10NatureOfWork = null), ctx).worker.trade)
    }

    @Test
    fun migrantFlagInferredFromOriginFields() {
        val base = Fixtures.fullForm()
        assertTrue(mapper().map(base.copy(item13Migrant = FormItem13Migrant(null, state = "Bihar")), ctx).worker.isMigrant)
        assertFalse(mapper().map(base.copy(item13Migrant = FormItem13Migrant()), ctx).worker.isMigrant)
        assertFalse(mapper().map(base.copy(item13Migrant = FormItem13Migrant(isMigrant = false, state = "Bihar")), ctx).worker.isMigrant)
    }

    @Test
    fun nomineeLinkingAndMinorDerivation() {
        val base = Fixtures.fullForm()
        // spouse nominee with a different spelling of the name still links to the spouse dependant
        val spouse = mapper().map(base.copy(item6Nominee = base.item6Nominee.copy(fullName = "Smt Someone Else", relationship = "Wife")), ctx)
        assertEquals(spouse.dependants[0].id, spouse.nominees.single().dependantId)
        assertEquals("spouse", spouse.nominees.single().relation)
        // non-spouse nominee links by name + relation
        val son = mapper().map(base.copy(item6Nominee = FormItem6Nominee("Sri Test Child One", null, 8, "son", guardianName = "Test Spouse One")), ctx)
        assertEquals(son.dependants[1].id, son.nominees.single().dependantId)
        assertTrue(son.nominees.single().isMinor)
        assertTrue(son.issues.any { it.code == "nominee.not_spouse" })
        assertTrue(son.issues.none { it.code == "nominee.guardian_required" })
        // unknown person: no link, adult
        val other = mapper().map(base.copy(item6Nominee = FormItem6Nominee("Someone Else", null, 40, "brother")), ctx)
        assertNull(other.nominees.single().dependantId); assertFalse(other.nominees.single().isMinor)
        // minor without guardian is flagged
        val noGuardian = mapper().map(base.copy(item6Nominee = FormItem6Nominee("Test Child Two", null, 5, "daughter")), ctx)
        assertTrue(noGuardian.issues.any { it.code == "nominee.guardian_required" })
        // blank nominee -> none
        assertTrue(mapper().map(base.copy(item6Nominee = FormItem6Nominee()), ctx).nominees.isEmpty())
    }

    @Test
    fun relationsNormalisedAndBlankDependantRowsSkipped() {
        val rows = listOf(
            FormDependantRow("A", "Bharya", 30), FormDependantRow(null, null, null), FormDependantRow("B", "Koduku", 6),
            FormDependantRow("C", "cousin", 20), FormDependantRow("D", null, null), FormDependantRow(null, "son", 3),
        )
        val m = mapper().map(Fixtures.fullForm().copy(item5Dependants = rows), ctx)
        assertEquals(listOf("A", "B", "C", "D"), m.dependants.map { it.fullName })
        assertEquals(listOf("spouse", "son", "cousin", "other"), m.dependants.map { it.relation })
        assertEquals(Relation.SPOUSE.code, m.dependants[0].relation)
    }

    @Test
    fun invalidValuesAreDroppedFromDraftsAndReported() {
        val base = Fixtures.fullForm()
        val m = mapper().map(
            base.copy(header = base.header.copy(aadhaarNo = "234567890123"), item1 = base.item1.copy(phone = "123"), item11Bank = base.item11Bank.copy(ifsc = "bad")),
            ctx,
        )
        assertNull(m.worker.aadhaarRef); assertNull(m.worker.aadhaarLast4); assertNull(m.worker.phone); assertNull(m.worker.phoneBidxInput); assertNull(m.worker.ifsc)
        val codes = m.issues.map { it.code }
        assertTrue("aadhaar.checksum" in codes && "phone.length" in codes && "ifsc.format" in codes)
    }

    @Test
    fun nameBidxInputIsHonorificAndCaseInsensitive() {
        val a = mapper().map(Fixtures.fullForm().copy(item1 = FormItem1Name("  SRI  ramesh   Kumar ", "9876543210")), ctx).worker
        val b = mapper().map(Fixtures.fullForm().copy(item1 = FormItem1Name("Ramesh Kumar", "+91 98765 43210")), ctx).worker
        assertEquals(a.nameBidxInput, b.nameBidxInput); assertEquals(a.phoneBidxInput, b.phoneBidxInput)
        assertEquals("SRI ramesh Kumar", a.fullName) // stored text keeps the original casing, only whitespace is collapsed
    }

    @Test
    fun toStringNeverPrintsPersonalData() {
        val form = Fixtures.fullForm()
        val m = mapper().map(form, ctx)
        val dumps = listOf(
            form.toString(), form.header.toString(), form.item1.toString(), form.item6Nominee.toString(), form.item5Dependants.toString(),
            form.item11Bank.toString(), form.item13Migrant.toString(), form.acknowledgement.toString(), form.item7PermanentAddress.toString(),
            m.toString(), m.worker.toString(), m.dependants.toString(), m.nominees.toString(), m.enrollment.toString(),
        )
        for (d in dumps) {
            for (secret in listOf("Test Worker", "Test Spouse", Fixtures.AADHAAR, Fixtures.AADHAAR.takeLast(4), "9876543210", "WAP1234567", "123456789012", "Odisha", "Test Village", "SBIN")) {
                assertFalse(d.contains(secret), "leaked '$secret' in $d")
            }
        }
        assertNotNull(m.worker.toString().takeIf { it.contains(m.worker.id) })
    }
}
