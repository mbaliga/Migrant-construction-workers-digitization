package org.bocw.platform.eligibility

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

enum class EligibilityState(val wire: String) { ACTIVE("active"), UNLOCKS_ON("unlocks_on"), NOT_ELIGIBLE("not_eligible"), CLAIMED("claimed") }

/**
 * How old a person is on a date. Either an exact birth date, or an age recorded on [ref] (the Form XXVII records ages, not birth
 * dates) rolled forward by whole elapsed years. "Age n on date d" always means `birth.plusYears(n) <= d`, so a 29 Feb birthday
 * counts from 28 Feb in a non-leap year, and [ageOn] / [dateReaching] agree with each other.
 */
class AgeInfo private constructor(private val birth: LocalDate?, private val ageAtRef: Int?, private val ref: LocalDate?, val exact: Boolean) {
    fun ageOn(d: LocalDate): Int? = when {
        birth != null -> if (d < birth) 0 else yearsBetween(birth, d)
        ageAtRef != null && ref != null -> ageAtRef + if (d < ref) 0 else yearsBetween(ref, d)
        else -> null
    }

    /** First date on which the person is [age] or older; null when unknown. */
    fun dateReaching(age: Int): LocalDate? = when {
        birth != null -> birth.plusYears(age.toLong())
        ageAtRef != null && ref != null -> ref.plusYears((age - ageAtRef).coerceAtLeast(0).toLong())
        else -> null
    }

    companion object {
        val UNKNOWN = AgeInfo(null, null, null, false)
        fun ofBirth(birth: LocalDate) = AgeInfo(birth, null, null, true)
        fun ofAgeAt(age: Int, ref: LocalDate) = AgeInfo(null, age, ref, false)

        /** Largest n with `from.plusYears(n) <= to` (to >= from). */
        fun yearsBetween(from: LocalDate, to: LocalDate): Int {
            var n = ChronoUnit.YEARS.between(from, to).toInt()
            while (from.plusYears(n + 1L) <= to) n++
            while (n > 0 && from.plusYears(n.toLong()) > to) n--
            return n
        }
    }
}

data class WorkerFacts(val id: UUID, val gender: String?, val status: String, val age: AgeInfo, val deceasedOn: LocalDate?,
    /** They withdrew their own "tell me what I can get" and have not said yes again: nothing is worked out for them until they do. */
    val paused: Boolean = false,
    /** The NGO's list says that the board approved their card, though nobody has written its date down here. */
    val listedCard: Boolean = false,
)
data class DependantFacts(val id: UUID, val relation: String, val gender: String?, val isStudent: Boolean?, val schoolClass: String?, val disability: Boolean?, val age: AgeInfo)
data class NomineeFacts(val id: UUID, val relation: String, val age: AgeInfo)
data class EnrollmentFacts(val id: UUID, val status: String, val enrolledOn: LocalDate?, val validUntil: LocalDate?, val renewalDueOn: LocalDate?)
data class SchemeFacts(val id: UUID, val code: String)
data class RuleFacts(
    val id: UUID, val schemeId: UUID, val waitingDays: Int, val minAge: Int?, val maxAge: Int?, val appliesTo: String,
    val conditions: Map<String, Any?>?, val effectiveFrom: LocalDate, val effectiveTo: LocalDate?,
)

data class EngineInput(
    val worker: WorkerFacts,
    val dependants: List<DependantFacts>,
    val nominees: List<NomineeFacts>,
    val enrollments: List<EnrollmentFacts>,
    val schemes: List<SchemeFacts>,
    val rules: List<RuleFacts>,
    /** Number of `paid` claims of this worker per scheme id. */
    val paidClaims: Map<UUID, Int>,
    val asOf: LocalDate,
)

/**
 * One check the engine made on the way to an outcome: the trace behind `GET .../schemes/{code}/explanation`. Values never appear:
 * [subject] is the local name of the ontology term the check is about (docs/ontology/bocw.ttl, e.g. `waitingDays`, `Enrollment`,
 * `EnrollmentStatus_lapsed`), [reasonCode] a SKOS concept of `bocw:ReasonCodeScheme` and [valueClass] one of
 * met | not_met | pending | future | unknown | not_applicable (the outcome step carries the engine state instead).
 */
