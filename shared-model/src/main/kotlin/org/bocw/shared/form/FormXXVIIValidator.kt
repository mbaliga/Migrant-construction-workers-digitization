package org.bocw.shared.form

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.Relation
import org.bocw.shared.enums.Trade
import org.bocw.shared.membership.MembershipPolicy
import org.bocw.shared.validation.AgeRules
import org.bocw.shared.validation.Aadhaar
import org.bocw.shared.validation.Ifsc
import org.bocw.shared.validation.NomineeRules
import org.bocw.shared.validation.Percent2
import org.bocw.shared.validation.Phone
import org.bocw.shared.validation.RationCard
import org.bocw.shared.validation.ValidationIssue
import org.bocw.shared.validation.ValidationIssue.Companion.error
import org.bocw.shared.validation.ValidationIssue.Companion.warning

/** Runs every Form XXVII rule. Field paths use the same keys as `ml-worker/templates/ts_form_xxvii.yaml`. */
object FormXXVIIValidator {
    /** Days of work that the declaration stands in for (the 90-day work certificate). */
    const val MIN_WORK_DAYS = 90
    private val ACCOUNT_NO = Regex("^[0-9]{6,20}$")

    /** [today] is the reference date for age and "in the future" checks (server/device clock). */
    fun validate(form: FormXXVII, today: LocalDate): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        val refDate = form.declaration.date?.takeIf { it <= today } ?: today

        // header
        form.header.aadhaarNo?.takeIf { it.isNotBlank() }?.let { issues += Aadhaar.validate(it, "worker.aadhaar_no").issues }
        form.header.rationCardNo?.takeIf { it.isNotBlank() }?.let { issues += RationCard.validate(it, "worker.ration_card_no").issues }

        // item 1
        if (form.item1.fullName.isNullOrBlank()) issues += error("worker.full_name", "name.required", "Name is required.")
        if (form.item1.phone.isNullOrBlank()) issues += warning("worker.phone", "phone.missing", "Phone number is missing; OTP login and receipt SMS will not work.")
        else issues += Phone.validate(form.item1.phone, "worker.phone").issues

        // item 2
        if (form.item2.category == null) issues += warning("worker.social_category", "social_category.missing", "Caste / community is not recorded.")

        // item 3
        issues += AgeRules.validateWorker(form.item3.dob, form.item3.age, refDate).issues

        // item 4
        if (form.item4.fatherOrHusbandName.isNullOrBlank()) issues += warning("worker.father_or_husband", "father_or_husband.missing", "Father's or husband's name is missing.")

        // item 5
        val dependantRelations = mutableListOf<Relation?>()
        form.item5Dependants.filterNot { it.isBlank }.forEachIndexed { i, d ->
            val f = "dependant[$i]"
            if (d.name.isNullOrBlank()) issues += error("$f.name", "name.required", "Dependant name is required.")
            if (d.age != null && d.age !in 0..AgeRules.MAX_PLAUSIBLE_AGE) issues += error("$f.age", "age.implausible", "Age is not plausible.")
            val rel = Relation.normalise(d.relationship)
            if (d.relationship.isNullOrBlank()) issues += error("$f.relation", "relation.required", "Relationship is required.")
            else if (rel == null) issues += warning("$f.relation", "relation.unrecognised", "Relationship is not one of the standard values.")
            dependantRelations += rel
        }

        // item 6
        val nominee = form.item6Nominee
        if (nominee.isBlank) {
            issues += warning("nominee[0].name", "nominee.missing", "No nominee recorded.")
        } else {
            if (nominee.fullName.isNullOrBlank()) issues += error("nominee[0].name", "name.required", "Nominee name is required.")
            if (nominee.age != null && nominee.age !in 0..AgeRules.MAX_PLAUSIBLE_AGE) issues += error("nominee[0].age", "age.implausible", "Age is not plausible.")
            val nomineeRel = Relation.normalise(nominee.relationship)
            if (nominee.relationship.isNullOrBlank()) issues += error("nominee[0].relation", "relation.required", "Nominee relationship is required.")
            else if (nomineeRel == null) issues += warning("nominee[0].relation", "relation.unrecognised", "Relationship is not one of the standard values.")
            nominee.phone?.takeIf { it.isNotBlank() }?.let { issues += Phone.validate(it, "nominee[0].phone").issues }
            nominee.ifsc?.takeIf { it.isNotBlank() }?.let { issues += Ifsc.validate(it, "nominee[0].ifsc").issues }
            issues += NomineeRules.validateGuardian(nominee.age, false, nominee.guardianName, "nominee[0]")
            issues += NomineeRules.spouseRule(dependantRelations, nomineeRel, "nominee[0].relation")
            // the paper form names one nominee, who therefore holds the full share
            issues += NomineeRules.validateShares(listOf(Percent2.FULL), "nominee")
        }

