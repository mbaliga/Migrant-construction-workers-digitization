package org.bocw.platform.eligibility

import java.time.LocalDate
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Pure engine tests: no database, no clock. All people are synthetic. */
class EligibilityEngineTest {
    private val engine = EligibilityEngine()
    private val worker = UUID.randomUUID()
    private val scheme = SchemeFacts(UUID.randomUUID(), "S")
    private fun d(s: String) = LocalDate.parse(s)

    private fun rule(
        waiting: Int = 365, minAge: Int? = null, maxAge: Int? = null, applies: String = "worker", cond: Map<String, Any?>? = null,
        from: String = "2020-01-01", to: String? = null, id: UUID = UUID.randomUUID(),
    ) = RuleFacts(id, scheme.id, waiting, minAge, maxAge, applies, cond, d(from), to?.let(::d))

    private fun enr(on: String?, term: Long = 1, status: String = "approved", until: String? = null): EnrollmentFacts {
        val e = on?.let(::d)
        val vu = until?.let(::d) ?: e?.plusYears(term)
        return EnrollmentFacts(UUID.randomUUID(), status, e, vu, vu?.minusDays(30))
    }

    private fun input(
        asOf: String, rules: List<RuleFacts>, enrollments: List<EnrollmentFacts> = listOf(enr("2026-03-14")), gender: String? = "male", age: AgeInfo = AgeInfo.ofBirth(d("1990-01-01")),
        status: String = "active", deceasedOn: String? = null, dependants: List<DependantFacts> = emptyList(), nominees: List<NomineeFacts> = emptyList(), paid: Int = 0,
    ) = EngineInput(WorkerFacts(worker, gender, status, age, deceasedOn?.let(::d)), dependants, nominees, enrollments, listOf(scheme), rules, if (paid > 0) mapOf(scheme.id to paid) else emptyMap(), d(asOf))

    private fun one(i: EngineInput): SchemeOutcome = engine.evaluate(i).single()

    private fun child(age: Int, on: String = "2026-03-01", student: Boolean? = true, cls: String? = "5", relation: String = "son", gender: String? = "male", dob: String? = null) =
        DependantFacts(UUID.randomUUID(), relation, gender, student, cls, false, dob?.let { AgeInfo.ofBirth(d(it)) } ?: AgeInfo.ofAgeAt(age, d(on)))

    // ---------------------------------------------------------------- waiting period boundaries

    @Test fun `day 364 is locked and unlocks on day 365`() {
        val r = listOf(rule())
        val o364 = one(input("2027-03-13", r)) // enrolled 2026-03-14: 364 days later
        assertEquals(EligibilityState.UNLOCKS_ON, o364.state)
        assertEquals(d("2027-03-14"), o364.unlocksOn)
        assertEquals("Unlocks 14 Mar 2027 — 1 year after enrollment", o364.reason)
        assertEquals(d("2027-03-14"), o364.recheckOn)
    }

    @Test fun `day 365 and 366 are active`() {
        val r = listOf(rule())
        val o365 = one(input("2027-03-14", r))
        assertEquals(EligibilityState.ACTIVE, o365.state)
        assertEquals(d("2027-03-14"), o365.unlocksOn)
        assertEquals("Active since 14 Mar 2027", o365.reason)
        assertEquals(EligibilityState.ACTIVE, one(input("2027-03-15", r, listOf(enr("2026-03-14", term = 5)))).state)
    }

    @Test fun `leap year waiting counts days not calendar years`() {
        // 2023-03-01 + 365 days = 2024-02-29 (leap day exists)
        val e = listOf(enr("2023-03-01"))
        assertEquals(d("2024-02-29"), one(input("2024-02-01", listOf(rule()), e)).unlocksOn)
        assertEquals(EligibilityState.UNLOCKS_ON, one(input("2024-02-28", listOf(rule()), e)).state)
        assertEquals(EligibilityState.ACTIVE, one(input("2024-02-29", listOf(rule()), e)).state)
        // enrolled on the leap day itself: + 365 days = 2025-02-28
        val e2 = listOf(enr("2024-02-29"))
        assertEquals(d("2025-02-28"), one(input("2024-12-01", listOf(rule()), e2)).unlocksOn)
        // enrolled 2024-01-01 (leap year has 366 days): + 365 = 2024-12-31
        assertEquals(d("2024-12-31"), one(input("2024-06-01", listOf(rule()), listOf(enr("2024-01-01"))), ).unlocksOn)
    }