data class EngineStep(val step: String, val subject: String, val reasonCode: String, val valueClass: String)

/** The outcome for one (worker, scheme). [unlocksOn] is null for a pending approval and for benefits that were active from day 0. */
data class SchemeOutcome(
    val schemeId: UUID, val schemeCode: String, val state: EligibilityState, val unlocksOn: LocalDate?, val reason: String, val reasonCode: String,
    val ruleId: UUID?, val renewalDueOn: LocalDate?, val validUntil: LocalDate?, val recheckOn: LocalDate?,
    /** The checks of the winning rule in evaluation order, ending with the `outcome` step (not stored; explanation endpoints only). */
    val steps: List<EngineStep> = emptyList(),
)

/**
 * Pure rule evaluator (no database, no clock: everything is in [EngineInput]). See docs/eligibility.md for the rules.
 *
 *  - A rule is in force on `asOf` when `effective_from <= asOf <= effective_to` (open end allowed): historical questions use the
 *    rules of that day.
 *  - Membership: an enrollment backs a date when it is `approved` (or has since `lapsed`) and `enrolled_on <= date <= valid_until`
 *    (decided by dates, not by the stored status, so "as of the accident date" works and a not-yet-marked lapse is still a lapse).
 *    Renewals within [RENEWAL_GRACE_DAYS] of the previous `valid_until` continue the same membership: waiting periods and
 *    membership years count from the first enrolment of the unbroken chain.
 *  - Waiting days count from that enrolment date: `unlocks_on = enrolled_on + waiting_days` (day 364 is still locked, day 365 active).
 *  - Several rules / people per scheme: the best outcome wins (active > claimed > unlocks_on (earliest) > not_eligible).
 */
class EligibilityEngine {
    companion object {
        const val RENEWAL_GRACE_DAYS = 30L
        private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
        fun fmt(d: LocalDate): String = DATE_FMT.format(d)

        /** 365 -> "1 year", 730 -> "2 years", otherwise "N days". */
        fun waitingLabel(days: Int): String = when {
            days % 365 == 0 -> (days / 365).let { if (it == 1) "1 year" else "$it years" }
            else -> "$days days"
        }

        private val NOT_ELIGIBLE_RANK = mapOf(
            "lapsed" to 9, "no_registration" to 8, "card_date_missing" to 8, "deceased" to 7, "age_exceeded" to 6, "age_unknown" to 5,
            "no_nominee" to 4, "details_missing" to 3, "no_dependant" to 3, "condition_not_met" to 2, "no_rule" to 1,
        )
    }

    private class Membership(val started: Boolean, val pending: Boolean, val valid: EnrollmentFacts?, val chainStart: LocalDate?, val lapsedOn: LocalDate?)

    private class RR(
        val state: EligibilityState, val unlocksOn: LocalDate?, val code: String, val reason: String, val rule: RuleFacts?, val recheck: List<LocalDate>,
        val steps: List<EngineStep> = emptyList(),
    )

    private class Ctx(val input: EngineInput, val asOf: LocalDate, val deceased: Boolean, val members: Membership)

    fun evaluate(input: EngineInput): List<SchemeOutcome> {
        val asOf = input.asOf
        val w = input.worker
        val deceased = w.status == "deceased" && (w.deceasedOn == null || w.deceasedOn <= asOf)
        val lapseDate = if (deceased && w.deceasedOn != null) w.deceasedOn else asOf
        val ctx = Ctx(input, asOf, deceased, membership(input.enrollments, asOf, lapseDate))
        if (w.paused && !deceased) return input.schemes.map {
            SchemeOutcome(it.id, it.code, EligibilityState.NOT_ELIGIBLE, null, "Stopped — the worker withdrew the consent to track benefits", "paused", null, null, null, null,
                listOf(EngineStep("subject", "Consent", "paused", "not_met"), outcomeStep(EligibilityState.NOT_ELIGIBLE, "paused")))
        }
        val rulesByScheme = input.rules.groupBy { it.schemeId }
        return input.schemes.map { scheme -> evaluateScheme(scheme, rulesByScheme[scheme.id].orEmpty(), ctx) }
    }

    // ------------------------------------------------------------------ membership

