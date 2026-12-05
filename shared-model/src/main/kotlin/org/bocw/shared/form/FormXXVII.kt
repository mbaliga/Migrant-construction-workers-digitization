package org.bocw.shared.form

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.DocumentAttached
import org.bocw.shared.enums.DurationUnit
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.SignatureType
import org.bocw.shared.enums.SocialCategory

/*
 * Telangana BOCW Form XXVII, item by item. Values are what was captured (OCR + tech confirmation) and are PII:
 * every class overrides toString() so an accidental log line prints no personal data.
 * Free-text fields stay as typed; the mapper normalises them. Fields marked EXTRA are asked by the tech app and
 * are not on the paper form.
 */

/** Header: office ids, ID card numbers and the pasted passport photo. */
data class FormHeader(
    val applicationNo: String? = null,       // office use
    val registrationNo: String? = null,      // office use
    val rationCardNo: String? = null,
    val aadhaarNo: String? = null,
    val photoObjectKey: String? = null,
    val voterIdNo: String? = null,           // enclosure; optional
) { override fun toString() = "FormHeader(redacted)" }

/** Item 1: name and phone. */
data class FormItem1Name(val fullName: String? = null, val phone: String? = null) {
    override fun toString() = "FormItem1Name(redacted)"
}

/** Item 2: caste / community tick-box. */
data class FormItem2Caste(val category: SocialCategory? = null) { override fun toString() = "FormItem2Caste(redacted)" }

/** Item 3: date of birth, or age when the date is unknown. */
data class FormItem3Age(val dob: LocalDate? = null, val age: Int? = null) { override fun toString() = "FormItem3Age(redacted)" }

/** Item 4: father's or husband's name. */
data class FormItem4Guardian(val fatherOrHusbandName: String? = null) { override fun toString() = "FormItem4Guardian(redacted)" }

/** One row of the item 5 table. */
data class FormDependantRow(val name: String? = null, val relationship: String? = null, val age: Int? = null) {
    val isBlank: Boolean get() = name.isNullOrBlank() && relationship.isNullOrBlank() && age == null
    override fun toString() = "FormDependantRow(redacted)"
}

/** Item 6: nominee. Phone, guardian, bank are EXTRA (not on paper). */
data class FormItem6Nominee(
    val fullName: String? = null,
    val fatherOrHusbandName: String? = null,
    val age: Int? = null,
    val relationship: String? = null,
    val phone: String? = null,
    val guardianName: String? = null,
    val bankAccountNo: String? = null,
    val ifsc: String? = null,
) {
    val isBlank: Boolean get() = listOf(fullName, fatherOrHusbandName, relationship, phone, guardianName).all { it.isNullOrBlank() } && age == null
    override fun toString() = "FormItem6Nominee(redacted)"
}

/** Items 7 / 8: address text. [district] is EXTRA (picked by the tech; stored in clear for maps). */
data class FormAddress(val text: String? = null, val district: String? = null) {
    override fun toString() = "FormAddress(redacted)"
}

/** Item 9: employer (an organisation). */
data class FormItem9Employer(val name: String? = null, val address: String? = null) {
    override fun toString() = "FormItem9Employer(redacted)"
}

/** Item 11: bank. The form has no IFSC; [ifsc] is EXTRA. */
data class FormItem11Bank(
    val accountNo: String? = null,
    val bankName: String? = null,
    val branch: String? = null,
    val villageOrTown: String? = null,
    val ifsc: String? = null,
) { override fun toString() = "FormItem11Bank(redacted)" }

/** Item 12: insurance already held (three yes/no ticks; null = not answered). */
data class FormItem12Insurance(
    val janashreeBima: Boolean? = null,
    val aamAadmiBima: Boolean? = null,      // includes Indira Bima Yojana
    val aarogyasri: Boolean? = null,
)

/** Item 13: migrant details. [isMigrant] null means "infer from the origin fields". [district] is EXTRA. */
data class FormItem13Migrant(
    val isMigrant: Boolean? = null,
    val villageOrTown: String? = null,
    val district: String? = null,
    val state: String? = null,
    val placeMigratedFrom: String? = null,
) { override fun toString() = "FormItem13Migrant(redacted)" }

/** Declaration: "I have worked for N days/months/years", place, date, signature or thumb impression. */
data class FormDeclaration(
    val workDurationValue: Int? = null,
    val workDurationUnit: DurationUnit? = null,
    val place: String? = null,
    val date: LocalDate? = null,
    val signatureType: SignatureType? = null,
)

/** Enclosures and fees. [term] may be omitted when the fee pair identifies it. */
data class FormEnclosures(
    val term: MembershipTerm? = null,
    val registrationFeeInr: Int? = null,
    val membershipFeeInr: Int? = null,
    val feePaidOn: LocalDate? = null,
    val documentsAttached: List<DocumentAttached> = emptyList(),
)

/** Tear-off acknowledgement slip. */
data class FormAcknowledgement(
    val ackNo: String? = null,
    val date: LocalDate? = null,
    val receivingOfficial: String? = null,
) { override fun toString() = "FormAcknowledgement(redacted)" }

data class FormXXVII(
    val header: FormHeader = FormHeader(),
    val item1: FormItem1Name = FormItem1Name(),
    val item2: FormItem2Caste = FormItem2Caste(),
    val item3: FormItem3Age = FormItem3Age(),
    val item4: FormItem4Guardian = FormItem4Guardian(),
    val item5Dependants: List<FormDependantRow> = emptyList(),
    val item6Nominee: FormItem6Nominee = FormItem6Nominee(),
    val item7PermanentAddress: FormAddress = FormAddress(),
    val item8PresentAddress: FormAddress = FormAddress(),
    val item9Employer: FormItem9Employer = FormItem9Employer(),
    val item10NatureOfWork: String? = null,
    val item11Bank: FormItem11Bank = FormItem11Bank(),
    val item12Insurance: FormItem12Insurance = FormItem12Insurance(),
    val item13Migrant: FormItem13Migrant = FormItem13Migrant(),
    val declaration: FormDeclaration = FormDeclaration(),
    val enclosures: FormEnclosures = FormEnclosures(),
    val acknowledgement: FormAcknowledgement = FormAcknowledgement(),
    /** EXTRA: not on the paper form; the tech app records it. */
    val gender: String? = null,
    /** EXTRA: ISO 639 code of the worker's preferred language. */
    val preferredLanguage: String? = null,
) { override fun toString() = "FormXXVII(redacted)" }