    @Test fun `waiting labels`() {
        assertEquals("Unlocks 13 Mar 2028 — 2 years after enrollment", one(input("2026-04-01", listOf(rule(waiting = 730)))).reason)
        assertEquals("Unlocks 13 Jun 2026 — 91 days after enrollment", one(input("2026-04-01", listOf(rule(waiting = 91)))).reason)
    }

    @Test fun `death benefit is active on day 0 for the nominee`() {
        val c = mapOf<String, Any?>("requires" to listOf("approved", "not_lapsed"))
        val nominee = NomineeFacts(UUID.randomUUID(), "spouse", AgeInfo.ofAgeAt(32, d("2026-03-14")))
        val o = one(input("2026-03-14", listOf(rule(waiting = 0, applies = "nominee", cond = c)), nominees = listOf(nominee)))
        assertEquals(EligibilityState.ACTIVE, o.state)
        assertEquals("Active from the day of enrollment", o.reason)
        assertNull(o.unlocksOn)
        assertFalse(o.reason.contains("spouse"), "no personal data in the reason")
    }

    @Test fun `nominee benefit without nominee is not eligible with a hint`() {
        val o = one(input("2026-03-14", listOf(rule(waiting = 0, applies = "nominee"))))
        assertEquals(EligibilityState.NOT_ELIGIBLE, o.state)
        assertEquals("no_nominee", o.reasonCode)
    }

    // ---------------------------------------------------------------- registration states

    @Test fun `not approved yet is pending after board approval`() {
        val o = one(input("2026-03-14", listOf(rule()), listOf(enr(null, status = "submitted"))))
        assertEquals(EligibilityState.UNLOCKS_ON, o.state)
        assertNull(o.unlocksOn)
        assertEquals("Unlocks after board approval of the registration", o.reason)
        assertEquals("pending_approval", o.reasonCode)
        assertEquals("pending_approval", one(input("2026-03-14", listOf(rule(waiting = 0, applies = "nominee")), listOf(enr(null, status = "captured")))).reasonCode)
    }

    @Test fun `no or rejected registration is not eligible`() {
        assertEquals("no_registration", one(input("2026-03-14", listOf(rule()), emptyList())).reasonCode)
        assertEquals("no_registration", one(input("2026-03-14", listOf(rule()), listOf(enr(null, status = "rejected")))).reasonCode)
    }

    @Test fun `lapsed registration is not eligible with a renewal reason including the death benefit`() {
        val nominee = NomineeFacts(UUID.randomUUID(), "spouse", AgeInfo.ofAgeAt(30, d("2025-01-01")))
        val death = rule(waiting = 0, applies = "nominee")
        // 1 year term from 2026-03-14 is valid through 2027-03-14; 2027-03-15 is lapsed
        assertEquals(EligibilityState.ACTIVE, one(input("2027-03-14", listOf(death), nominees = listOf(nominee))).state)
        val lapsed = one(input("2027-03-15", listOf(death), nominees = listOf(nominee)))
        assertEquals(EligibilityState.NOT_ELIGIBLE, lapsed.state)
        assertEquals("Registration lapsed on 15 Mar 2027 — renew to restore", lapsed.reason)
        assertEquals("lapsed", lapsed.reasonCode)
        assertEquals(EligibilityState.NOT_ELIGIBLE, one(input("2027-03-15", listOf(rule()))).state)
        // the new form is with the board: they are not told to renew again. For somebody who has died it changes nothing
        val waiting = one(input("2027-03-15", listOf(rule()), listOf(enr("2026-03-14"), enr(null, status = "submitted"))))
        assertEquals(EligibilityState.UNLOCKS_ON, waiting.state); assertEquals("pending_approval", waiting.reasonCode); assertEquals(null, waiting.unlocksOn)
        assertEquals("lapsed", one(input("2028-01-01", listOf(death), listOf(enr("2026-03-14"), enr(null, status = "submitted")), nominees = listOf(nominee), status = "deceased", deceasedOn = "2027-09-01")).reasonCode)
    }

    @Test fun `active death benefit rechecks the day after the registration ends`() {
        val nominee = NomineeFacts(UUID.randomUUID(), "spouse", AgeInfo.ofAgeAt(30, d("2025-01-01")))
        val o = one(input("2026-06-01", listOf(rule(waiting = 0, applies = "nominee")), nominees = listOf(nominee)))
        assertEquals(d("2027-03-15"), o.recheckOn)
        assertEquals(d("2027-03-14"), o.validUntil)
        assertEquals(d("2027-02-12"), o.renewalDueOn)
    }