    private fun membership(all: List<EnrollmentFacts>, asOf: LocalDate, lapseDate: LocalDate): Membership {
        val backing = all.filter { (it.status == "approved" || it.status == "lapsed") && it.enrolledOn != null && it.validUntil != null && it.enrolledOn <= asOf }
            .sortedBy { it.enrolledOn }
        val pending = all.any { it.status == "captured" || it.status == "submitted" }
        if (backing.isEmpty()) return Membership(false, pending, null, null, null)
        val valid = backing.filter { it.enrolledOn!! <= lapseDate && lapseDate <= it.validUntil!! }.maxByOrNull { it.enrolledOn!! }
        val target = valid ?: backing.last()
        var start = target.enrolledOn!!
        for (e in backing.filter { it.enrolledOn!! < target.enrolledOn!! }.sortedByDescending { it.enrolledOn }) {
            if (e.validUntil!!.plusDays(RENEWAL_GRACE_DAYS + 1) >= start) start = e.enrolledOn!! else break
        }
        val lapsedOn = if (valid == null) backing.maxOf { it.validUntil!! }.plusDays(1) else null
        return Membership(true, pending, valid, start, lapsedOn)
    }

    // ------------------------------------------------------------------ scheme level

    private fun evaluateScheme(scheme: SchemeFacts, rules: List<RuleFacts>, ctx: Ctx): SchemeOutcome {
        val asOf = ctx.asOf
        val effective = rules.filter { it.effectiveFrom <= asOf && (it.effectiveTo == null || asOf <= it.effectiveTo) }
        val futureStarts = rules.mapNotNull { it.effectiveFrom.takeIf { d -> d > asOf } }
        val renewalDue = ctx.members.valid?.renewalDueOn
        val validUntil = ctx.members.valid?.validUntil
        if (effective.isEmpty()) {
            val reason = if (futureStarts.isNotEmpty()) "This benefit is not available yet" else "This benefit is not currently offered"
            val steps = listOf(EngineStep("rule_in_force", "SchemeRule", "no_rule", "not_met"), outcomeStep(EligibilityState.NOT_ELIGIBLE, "no_rule"))
            return SchemeOutcome(scheme.id, scheme.code, EligibilityState.NOT_ELIGIBLE, null, reason, "no_rule", null, renewalDue, validUntil, futureStarts.minOrNull(), steps)
        }
        val results = effective.flatMap { evaluateRule(it, ctx) }
        val best = results.sortedWith(
            compareByDescending<RR> { rank(it) }
                .thenBy { if (it.state == EligibilityState.UNLOCKS_ON) it.unlocksOn ?: LocalDate.MAX else LocalDate.MAX }
                .thenByDescending { if (it.state == EligibilityState.NOT_ELIGIBLE) NOT_ELIGIBLE_RANK[it.code] ?: 0 else 0 },
        ).first()
        val recheck = (results.flatMap { it.recheck } + futureStarts).filter { it > asOf }.minOrNull()
        return SchemeOutcome(scheme.id, scheme.code, best.state, best.unlocksOn, best.reason, best.code, best.rule?.id, renewalDue, validUntil, recheck,
            best.steps + outcomeStep(best.state, best.code))
    }

    private fun outcomeStep(state: EligibilityState, code: String) = EngineStep("outcome", "EligibilityState_" + state.wire, code, state.wire)

    private fun rank(r: RR) = when (r.state) {
        EligibilityState.ACTIVE -> 5
        EligibilityState.CLAIMED -> 4
        EligibilityState.UNLOCKS_ON -> 3
        EligibilityState.NOT_ELIGIBLE -> 1
    }

    // ------------------------------------------------------------------ rule level

