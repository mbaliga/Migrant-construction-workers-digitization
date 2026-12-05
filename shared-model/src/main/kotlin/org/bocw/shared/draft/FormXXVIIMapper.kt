package org.bocw.shared.draft

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.Gender
import org.bocw.shared.enums.EnrollmentStatus
import org.bocw.shared.enums.Relation
import org.bocw.shared.enums.Trade
import org.bocw.shared.enums.WorkerStatus
import org.bocw.shared.form.FormAcknowledgement
import org.bocw.shared.form.FormAddress
import org.bocw.shared.form.FormDeclaration
import org.bocw.shared.form.FormDependantRow
import org.bocw.shared.form.FormEnclosures
import org.bocw.shared.form.FormHeader
import org.bocw.shared.form.FormItem11Bank
import org.bocw.shared.form.FormItem12Insurance
import org.bocw.shared.form.FormItem13Migrant
import org.bocw.shared.form.FormItem1Name
import org.bocw.shared.form.FormItem2Caste
import org.bocw.shared.form.FormItem3Age
import org.bocw.shared.form.FormItem4Guardian
import org.bocw.shared.form.FormItem6Nominee
import org.bocw.shared.form.FormItem9Employer
import org.bocw.shared.form.FormXXVII
import org.bocw.shared.form.FormXXVIIValidator
import org.bocw.shared.id.Uuid7Generator
import org.bocw.shared.membership.MembershipPolicy
import org.bocw.shared.text.TextNormalizer
import org.bocw.shared.validation.Aadhaar
import org.bocw.shared.validation.AgeRules
import org.bocw.shared.validation.Ifsc
import org.bocw.shared.validation.NomineeRules
import org.bocw.shared.validation.Percent2
import org.bocw.shared.validation.Phone
import org.bocw.shared.validation.ValidationIssue

/**
 * @property capturedOn date the form was captured (dependant `captured_on`, fallback for birth-year derivation).
 * @property enrolledOn board approval date when already known; fills `valid_until` / `renewal_due_on`.
 */
data class MapperContext(
    val capturedOn: LocalDate,
    val enrolledOn: LocalDate? = null,
    val captureBundleId: String? = null,
    val currentSiteId: String? = null,
    val board: String = BOARD_TS_BOCWWB,
    val formCode: String = FORM_CODE_TS_XXVII,
) {
    companion object {
        const val BOARD_TS_BOCWWB = "TS-BOCWWB"
        const val FORM_CODE_TS_XXVII = "TS-FORM-XXVII"
    }
}

data class FormXXVIIMapping(
    val worker: WorkerDraft,
    val dependants: List<DependantDraft>,
    val nominees: List<NomineeDraft>,
    val enrollment: EnrollmentDraft,
    /** Output of [FormXXVIIValidator]; values dropped from the drafts because they were invalid are reported here. */
    val issues: List<ValidationIssue>,
) { override fun toString() = "FormXXVIIMapping(workerId=${worker.id})" }

/** Form XXVII -> domain drafts (and back). Invalid values (bad Aadhaar, phone, IFSC) are dropped from drafts and reported in [FormXXVIIMapping.issues]. */
class FormXXVIIMapper(private val ids: Uuid7Generator = Uuid7Generator()) {

    fun map(form: FormXXVII, ctx: MapperContext): FormXXVIIMapping {
        val workerId = ids.next()
        val worker = mapWorker(form, ctx, workerId)
        val dependants = form.item5Dependants.filterNot { it.isBlank }.mapNotNull { row ->
            val name = row.name?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            DependantDraft(
                id = ids.next(), workerId = workerId, fullName = name,
                relation = relationText(row.relationship),
                ageAtCapture = row.age?.takeIf { it in 0..AgeRules.MAX_PLAUSIBLE_AGE },
                capturedOn = ctx.capturedOn, dob = null, gender = null, isStudent = null, schoolClass = null, disability = null,
            )
        }
        val nominees = mapNominee(form, workerId, dependants)
        val enrollment = mapEnrollment(form, ctx, workerId)
        return FormXXVIIMapping(worker, dependants, nominees, enrollment, FormXXVIIValidator.validate(form, ctx.capturedOn))
    }