        // items 7-8
        if (form.item7PermanentAddress.text.isNullOrBlank()) issues += warning("worker.permanent_address", "address.missing", "Permanent address is missing.")
        if (form.item8PresentAddress.text.isNullOrBlank()) issues += warning("worker.present_address", "address.missing", "Present address is missing.")

        // item 10
        if (form.item10NatureOfWork.isNullOrBlank()) issues += warning("worker.trade", "trade.missing", "Nature of work is missing.")
        else if (Trade.match(form.item10NatureOfWork)?.recognised == false) issues += warning("worker.trade", "trade.unrecognised", "Nature of work was not recognised and is stored as 'other'.")

        // item 11
        form.item11Bank.accountNo?.takeIf { it.isNotBlank() }?.let { acc ->
            if (!ACCOUNT_NO.matches(acc.filter { c -> c != ' ' && c != '-' })) issues += warning("worker.bank_account", "bank_account.format", "Bank account number looks unusual; please check.")
        }
        form.item11Bank.ifsc?.takeIf { it.isNotBlank() }?.let { issues += Ifsc.validate(it, "worker.ifsc").issues }

        // item 13
        val m = form.item13Migrant
        if (m.isMigrant == true && m.state.isNullOrBlank() && m.villageOrTown.isNullOrBlank()) {
            issues += warning("worker.origin_state", "migrant.origin_missing", "Migrant worker without a place of origin.")
        }

        // declaration
        val d = form.declaration
        if (d.workDurationValue == null || d.workDurationUnit == null) {
            issues += warning("worker.work_duration_value", "work_duration.missing", "Work duration declaration is incomplete.")
        } else if (d.workDurationValue <= 0) {
            issues += error("worker.work_duration_value", "work_duration.invalid", "Work duration must be positive.")
        } else if (d.workDurationValue.toLong() * d.workDurationUnit.approxDays < MIN_WORK_DAYS) {
            issues += warning("worker.work_duration_value", "work_duration.below_90_days", "Declared work duration is under 90 days.")
        }
        if (d.place.isNullOrBlank()) issues += warning("enrollment.declared_place", "declaration.place_missing", "Declaration place is missing.")
        if (d.date == null) issues += warning("enrollment.declared_on", "declaration.date_missing", "Declaration date is missing.")
        else if (d.date > today) issues += error("enrollment.declared_on", "declaration.date_future", "Declaration date is in the future.")
        if (d.signatureType == null) issues += warning("enrollment.signature_type", "signature.missing", "Signature or thumb impression is not recorded.")

        // enclosures and fees
        issues += validateTermAndFees(form.enclosures)
        if (form.enclosures.documentsAttached.isEmpty()) issues += warning("enrollment.documents_attached", "documents.none", "No enclosures ticked.")
        if (form.enclosures.feePaidOn != null && form.enclosures.feePaidOn > today) issues += error("enrollment.fee_paid_on", "fees.paid_on_future", "Fee payment date is in the future.")
        return issues
    }

    fun validateTermAndFees(e: FormEnclosures): List<ValidationIssue> {
        val fromFees = if (e.registrationFeeInr != null || e.membershipFeeInr != null)
            MembershipPolicy.termForFees(e.registrationFeeInr, e.membershipFeeInr) else null
        val term = e.term ?: fromFees
        val feesGiven = e.registrationFeeInr != null || e.membershipFeeInr != null
        return when {
            term == null && feesGiven -> listOf(error("enrollment.membership_term", "fees.invalid_combination", "Fees must be 50 + 12 (1 year) or 50 + 60 (5 years)."))
            term == null -> listOf(error("enrollment.membership_term", "term.required", "Membership term (1 year or 5 years) is required."))
            else -> MembershipPolicy.validateFees(term, e.registrationFeeInr, e.membershipFeeInr).map {
                if (it.code == "fees.membership_mismatch" || it.code == "fees.registration") {
                    it.copy(code = "fees.invalid_combination", message = "Fees must be 50 + 12 (1 year) or 50 + 60 (5 years).")
                } else it
            }
        }
    }

    /** Term the form resolves to (explicit, or derived from the fee pair). */
    fun resolveTerm(e: FormEnclosures): MembershipTerm? =
        e.term ?: MembershipPolicy.termForFees(e.registrationFeeInr, e.membershipFeeInr)
}