    private fun evaluateRule(rule: RuleFacts, ctx: Ctx): List<RR> {
        val asOf = ctx.asOf
        val steps = mutableListOf(EngineStep("rule_in_force", "SchemeRule", "rule_in_force", "met"))
        val cond = RuleConditionsParser.parse(rule.conditions).let {
            if (it.errors.isEmpty()) it.conditions
            else return listOf(notEligible(rule, emptyList(), "condition_not_met", "Conditions for this benefit are not met", steps + EngineStep("condition", "ruleConditions", "condition_not_met", "not_met")))
        }
        val recheck = mutableListOf<LocalDate>()
        rule.effectiveTo?.plusDays(1)?.let { recheck += it }
        val m = ctx.members
        val needApproved = RuleConditions.APPROVED in cond.requires || rule.waitingDays > 0 || cond.minMembershipYears != null

        if (needApproved && !m.started) {
            return if (m.pending) listOf(RR(EligibilityState.UNLOCKS_ON, null, "pending_approval", "Unlocks after board approval of the registration", rule, recheck,
                steps + EngineStep("registration", "Enrollment", "pending_approval", "pending")))
            else if (ctx.input.worker.listedCard) listOf(notEligible(rule, recheck, "card_date_missing", "The list says that the board approved the card — write down the date on it",
                steps + EngineStep("registration", "Enrollment", "card_date_missing", "unknown")))
            else listOf(notEligible(rule, recheck, "no_registration", "No approved registration on record — complete registration first",
                steps + EngineStep("registration", "Enrollment", "no_registration", "not_met")))
        }
        steps += if (needApproved) EngineStep("registration", "Enrollment", "registration_approved", "met")
        else EngineStep("registration", "Enrollment", "registration_not_required", "not_applicable")
        if (RuleConditions.NOT_LAPSED in cond.requires && m.started) {
            // the date is over, and the new form is on its way: nobody is told to renew a second time
            if (m.valid == null && m.pending && !ctx.deceased) return listOf(RR(EligibilityState.UNLOCKS_ON, null, "pending_approval", "Unlocks after board approval of the renewal", rule, recheck,
                steps + EngineStep("registration_valid", "Enrollment", "pending_approval", "pending")))
            if (m.valid == null) return listOf(notEligible(rule, recheck, "lapsed", "Registration lapsed on ${fmt(m.lapsedOn!!)} — renew to restore",
                steps + EngineStep("registration_valid", "EnrollmentStatus_lapsed", "lapsed", "not_met")))
            steps += EngineStep("registration_valid", "EnrollmentStatus_approved", "registration_valid", "met")
            if (!ctx.deceased) recheck += m.valid.validUntil!!.plusDays(1)
        }

        // dates that must all have passed before the benefit is active
        val gates = mutableListOf<Pair<LocalDate, String>>() // date, label
        val start = m.chainStart
        if (start != null) {
            if (rule.waitingDays > 0) gates += start.plusDays(rule.waitingDays.toLong()) to "WAIT"
            cond.minMembershipYears?.let { gates += start.plusYears(it.toLong()) to "MEMBER" }
        }

        val w = ctx.input.worker
        return when (rule.appliesTo) {
            "worker" -> {
                if (ctx.deceased) return listOf(notEligible(rule, recheck, "deceased", "Not applicable — the worker is deceased", steps + EngineStep("subject", "Worker", "deceased", "not_met")))
                steps += EngineStep("subject", "Worker", "subject_found", "met")
                if (cond.gender != null && w.gender == null) return listOf(notEligible(rule, recheck, "details_missing", "Not known whether the worker is a man or a woman — add it to the record",
                    steps + EngineStep("condition_gender", "gender", "details_missing", "unknown")))
                if (cond.gender != null && w.gender != cond.gender) return listOf(notEligible(rule, recheck, "condition_not_met", "This benefit is for ${cond.gender} beneficiaries only",
                    steps + EngineStep("condition_gender", "gender", "condition_not_met", "not_met")))
                if (cond.gender != null) steps += EngineStep("condition_gender", "gender", "condition_met", "met")
                if (cond.unmarried == true && (ctx.input.dependants.map { it.relation } + ctx.input.nominees.map { it.relation }).any { it.lowercase() == "spouse" }) return listOf(
                    notEligible(rule, recheck, "condition_not_met", "This benefit is for a worker who is not married yet", steps + EngineStep("condition_relation", "relation", "condition_not_met", "not_met")))
                listOf(subjectResult(rule, cond, ctx, w.age, gates, recheck, steps))
            }
            "dependant" -> {
                val candidates = ctx.input.dependants.filter { dependantMatches(it, cond) }
                // nobody written down, or somebody with a gap in their details: that is not a "no", so nobody is told that it isn't for them
                val unknown = candidates.isEmpty() && (ctx.input.dependants.isEmpty() || ctx.input.dependants.any { mightMatch(it, cond, rule, asOf) })
                val condClass = if (candidates.isNotEmpty()) "met" else if (unknown) "unknown" else "not_met"
                val condSteps = conditionSteps(cond, condClass)
                if (unknown) return listOf(notEligible(rule, recheck, "details_missing", "The family is not fully on record — add the family member and the missing details",
                    steps + EngineStep("subject", "Dependant", "details_missing", "unknown") + condSteps))
                if (candidates.isEmpty()) return listOf(notEligible(rule, recheck, "no_dependant", "No dependant on record meets the conditions for this benefit",
                    steps + EngineStep("subject", "Dependant", "no_dependant", "not_met") + condSteps))
                val base = steps + EngineStep("subject", "Dependant", "subject_found", "met") + condSteps
                candidates.map { subjectResult(rule, cond, ctx, it.age, gates, recheck.toMutableList(), base) }
            }
            "nominee" -> {
                val candidates = ctx.input.nominees.filter { cond.relations.isEmpty() || it.relation.lowercase() in cond.relations }
                if (cond.gender != null || cond.isStudent != null || cond.schoolClass != null || cond.disability != null) {
                    return listOf(notEligible(rule, recheck, "condition_not_met", "Conditions for this benefit are not met", steps + EngineStep("condition", "ruleConditions", "condition_not_met", "not_met")))
                }
                val condClass = if (candidates.isNotEmpty()) "met" else if (ctx.input.nominees.isEmpty()) "unknown" else "not_met"
                val condSteps = conditionSteps(cond, condClass)
                if (candidates.isEmpty()) return listOf(notEligible(rule, recheck, "no_nominee", "No nominee on record — add a nominee to activate this benefit",
                    steps + EngineStep("subject", "Nominee", "no_nominee", "not_met") + condSteps))
                val base = steps + EngineStep("subject", "Nominee", "subject_found", "met") + condSteps
                candidates.map { subjectResult(rule, cond, ctx, it.age, gates, recheck.toMutableList(), base) }
            }
            else -> listOf(notEligible(rule, recheck, "condition_not_met", "Conditions for this benefit are not met", steps + EngineStep("condition", "ruleConditions", "condition_not_met", "not_met")))
        }
    }