    private fun mapWorker(form: FormXXVII, ctx: MapperContext, workerId: String): WorkerDraft {
        val name = TextNormalizer.collapseWhitespace(form.item1.fullName.orEmpty())
        val phone = Phone.normaliseE164(form.item1.phone)
        val aadhaar = form.header.aadhaarNo?.let { Aadhaar.validate(it).value }
        val ration = form.header.rationCardNo?.let(TextNormalizer::rationCardForBlindIndex)?.takeIf { it.isNotEmpty() }
        val age = form.item3.age?.takeIf { it in 0..AgeRules.MAX_PLAUSIBLE_AGE }
        val refDate = form.declaration.date ?: ctx.capturedOn
        val m = form.item13Migrant
        val originFields = listOf(m.villageOrTown, m.district, m.state, m.placeMigratedFrom)
        val bank = form.item11Bank
        return WorkerDraft(
            id = workerId,
            fullName = name,
            nameBidxInput = TextNormalizer.nameForBlindIndex(name),
            phone = phone,
            phoneBidxInput = phone,
            photoObjectKey = clean(form.header.photoObjectKey),
            aadhaarLast4 = aadhaar?.last4,
            aadhaarRef = aadhaar?.digits,
            rationCardNo = ration,
            rationCardBidxInput = ration,
            voterId = form.header.voterIdNo?.let(TextNormalizer::tokenForBlindIndex)?.takeIf { it.isNotEmpty() },
            eshramUan = null,
            socialCategory = form.item2.category,
            dob = form.item3.dob,
            ageDeclared = age,
            birthYear = form.item3.dob?.year ?: age?.let { refDate.year - it },
            gender = Gender.normalise(form.gender),
            fatherOrHusband = clean(form.item4.fatherOrHusbandName),
            permanentAddress = clean(form.item7PermanentAddress.text),
            presentAddress = clean(form.item8PresentAddress.text),
            presentDistrict = clean(form.item8PresentAddress.district),
            currentSiteId = ctx.currentSiteId,
            employerName = clean(form.item9Employer.name),
            employerAddress = clean(form.item9Employer.address),
            trade = Trade.normalise(form.item10NatureOfWork),
            workDurationValue = form.declaration.workDurationValue?.takeIf { it > 0 && form.declaration.workDurationUnit != null },
            workDurationUnit = form.declaration.workDurationUnit?.takeIf { form.declaration.workDurationValue?.let { v -> v > 0 } == true },
            bankAccount = bank.accountNo?.filterNot { it == ' ' || it == '-' }?.takeIf { it.isNotEmpty() },
            bankName = clean(bank.bankName),
            bankBranch = clean(bank.branch),
            bankVillageTown = clean(bank.villageOrTown),
            ifsc = bank.ifsc?.let { Ifsc.validate(it).value },
            hasJanashreeBima = form.item12Insurance.janashreeBima,
            hasAamAadmiBima = form.item12Insurance.aamAadmiBima,
            hasAarogyasri = form.item12Insurance.aarogyasri,
            isMigrant = m.isMigrant ?: originFields.any { !it.isNullOrBlank() },
            originVillageTown = clean(m.villageOrTown),
            originDistrict = clean(m.district),
            originState = clean(m.state),
            migrationNotesEn = clean(m.placeMigratedFrom),
            preferredLanguage = clean(form.preferredLanguage)?.lowercase(),
            status = WorkerStatus.DRAFT,
        )
    }

    private fun mapNominee(form: FormXXVII, workerId: String, dependants: List<DependantDraft>): List<NomineeDraft> {
        val n = form.item6Nominee
        val name = n.fullName?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val rel = Relation.normalise(n.relationship)
        val nameKey = TextNormalizer.nameForBlindIndex(name)
        val relText = relationText(n.relationship)
        val linked = if (rel == Relation.SPOUSE) dependants.firstOrNull { it.relation == Relation.SPOUSE.code }
        else dependants.firstOrNull { it.relation == relText && TextNormalizer.nameForBlindIndex(it.fullName) == nameKey }
        val age = n.age?.takeIf { it in 0..AgeRules.MAX_PLAUSIBLE_AGE }
        return listOf(
            NomineeDraft(
                id = ids.next(), workerId = workerId, dependantId = linked?.id, fullName = name,
                fatherOrHusband = clean(n.fatherOrHusbandName), age = age, relation = relText,
                phone = Phone.normaliseE164(n.phone), sharePercent = Percent2.FULL,
                isMinor = NomineeRules.isMinor(age), guardianName = clean(n.guardianName),
                bankAccount = n.bankAccountNo?.filterNot { it == ' ' || it == '-' }?.takeIf { it.isNotEmpty() },
                ifsc = n.ifsc?.let { Ifsc.validate(it).value },
            ),
        )
    }