    @Test fun `renewal within the grace period keeps the waiting period running`() {
        val first = enr("2025-03-14") // valid until 2026-03-14
        val renewed = enr("2026-03-20") // 6 days after lapse: same membership
        val o = one(input("2026-03-25", listOf(rule()), listOf(first, renewed)))
        assertEquals(EligibilityState.ACTIVE, o.state)
        assertEquals(d("2026-03-14"), o.unlocksOn)
        // a gap longer than the grace period restarts the clock
        val late = enr("2026-06-01")
        val o2 = one(input("2026-06-10", listOf(rule()), listOf(first, late)))
        assertEquals(EligibilityState.UNLOCKS_ON, o2.state)
        assertEquals(d("2027-06-01"), o2.unlocksOn)
    }

    @Test fun `requires without not_lapsed ignores a lapse`() {
        val r = rule(waiting = 0, cond = mapOf("requires" to listOf("approved")))
        assertEquals(EligibilityState.ACTIVE, one(input("2030-01-01", listOf(r))).state)
    }

    // ---------------------------------------------------------------- age limits

    @Test fun `age limits are inclusive for dependants`() {
        val r = listOf(rule(waiting = 0, minAge = 5, maxAge = 18, applies = "dependant", cond = mapOf("relation" to listOf("son", "daughter"))))
        fun at(dob: String, asOf: String = "2026-06-01") = one(input(asOf, r, dependants = listOf(child(0, dob = dob))))
        assertEquals(EligibilityState.ACTIVE, at("2021-06-01").state, "exactly 5")
        assertEquals(EligibilityState.UNLOCKS_ON, at("2021-06-02").state, "one day short of 5")
        assertEquals(d("2026-06-02"), at("2021-06-02").unlocksOn)
        assertEquals("Unlocks 2 Jun 2026 — at age 5", at("2021-06-02").reason)
        assertEquals(EligibilityState.ACTIVE, at("2007-06-02").state, "18 years and 364 days: still 18")
        assertEquals(EligibilityState.NOT_ELIGIBLE, at("2007-06-01").state, "exactly 19: over the limit")
        assertEquals("age_exceeded", at("2007-06-01").reasonCode)
        // the day the child turns 19 the outcome flips: recheck is that day
        assertEquals(d("2026-06-02"), at("2007-06-02").recheckOn)
    }

    @Test fun `age recorded on the form rolls forward from the capture date`() {
        val r = listOf(rule(waiting = 0, minAge = 5, applies = "dependant"))
        val kid = child(age = 3, on = "2026-03-01")
        val five = listOf(enr("2026-03-14", term = 5))
        assertEquals(d("2028-03-01"), one(input("2026-06-01", r, five, dependants = listOf(kid))).unlocksOn)
        assertEquals(EligibilityState.UNLOCKS_ON, one(input("2028-02-29", r, five, dependants = listOf(kid))).state)
        assertEquals(EligibilityState.ACTIVE, one(input("2028-03-01", r, five, dependants = listOf(kid))).state)
        // already old enough on the form: active at once, and not presented as a fresh "unlock"
        val older = child(age = 9, on = "2026-03-01")
        val o = one(input("2026-06-01", r, dependants = listOf(older)))
        assertEquals(EligibilityState.ACTIVE, o.state); assertNull(o.unlocksOn)
    }

    @Test fun `missing age with an age rule is not eligible`() {
        val kid = DependantFacts(UUID.randomUUID(), "son", "male", true, "3", false, AgeInfo.UNKNOWN)
        assertEquals("age_unknown", one(input("2026-06-01", listOf(rule(waiting = 0, minAge = 5, applies = "dependant")), dependants = listOf(kid))).reasonCode)
    }

    @Test fun `leap day birthday counts from 28 Feb in a common year`() {
        val a = AgeInfo.ofBirth(d("2004-02-29"))
        assertEquals(17, a.ageOn(d("2022-02-27")))
        assertEquals(18, a.ageOn(d("2022-02-28")))
        assertEquals(d("2022-02-28"), a.dateReaching(18))
        assertEquals(20, a.ageOn(d("2024-02-29")))
        assertEquals(19, a.ageOn(d("2024-02-28")))
    }

    // ---------------------------------------------------------------- conditions