    /** One step per condition of a dependant / nominee rule; [valueClass] says whether anybody on record satisfies all of them together. */
    private fun conditionSteps(c: RuleConditions, valueClass: String): List<EngineStep> {
        val code = if (valueClass == "met") "condition_met" else "condition_not_met"
        return listOfNotNull(
            c.gender?.let { EngineStep("condition_gender", "gender", code, valueClass) },
            c.relations.takeIf { it.isNotEmpty() }?.let { EngineStep("condition_relation", "relation", code, valueClass) },
            c.isStudent?.let { EngineStep("condition_is_student", "isStudent", code, valueClass) },
            c.schoolClass?.let { EngineStep("condition_school_class", "schoolClass", code, valueClass) },
            c.disability?.let { EngineStep("condition_disability", "disability", code, valueClass) },
        )
    }

    /** Whether [d] could fit once the empty fields are filled in. */
    private fun mightMatch(d: DependantFacts, c: RuleConditions, rule: RuleFacts, asOf: LocalDate): Boolean {
        if (d.gender != null && d.isStudent != null && d.schoolClass != null && d.disability != null) return false
        if (rule.maxAge != null && (d.age.ageOn(asOf) ?: 0) > rule.maxAge) return false
        return dependantMatches(
            d.copy(gender = d.gender ?: c.gender, isStudent = d.isStudent ?: c.isStudent, disability = d.disability ?: c.disability, schoolClass = d.schoolClass ?: c.schoolClass?.let { it.min ?: it.max }?.toString()), c,
        )
    }