    private fun mapEnrollment(form: FormXXVII, ctx: MapperContext, workerId: String): EnrollmentDraft {
        val e = form.enclosures
        val term = FormXXVIIValidator.resolveTerm(e)
        val schedule = if (term != null && ctx.enrolledOn != null) MembershipPolicy.schedule(ctx.enrolledOn, term) else null
        return EnrollmentDraft(
            id = ids.next(), workerId = workerId, board = ctx.board, formCode = ctx.formCode,
            applicationNo = clean(form.header.applicationNo), registrationNo = clean(form.header.registrationNo),
            acknowledgementNo = clean(form.acknowledgement.ackNo),
            membershipTerm = term,
            registrationFeeInr = term?.let { MembershipPolicy.REGISTRATION_FEE_INR },
            membershipFeeInr = term?.let { MembershipPolicy.membershipFee(it) },
            feePaidOn = e.feePaidOn, declaredOn = form.declaration.date, declaredPlace = clean(form.declaration.place),
            signatureType = form.declaration.signatureType, documentsAttached = e.documentsAttached.distinct(),
            enrolledOn = ctx.enrolledOn, validUntil = schedule?.validUntil, renewalDueOn = schedule?.renewalDueOn,
            captureBundleId = ctx.captureBundleId, status = EnrollmentStatus.CAPTURED,
        )
    }

    /**
     * Rebuilds a form from drafts (canonical values: trade code as nature of work, E.164 phone, normalised ids).
     * Acknowledgement date and receiving official are not stored in the drafts and come back null.
     */
    fun toForm(m: FormXXVIIMapping): FormXXVII {
        val w = m.worker
        val n = m.nominees.firstOrNull()
        val e = m.enrollment
        return FormXXVII(
            header = FormHeader(e.applicationNo, e.registrationNo, w.rationCardNo, w.aadhaarRef, w.photoObjectKey, w.voterId),
            item1 = FormItem1Name(w.fullName, w.phone),
            item2 = FormItem2Caste(w.socialCategory),
            item3 = FormItem3Age(w.dob, w.ageDeclared),
            item4 = FormItem4Guardian(w.fatherOrHusband),
            item5Dependants = m.dependants.map { FormDependantRow(it.fullName, it.relation, it.ageAtCapture) },
            item6Nominee = n?.let { FormItem6Nominee(it.fullName, it.fatherOrHusband, it.age, it.relation, it.phone, it.guardianName, it.bankAccount, it.ifsc) } ?: FormItem6Nominee(),
            item7PermanentAddress = FormAddress(w.permanentAddress),
            item8PresentAddress = FormAddress(w.presentAddress, w.presentDistrict),
            item9Employer = FormItem9Employer(w.employerName, w.employerAddress),
            item10NatureOfWork = w.trade?.code,
            item11Bank = FormItem11Bank(w.bankAccount, w.bankName, w.bankBranch, w.bankVillageTown, w.ifsc),
            item12Insurance = FormItem12Insurance(w.hasJanashreeBima, w.hasAamAadmiBima, w.hasAarogyasri),
            item13Migrant = FormItem13Migrant(w.isMigrant, w.originVillageTown, w.originDistrict, w.originState, w.migrationNotesEn),
            declaration = FormDeclaration(w.workDurationValue, w.workDurationUnit, e.declaredPlace, e.declaredOn, e.signatureType),
            enclosures = FormEnclosures(e.membershipTerm, e.registrationFeeInr, e.membershipFeeInr, e.feePaidOn, e.documentsAttached),
            acknowledgement = FormAcknowledgement(e.acknowledgementNo),
            gender = w.gender?.code,
            preferredLanguage = w.preferredLanguage,
        )
    }

    private fun relationText(raw: String?): String =
        Relation.normalise(raw)?.code ?: TextNormalizer.lookupKey(raw.orEmpty()).ifEmpty { Relation.OTHER.code }

    private fun clean(text: String?): String? = text?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() }
}
