package org.bocw.shared.form

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.DocumentAttached
import org.bocw.shared.enums.DurationUnit
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.SignatureType
import org.bocw.shared.enums.SocialCategory
import org.bocw.shared.validation.Verhoeff

/** All values are synthetic. */
object Fixtures {
    val AADHAAR: String = "23456789012".let { it + Verhoeff.checkDigit(it) }
    val TODAY = LocalDate(2026, 6, 15)

    /** Canonical, fully populated Form XXVII (already in the normalised shape the mapper emits). */
    fun fullForm() = FormXXVII(
        header = FormHeader(
            applicationNo = "APP-0001", registrationNo = "REG-0001", rationCardNo = "WAP1234567",
            aadhaarNo = AADHAAR, photoObjectKey = "photos/test.jpg", voterIdNo = "ABC1234567",
        ),
        item1 = FormItem1Name("Test Worker One", "+919876543210"),
        item2 = FormItem2Caste(SocialCategory.BC),
        item3 = FormItem3Age(dob = LocalDate(1990, 3, 12), age = 36),
        item4 = FormItem4Guardian("Test Father One"),
        item5Dependants = listOf(
            FormDependantRow("Test Spouse One", "spouse", 32),
            FormDependantRow("Test Child One", "son", 8),
            FormDependantRow("Test Child Two", "daughter", 5),
        ),
        item6Nominee = FormItem6Nominee(
            fullName = "Test Spouse One", fatherOrHusbandName = "Test Worker One", age = 32, relationship = "spouse",
            phone = "+919812345678", bankAccountNo = "998877665544", ifsc = "SBIN0001234",
        ),
        item7PermanentAddress = FormAddress("H.No 1-2, Test Village, Test Mandal"),
        item8PresentAddress = FormAddress("Plot 5, Test Colony, Test City", district = "Hyderabad"),
        item9Employer = FormItem9Employer("Test Builders Pvt Ltd", "Test Road, Test City"),
        item10NatureOfWork = "mason",
        item11Bank = FormItem11Bank("123456789012", "State Bank of India", "Test Branch", "Test Town", "SBIN0001234"),
        item12Insurance = FormItem12Insurance(janashreeBima = false, aamAadmiBima = true, aarogyasri = true),
        item13Migrant = FormItem13Migrant(true, "Test Village", "Test District", "Odisha", "Came for work in 2019"),
        declaration = FormDeclaration(2, DurationUnit.YEARS, "Hyderabad", LocalDate(2026, 6, 10), SignatureType.THUMB_IMPRESSION),
        enclosures = FormEnclosures(
            MembershipTerm.FIVE_YEARS, 50, 60, LocalDate(2026, 6, 10),
            listOf(DocumentAttached.PHOTOS, DocumentAttached.RATION, DocumentAttached.AADHAAR),
        ),
        acknowledgement = FormAcknowledgement("ACK-2026-0042", LocalDate(2026, 6, 10), "Test Official"),
        gender = "male",
        preferredLanguage = "te",
    )
}