    private fun dependantMatches(d: DependantFacts, c: RuleConditions): Boolean {
        if (c.relations.isNotEmpty() && d.relation.lowercase() !in c.relations) return false
        if (c.gender != null && d.gender != c.gender) return false
        if (c.isStudent != null && (d.isStudent ?: false) != c.isStudent) return false
        if (c.disability != null && (d.disability ?: false) != c.disability) return false
        if (c.schoolClass != null) {
            val n = d.schoolClass?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() } ?: return false
            if (!c.schoolClass.contains(n)) return false
        }
        return true
    }

    private fun subjectResult(
        rule: RuleFacts, cond: RuleConditions, ctx: Ctx, age: AgeInfo, baseGates: List<Pair<LocalDate, String>>, recheck: MutableList<LocalDate>, baseSteps: List<EngineStep>,
    ): RR {
        val asOf = ctx.asOf
        val gates = baseGates.toMutableList()
        val steps = baseSteps.toMutableList()
        val ageProp = if (rule.minAge != null) "minAge" else "maxAge"
        if (rule.minAge != null || rule.maxAge != null) {
            val a = age.ageOn(asOf) ?: return notEligible(rule, recheck, "age_unknown", "Age is not on record — add the date of birth or age", steps + EngineStep("age_limit", ageProp, "age_unknown", "unknown"))
            if (rule.maxAge != null) {
                if (a > rule.maxAge) return notEligible(rule, recheck, "age_exceeded", "Age limit of ${rule.maxAge} years exceeded", steps + EngineStep("age_limit", "maxAge", "age_exceeded", "not_met"))
                age.dateReaching(rule.maxAge + 1)?.let { if (it > asOf) recheck += it }
            }
            if (rule.minAge == null) steps += EngineStep("age_limit", "maxAge", "age_within_limit", "met")
            if (rule.minAge != null) {
                val reach = age.dateReaching(rule.minAge)
                // an age known only from the form is not a real "unlock" once reached; an exact birth date is
                if (reach != null && (reach > asOf || age.exact)) gates += reach to "AGE"
            }
        }
        if (rule.minAge != null && gates.none { it.second == "AGE" }) steps += EngineStep("age_limit", "minAge", "age_within_limit", "met")
        for ((date, kind) in gates) {
            val future = date > asOf
            steps += when (kind) {
                "WAIT" -> EngineStep("waiting_period", "waitingDays", if (future) "unlock_wait" else "waiting_complete", if (future) "future" else "met")
                "MEMBER" -> EngineStep("membership_years", "enrolledOn", if (future) "unlock_member" else "membership_complete", if (future) "future" else "met")
                else -> EngineStep("age_limit", "minAge", if (future) "unlock_age" else "age_within_limit", if (future) "future" else "met")
            }
        }
        val binding = gates.maxWithOrNull(compareBy<Pair<LocalDate, String>> { it.first }.thenByDescending { listOf("WAIT", "MEMBER", "AGE").indexOf(it.second) })
        if (binding != null && binding.first > asOf) {
            val why = when (binding.second) {
                "WAIT" -> "${waitingLabel(rule.waitingDays)} after enrollment"
                "MEMBER" -> "${cond.minMembershipYears} years of membership completed"
                else -> "at age ${rule.minAge}"
            }
            return RR(EligibilityState.UNLOCKS_ON, binding.first, "unlock_" + binding.second.lowercase(), "Unlocks ${fmt(binding.first)} — $why", rule, recheck + binding.first, steps)
        }
        // several nominees share what one would get, and each claims their own part
        val max = cond.maxClaimsPerWorker?.let { if (rule.appliesTo == "nominee") it * ctx.input.nominees.size else it }
        val paid = ctx.input.paidClaims[rule.schemeId] ?: 0
        if (max != null && paid >= max) {
            return RR(EligibilityState.CLAIMED, null, "claimed", "Already claimed — the limit of $max ${if (max == 1) "claim" else "claims"} has been reached", rule, recheck,
                steps + EngineStep("claim_limit", "Claim", "claimed", "not_met"))
        }
        if (max != null) steps += EngineStep("claim_limit", "Claim", "claims_within_limit", "met")
        val unlockedOn = binding?.first
        val reason = when {
            ctx.deceased && rule.appliesTo == "nominee" -> "Worker deceased — the nominee can claim"
            unlockedOn == null && rule.waitingDays == 0 && (RuleConditions.APPROVED in cond.requires) -> "Active from the day of enrollment"
            unlockedOn == null -> "Active now"
            else -> "Active since ${fmt(unlockedOn)}"
        }
        return RR(EligibilityState.ACTIVE, unlockedOn, if (unlockedOn == null) "active" else "active_unlocked", reason, rule, recheck, steps)
    }

    private fun notEligible(rule: RuleFacts, recheck: List<LocalDate>, code: String, reason: String, steps: List<EngineStep>) =
        RR(EligibilityState.NOT_ELIGIBLE, null, code, reason, rule, recheck, steps)
}