    @Test fun `a benefit for women asks when nobody wrote down whether the worker is a woman`() {
        val r = listOf(rule(365, null, null, "worker", mapOf("gender" to "female")))
        val e = listOf(enr("2025-01-01", term = 5))
        assertEquals("details_missing", one(input("2026-06-01", r, e, gender = null)).reasonCode)
        assertEquals("condition_not_met", one(input("2026-06-01", r, e, gender = "male")).reasonCode)
        assertEquals(EligibilityState.ACTIVE, one(input("2026-06-01", r, e, gender = "female")).state)
    }

    @Test fun `nothing is worked out for a worker who stopped it, but the family of one who died still gets its answer`() {
        val r = listOf(rule(0, applies = "nominee", cond = mapOf("requires" to listOf("approved"))))
        val nominee = listOf(NomineeFacts(UUID.randomUUID(), "spouse", AgeInfo.UNKNOWN))
        fun o(status: String, died: String?, paused: Boolean) = input("2026-06-01", r, status = status, deceasedOn = died, nominees = nominee).let { one(it.copy(worker = it.worker.copy(paused = paused))) }
        assertEquals(EligibilityState.ACTIVE, o("active", null, false).state)
        val off = o("active", null, true)
        assertEquals(EligibilityState.NOT_ELIGIBLE, off.state); assertEquals("paused", off.reasonCode)
        assertNull(off.renewalDueOn); assertNull(off.validUntil); assertNull(off.unlocksOn); assertNull(off.recheckOn)
        assertEquals(EligibilityState.ACTIVE, o("deceased", "2026-05-20", true).state)
    }

    @Test fun `scholarship needs a student in the class range`() {
        val c = mapOf<String, Any?>("is_student" to true, "school_class" to mapOf("min" to 1, "max" to 12), "relation" to listOf("son", "daughter"))
        val r = listOf(rule(365, 5, 21, "dependant", c))
        val enrolled = listOf(enr("2025-01-01", term = 5))
        fun o(vararg k: DependantFacts) = one(input("2026-06-01", r, enrolled, dependants = k.toList()))
        assertEquals(EligibilityState.ACTIVE, o(child(8, cls = "1")).state)
        assertEquals(EligibilityState.ACTIVE, o(child(16, cls = "12")).state)
        assertEquals("no_dependant", o(child(16, cls = "13")).reasonCode)
        assertEquals("no_dependant", o(child(8, cls = "0")).reasonCode)
        assertEquals("no_dependant", o(child(8, student = false)).reasonCode)
        assertEquals("details_missing", o(child(8, student = null)).reasonCode, "an empty field is not a no")
        assertEquals("details_missing", o(child(8, cls = null)).reasonCode)
        assertEquals("no_dependant", o(child(30, student = null)).reasonCode, "too old whatever the empty field says")
        assertEquals("no_dependant", o(child(8, relation = "mother")).reasonCode)
        assertEquals("details_missing", o().reasonCode, "nobody has asked about the family yet")
        assertEquals(EligibilityState.ACTIVE, o(child(8, cls = "Class 7")).state, "digits are read from free text")
        // the best child wins
        assertEquals(EligibilityState.ACTIVE, o(child(8, student = false), child(9, cls = "4")).state)
    }

    @Test fun `scholarship waiting period still applies`() {
        val c = mapOf<String, Any?>("is_student" to true)
        val o = one(input("2026-06-01", listOf(rule(365, 5, 21, "dependant", c)), dependants = listOf(child(8))))
        assertEquals(EligibilityState.UNLOCKS_ON, o.state)
        assertEquals(d("2027-03-14"), o.unlocksOn)
    }

    @Test fun `maternity applies to a woman worker or to the spouse`() {
        val workerRule = rule(365, 18, 45, "worker", mapOf("gender" to "female", "max_claims_per_worker" to 2))
        val spouseRule = rule(365, 18, 45, "dependant", mapOf("relation" to listOf("spouse"), "gender" to "female", "max_claims_per_worker" to 2))
        val rules = listOf(workerRule, spouseRule)
        val enrolled = listOf(enr("2025-01-01", term = 5))
        val wife = child(0, relation = "spouse", gender = "female", student = null, cls = null, dob = "1996-05-05")
        assertEquals(EligibilityState.ACTIVE, one(input("2026-06-01", rules, enrolled, gender = "female")).state)
        assertEquals(EligibilityState.ACTIVE, one(input("2026-06-01", rules, enrolled, gender = "male", dependants = listOf(wife))).state)
        assertEquals(EligibilityState.NOT_ELIGIBLE, one(input("2026-06-01", rules, enrolled, gender = "male")).state)
        // first two deliveries only: two paid claims -> claimed
        assertEquals(EligibilityState.ACTIVE, one(input("2026-06-01", rules, enrolled, gender = "female", paid = 1)).state)
        val claimed = one(input("2026-06-01", rules, enrolled, gender = "female", paid = 2))
        assertEquals(EligibilityState.CLAIMED, claimed.state)
        assertEquals("Already claimed — the limit of 2 claims has been reached", claimed.reason)
        // a 46 year old woman is over the limit
        assertEquals("age_exceeded", one(input("2026-06-01", listOf(workerRule), enrolled, gender = "female", age = AgeInfo.ofBirth(d("1980-01-01")))).reasonCode)
    }

    @Test fun `pension needs age 60 and the years of membership - the later date binds`() {
        val r = listOf(rule(0, 60, null, "worker", mapOf("min_membership_years" to 5)))
        val enrolled = listOf(enr("2024-01-01", term = 5), enr("2029-01-01", term = 5))
        // membership: 2024-01-01 .. 2029-01-01 (+ renewal on the day) is one chain; 5 years complete on 2029-01-01; age 60 on 2030-07-01
        val old = AgeInfo.ofBirth(d("1970-07-01"))
        val locked = one(input("2026-06-01", r, enrolled, age = old))
        assertEquals(EligibilityState.UNLOCKS_ON, locked.state)
        assertEquals(d("2030-07-01"), locked.unlocksOn)
        assertEquals("Unlocks 1 Jul 2030 — at age 60", locked.reason)
        // already 62 but only 2 years of membership: membership binds
        val sixtyTwo = one(input("2026-06-01", r, listOf(enr("2024-06-01", term = 5)), age = AgeInfo.ofBirth(d("1964-01-01"))))
        assertEquals(d("2029-06-01"), sixtyTwo.unlocksOn)
        assertEquals("Unlocks 1 Jun 2029 — 5 years of membership completed", sixtyTwo.reason)
        assertEquals(EligibilityState.ACTIVE, one(input("2029-06-01", r, listOf(enr("2024-06-01", term = 5)), age = AgeInfo.ofBirth(d("1964-01-01")))).state)
    }

    @Test fun `deceased worker`() {
        val nominee = NomineeFacts(UUID.randomUUID(), "spouse", AgeInfo.ofAgeAt(30, d("2025-01-01")))
        val death = rule(waiting = 0, applies = "nominee")
        val pension = rule(0, 60, null, "worker")
        // died on 2026-09-01 while registered: the nominee can claim even after the registration would have ended
        val o = one(input("2028-01-01", listOf(death), nominees = listOf(nominee), status = "deceased", deceasedOn = "2026-09-01"))
        assertEquals(EligibilityState.ACTIVE, o.state)
        assertEquals("Worker deceased — the nominee can claim", o.reason)
        assertEquals("deceased", one(input("2028-01-01", listOf(pension), status = "deceased", deceasedOn = "2026-09-01")).reasonCode)
        // died after the registration lapsed: no death benefit
        assertEquals("lapsed", one(input("2028-01-01", listOf(death), nominees = listOf(nominee), status = "deceased", deceasedOn = "2027-09-01")).reasonCode)
        // asked about a date before the death: the worker was alive
        assertEquals("Active from the day of enrollment", one(input("2026-08-01", listOf(death), nominees = listOf(nominee), status = "deceased", deceasedOn = "2026-09-01")).reason)
    }

    // ---------------------------------------------------------------- effective dates

    @Test fun `rule windows are inclusive and selected by the as-of date`() {
        val old = rule(waiting = 365, from = "2020-01-01", to = "2026-12-31", id = UUID.randomUUID())
        val new = rule(waiting = 180, from = "2027-01-01", id = UUID.randomUUID())
        val enrolled = listOf(enr("2026-03-14", term = 5))
        // old rule on 2026-12-31 (last day): 365 days not yet passed
        val a = one(input("2026-12-31", listOf(old, new), enrolled))
        assertEquals(EligibilityState.UNLOCKS_ON, a.state); assertEquals(old.id, null.let { a.ruleId }); assertEquals(d("2027-03-14"), a.unlocksOn)
        // first day of the new rule: 180 days passed since 2026-03-14 -> active
        val b = one(input("2027-01-01", listOf(old, new), enrolled))
        assertEquals(EligibilityState.ACTIVE, b.state)
        assertEquals(new.id, b.ruleId)
        // before the old rule existed / after every rule ended
        assertEquals("no_rule", one(input("2019-12-31", listOf(old), listOf(enr("2019-01-01")))).reasonCode)
        val ended = one(input("2027-01-01", listOf(old), enrolled))
        assertEquals("no_rule", ended.reasonCode)
        assertEquals("This benefit is not currently offered", ended.reason)
        // the rule that ends tomorrow asks for a recheck the day after its last day
        assertEquals(d("2027-01-01"), one(input("2026-12-30", listOf(old), enrolled)).recheckOn)
        // a rule that starts later asks for a recheck at its start
        val future = rule(from = "2030-01-01")
        val f = one(input("2026-12-30", listOf(future), enrolled))
        assertEquals("This benefit is not available yet", f.reason); assertEquals(d("2030-01-01"), f.recheckOn)
    }

    @Test fun `historical as-of ignores an approval that came later`() {
        val e = listOf(enr("2026-03-14"))
        assertEquals("no_registration", one(input("2026-03-13", listOf(rule()), e)).reasonCode)
        assertEquals(EligibilityState.UNLOCKS_ON, one(input("2026-03-14", listOf(rule()), e)).state)
    }

    @Test fun `a lapsed status does not hide that the registration was valid on the accident date`() {
        val e = listOf(enr("2025-01-01", status = "lapsed")) // valid until 2026-01-01, since marked lapsed
        val death = listOf(rule(waiting = 0, applies = "nominee"))
        val nominee = listOf(NomineeFacts(UUID.randomUUID(), "spouse", AgeInfo.ofAgeAt(30, d("2025-01-01"))))
        assertEquals(EligibilityState.ACTIVE, one(input("2025-12-31", death, e, nominees = nominee)).state)
        assertEquals("lapsed", one(input("2026-01-02", death, e, nominees = nominee)).reasonCode)
    }

    @Test fun `best outcome across several rules and schemes`() {
        val slow = rule(waiting = 730)
        val fast = rule(waiting = 100)
        assertEquals(d("2026-06-22"), one(input("2026-04-01", listOf(slow, fast))).unlocksOn)
        // one outcome per scheme, in scheme order
        val s2 = SchemeFacts(UUID.randomUUID(), "T")
        val out = engine.evaluate(input("2026-04-01", listOf(slow)).copy(schemes = listOf(scheme, s2)))
        assertEquals(listOf("S", "T"), out.map { it.schemeCode })
        assertEquals("no_rule", out[1].reasonCode)
    }

    @Test fun `invalid stored conditions never grant a benefit`() {
        assertEquals(EligibilityState.NOT_ELIGIBLE, one(input("2030-01-01", listOf(rule(waiting = 0, cond = mapOf("bogus" to 1))))).state)
    }

    // ---------------------------------------------------------------- conditions schema

    @Test fun `conditions parser accepts the documented schema and rejects the rest`() {
        val ok = RuleConditionsParser.parse(mapOf("requires" to listOf("approved"), "gender" to "Female", "relation" to listOf("Spouse"), "is_student" to true,
            "school_class" to mapOf("min" to 1, "max" to 12), "disability" to false, "max_claims_per_worker" to 2, "min_membership_years" to 5))
        assertTrue(ok.errors.isEmpty(), ok.errors.toString())
        assertEquals(setOf("approved"), ok.conditions.requires); assertEquals("female", ok.conditions.gender); assertEquals(setOf("spouse"), ok.conditions.relations)
        assertEquals(IntBounds(1, 12), ok.conditions.schoolClass)
        assertTrue(RuleConditionsParser.parse(null).errors.isEmpty())
        val bad = RuleConditionsParser.parse(mapOf("nope" to 1, "requires" to listOf("x"), "gender" to "robot", "school_class" to mapOf("min" to 9, "max" to 2), "max_claims_per_worker" to 0,
            "min_membership_years" to "5", "is_student" to "yes", "relation" to emptyList<String>()))
        assertEquals(setOf("nope.unknown_condition", "requires.invalid", "gender.invalid", "school_class.invalid", "max_claims_per_worker.invalid", "min_membership_years.invalid", "is_student.invalid", "relation.invalid"), bad.errors.toSet())
    }
}
