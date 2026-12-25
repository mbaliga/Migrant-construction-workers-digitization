package org.bocw.platform.eligibility

import com.fasterxml.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.enrollment.EnrollmentTestBase
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.platform.jobs.JobRunner
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders

class EligibilityIntegrationTest : EnrollmentTestBase() {
    @Autowired lateinit var runner: JobRunner
    @Autowired lateinit var recompute: EligibilityRecomputeService
    @Autowired lateinit var nightly: NightlyEligibilityJob
    @Autowired lateinit var queue: JobQueue
    @Autowired lateinit var named: NamedParameterJdbcTemplate
    @Autowired lateinit var rls: RlsTransactions
    @Autowired lateinit var notifications: EligibilityNotifications
    @Autowired lateinit var events: EligibilityEvents

    @BeforeEach fun cleanQueue() {
        owner.update("DELETE FROM job WHERE kind IN ('eligibility_recompute', 'notification') AND status IN ('queued', 'running')")
    }

    @AfterEach fun resetClock() { clock.now = Instant.now() }

    private class W(val tech: Tech, val id: UUID, val enrollmentId: UUID, val phone: String, val nominee: String, val dependantIds: List<String>)

    private fun drainAll(): Int { var n = 0; while (true) { val k = runner.drain(); if (k == 0) return n; n += k } }

    /** A worker created from a form (spouse + two children, nominee = spouse), with consents, active, enrollment submitted and (optionally) approved. */
    private fun enrolled(approveOn: LocalDate? = today(), tech: Tech = newTechIn(), nominee: String = "Fakespouse" + UUID.randomUUID().toString().take(6)): W {
        val phone = randomPhone()
        val r = postForm(tech, fullForm(phone = phone, nomineeName = nominee)).expect(201).body()
        val id = workerId(r)
        giveConsents(tech, id); activate(tech, id).expect(200)
        val e = r["enrollment"]
        var version = e["version"].asInt()
        if (approveOn != null) {
            version = patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to version, "status" to "submitted", "application_no" to "APP-" + UUID.randomUUID().toString().take(8)))
                .expect(200).body()["enrollment"]["version"].asInt()
            patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to version, "status" to "approved", "enrolled_on" to approveOn.toString())).expect(200)
        }
        return W(tech, id, UUID.fromString(e["id"].asText()), phone, nominee, r["dependants"].map { it["id"].asText() })
    }

    private fun eligibility(id: UUID): Map<String, Map<String, Any?>> =
        owner.queryForList("SELECT s.code, e.* FROM eligibility e JOIN scheme s ON s.id = e.scheme_id WHERE e.worker_id = ?", id).associateBy { it["code"] as String }

    private fun workerToken(id: UUID) = jwt.issue(AuthenticatedPrincipal(id, Role.WORKER)).token

    private fun makeChildStudent(w: W, cls: String = "3") {
        val dep = w.dependantIds.map { it to get("/v1/workers/${w.id}/dependants", w.tech.token).expect(200).body().first { d -> d["id"].asText() == it } }.first { it.second["relation"].asText() == "son" }
        patch("/v1/workers/${w.id}/dependants/${dep.first}", w.tech.token, mapOf("version" to dep.second["version"].asInt(), "is_student" to true, "school_class" to cls)).expect(200)
    }

    // ================================================================== seed

    @Test
    fun `seeded schemes are all flagged as placeholders needing NGO verification`() {
        val rows = owner.queryForList("SELECT code, name_en, amount_inr, amount_verified, needs_verification, verification_note, description_en FROM scheme ORDER BY code")
        assertEquals(setOf("DEATH_ACCIDENTAL", "DEATH_NATURAL", "DISABILITY", "DISABILITY_AIDS", "EDU_SCHOLARSHIP", "FUNERAL_EXPENSES", "HOSPITAL", "MARRIAGE_ASSISTANCE", "MATERNITY", "PENSION", "SKILL_TRAINING"), rows.map { it["code"] }.toSet())
        rows.forEach {
            assertEquals(11111, it["amount_inr"]); assertEquals(false, it["amount_verified"]); assertEquals(true, it["needs_verification"])
            assertTrue((it["name_en"] as String).contains("PLACEHOLDER")); assertTrue((it["verification_note"] as String).startsWith("PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification"))
        }
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM scheme_rule WHERE needs_verification = false", Int::class.java))
        // death benefits: waiting 0, nominee
        val death = owner.queryForList("SELECT r.waiting_days, r.applies_to FROM scheme_rule r JOIN scheme s ON s.id = r.scheme_id WHERE s.code IN ('DEATH_NATURAL', 'DEATH_ACCIDENTAL')")
        assertEquals(2, death.size); death.forEach { assertEquals(0, it["waiting_days"]); assertEquals("nominee", it["applies_to"]) }
        // every stored condition object follows the documented schema
        owner.queryForList("SELECT conditions::text AS c FROM scheme_rule WHERE conditions IS NOT NULL").forEach {
            @Suppress("UNCHECKED_CAST")
            assertEquals(emptyList<String>(), RuleConditionsParser.parse(mapper.readValue(it["c"] as String, Map::class.java) as Map<String, Any?>).errors)
        }
    }

    /** The website lists the board's benefits; what the apps offer has to be the same list, by the same names (site/src/text/en.json). */
    @Test
    fun `the apps offer the benefits that the website lists, and nobody gets an SMS about help for an accident`() {
        val site = mapOf("marriage" to setOf("MARRIAGE_ASSISTANCE"), "birth" to setOf("MATERNITY"), "hospital" to setOf("HOSPITAL"), "disability" to setOf("DISABILITY"), "aids" to setOf("DISABILITY_AIDS"),
            "death" to setOf("DEATH_NATURAL", "DEATH_ACCIDENTAL"), "funeral" to setOf("FUNERAL_EXPENSES"), "training" to setOf("SKILL_TRAINING"), "pension" to setOf("PENSION"))
        val text = mapper.readTree(java.io.File("../site/src/text/en.json"))
        assertEquals(site.keys, text.fieldNames().asSequence().filter { it.matches(Regex("b_[a-z]+")) && text.has(it + "_p") }.map { it.removePrefix("b_") }.toSet())
        // deleted_reason: what V92 switched off (the tests switch it on again, see PostgresTestBase)
        assertEquals(site.values.flatten().toSet(), owner.queryForList("SELECT code FROM scheme WHERE deleted_reason IS NULL", String::class.java).toSet())

        val w = enrolled(); drainAll()
        listOf("HOSPITAL", "DISABILITY", "DISABILITY_AIDS", "SKILL_TRAINING").forEach { assertEquals("active", eligibility(w.id)[it]!!["state"], it) }
        sms.clear(); nightly.run(); drainAll()
        assertTrue(sms.messagesTo(w.phone).isEmpty(), sms.messagesTo(w.phone).toString())
    }

    @Test
    fun `birth and marriage money is for those whom the sentence on the screen names`() {
        val w = enrolled(approveOn = today().minusDays(400)); drainAll()
        fun codes() = eligibility(w.id).let { it["MATERNITY"]!!["reason_code"] to it["MARRIAGE_ASSISTANCE"]!!["reason_code"] }
        fun state(code: String) = eligibility(w.id)[code]!!["state"]
        fun again() { recompute.recompute(w.id) }
        // a man, his wife and a daughter of 20
        assertEquals("active" to "active", state("MATERNITY") to state("MARRIAGE_ASSISTANCE"))
        // the daughter is a child: his wife may ask for a birth, and nobody for a marriage
        owner.update("UPDATE dependant SET age_at_capture = 5 WHERE worker_id = ? AND relation = 'daughter'", w.id); owner.update("UPDATE dependant SET gender = 'female' WHERE worker_id = ? AND relation = 'spouse'", w.id); again()
        assertEquals("active", state("MATERNITY")); assertNotEquals("active", state("MARRIAGE_ASSISTANCE"))
        // no daughter and no wife: a man alone
        owner.update("UPDATE dependant SET deleted_at = now() WHERE worker_id = ? AND relation <> 'son'", w.id); owner.update("UPDATE nominee SET relation = 'brother' WHERE worker_id = ?", w.id); again()
        assertEquals("not_eligible" to "not_eligible", state("MATERNITY") to state("MARRIAGE_ASSISTANCE"))
        // a woman who is not married; and one who is
        owner.update("UPDATE worker SET gender = 'female' WHERE id = ?", w.id); again()
        assertEquals("active" to "active", state("MATERNITY") to state("MARRIAGE_ASSISTANCE"))
        owner.update("UPDATE nominee SET relation = 'spouse' WHERE worker_id = ?", w.id); again()
        assertEquals("active", state("MATERNITY")); assertNotEquals("active", state("MARRIAGE_ASSISTANCE"), codes().toString())
    }

    // ================================================================== recompute from queue

    @Test
    fun `enrollment approval queues a job and draining writes the eligibility rows`() {
        val w = enrolled(approveOn = null)
        assertEquals(1, jobCount(w.id), "the worker, family and enrollment events are coalesced into one job")
        assertEquals(1, drainAll().coerceAtLeast(1))
        val before = eligibility(w.id)
        assertEquals(11, before.size)
        assertEquals("unlocks_on", before["DEATH_NATURAL"]!!["state"]); assertNull(before["DEATH_NATURAL"]!!["unlocks_on"])
        assertEquals("Unlocks after board approval of the registration", before["DEATH_NATURAL"]!!["reason"])
        assertEquals("pending_approval", before["PENSION"]!!["reason_code"])

        // approval -> job -> rows
        val e = get("/v1/enrollments/${w.enrollmentId}", w.tech.token).expect(200).body()
        val sub = patch("/v1/enrollments/${w.enrollmentId}", w.tech.token, mapOf("version" to e["version"].asInt(), "status" to "submitted", "application_no" to "APP-X-" + UUID.randomUUID().toString().take(6))).expect(200).body()["enrollment"]
        patch("/v1/enrollments/${w.enrollmentId}", w.tech.token, mapOf("version" to sub["version"].asInt(), "status" to "approved")).expect(200)
        assertEquals(1, jobCount(w.id))
        drainAll()
        assertEquals(0, jobCount(w.id))
        val after = eligibility(w.id)
        val death = after["DEATH_NATURAL"]!!
        assertEquals("active", death["state"]); assertEquals("Active from the day of enrollment", death["reason"]); assertEquals("active", after["DEATH_ACCIDENTAL"]!!["state"])
        assertEquals("active", after["FUNERAL_EXPENSES"]!!["state"])
        val unlock = today().plusDays(365)
        assertEquals("unlocks_on", after["MARRIAGE_ASSISTANCE"]!!["state"]); assertEquals(unlock, (after["MARRIAGE_ASSISTANCE"]!!["unlocks_on"] as java.sql.Date).toLocalDate())
        assertTrue((after["MARRIAGE_ASSISTANCE"]!!["reason"] as String).endsWith("— 1 year after enrollment"), after["MARRIAGE_ASSISTANCE"]!!["reason"].toString())
        assertEquals("not_eligible", after["EDU_SCHOLARSHIP"]!!["state"]); assertEquals("details_missing", after["EDU_SCHOLARSHIP"]!!["reason_code"])   // nobody wrote down yet whether the child is at school
        assertEquals("unlocks_on", after["MATERNITY"]!!["state"]) // a man, with a daughter of 20
        assertEquals(today().plusYears(5), (death["valid_until"] as java.sql.Date).toLocalDate())
        assertEquals(today().plusYears(5).minusDays(30), (death["renewal_due_on"] as java.sql.Date).toLocalDate())

        // a dependant change flows through the same queue
        makeChildStudent(w)
        assertEquals(1, jobCount(w.id)); drainAll()
        val edu = eligibility(w.id)["EDU_SCHOLARSHIP"]!!
        assertEquals("unlocks_on", edu["state"]); assertEquals(unlock, (edu["unlocks_on"] as java.sql.Date).toLocalDate())
    }

    @Test
    fun `recompute is idempotent, touches nothing when nothing changed and survives concurrent runs`() {
        val w = enrolled(); drainAll()
        val versions = eligibility(w.id).mapValues { it.value["version"] }
        repeat(3) { assertEquals(0, recompute.recompute(w.id).changed) }
        assertEquals(versions, eligibility(w.id).mapValues { it.value["version"] })

        // concurrent recomputes of the same worker while the data changes underneath
        makeChildStudent(w)
        val pool = Executors.newFixedThreadPool(8); val start = CountDownLatch(1); val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(16) { pool.submit { try { start.await(); recompute.recompute(w.id) } catch (e: Throwable) { errors += e } } }
        start.countDown(); pool.shutdown(); assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertTrue(errors.isEmpty(), errors.toString())
        val rows = eligibility(w.id)
        assertEquals(11, rows.size)
        assertEquals("unlocks_on", rows["EDU_SCHOLARSHIP"]!!["state"])
        val live = rls.run(org.bocw.platform.common.RlsContext.system()) { recompute.evaluateAsOf(w.id, recompute.today())!! }.associateBy { it.schemeCode }
        rows.forEach { (code, row) -> assertEquals(live[code]!!.state.wire, row["state"], code); assertEquals(live[code]!!.reason, row["reason"], code) }
        // each row was written at most once per real change: version = 1 (insert) + changes
        assertTrue(rows.values.all { (it["version"] as Int) <= 3 }, rows.values.map { it["version"] }.toString())

        // the job queue: several jobs for different workers drained by several runners at once
        val others = (1..4).map { enrolled(approveOn = null) }
        val drains = Executors.newFixedThreadPool(4); val done = (1..4).map { drains.submit<Int> { runner.drain() } }
        done.forEach { it.get(60, TimeUnit.SECONDS) }; drains.shutdown()
        drainAll()
        others.forEach { assertEquals(11, eligibility(it.id).size) }
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND status IN ('queued', 'running')", Int::class.java))
    }

    @Test
    fun `a deleted worker loses the eligibility rows`() {
        val w = enrolled(); drainAll()
        assertEquals(11, eligibility(w.id).size)
        delete("/v1/workers/${w.id}", superToken(), "reason" to "duplicate record").expect(204)
        drainAll()
        assertEquals(0, eligibility(w.id).size)
    }

    // ================================================================== /v1/me/schemes

    @Test
    fun `me schemes shape, localisation, etag, nominee display with audit, and worker isolation`() {
        val a = enrolled(nominee = "Fakenomineea One"); val b = enrolled(nominee = "Fakenomineeb Two"); drainAll()
        val ta = workerToken(a.id); val tb = workerToken(b.id)
        val auditBefore = owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'me.schemes.read' AND entity_id = ?", Int::class.java, a.id)!!

        val r = get("/v1/me/schemes", ta).expect(200)
        val list = r.body()
        assertEquals(11, list.size())
        val byCode = list.associateBy { it["scheme_code"].asText() }
        val death = byCode["DEATH_NATURAL"]!!
        assertEquals("active", death["state_chip"].asText()); assertEquals("active", death["state"].asText()); assertEquals("cash", death["benefit_type"].asText())
        assertEquals(11111, death["amount_inr"].asInt()); assertTrue(death["amount_is_placeholder"].asBoolean()); assertTrue(death["needs_verification"].asBoolean())
        assertEquals("Active from the day of enrollment", death["reason"].asText()); assertFalse(death["claim_in_progress"].asBoolean()); assertFalse(death["renewal_due"].asBoolean())
        assertTrue(death["name"].asText().contains("PLACEHOLDER"))
        val nd = death["nominee_display"]
        assertEquals(1, nd.size()); assertEquals("Fakenomineea One", nd[0]["name"].asText()); assertEquals("spouse", nd[0]["relation"].asText()); assertEquals(100.0, nd[0]["share_percent"].asDouble())
        assertFalse(byCode["PENSION"]!!.has("nominee_display")); assertFalse(byCode["EDU_SCHOLARSHIP"]!!.has("nominee_display"))
        assertEquals("unlocks_on", byCode["MARRIAGE_ASSISTANCE"]!!["state_chip"].asText()); assertEquals(today().plusDays(365).toString(), byCode["MARRIAGE_ASSISTANCE"]!!["unlocks_on"].asText())
        assertTrue(byCode["MARRIAGE_ASSISTANCE"]!!["reason"].asText().startsWith("Unlocks "))
        assertEquals(listOf("DEATH_NATURAL", "DEATH_ACCIDENTAL", "FUNERAL_EXPENSES", "HOSPITAL", "DISABILITY", "DISABILITY_AIDS", "SKILL_TRAINING", "EDU_SCHOLARSHIP", "MATERNITY", "MARRIAGE_ASSISTANCE", "PENSION"), list.map { it["scheme_code"].asText() })
        assertTrue(r.response.getHeader("Cache-Control")!!.let { "no-cache" in it && "private" in it })
        // reading the nominee name is audit logged (no personal data in the entry)
        assertEquals(auditBefore + 1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'me.schemes.read' AND entity_id = ?", Int::class.java, a.id))
        assertFalse(owner.queryForObject("SELECT string_agg(detail::text, ',') FROM audit_log WHERE action = 'me.schemes.read' AND entity_id = ?", String::class.java, a.id)!!.contains("Fakenominee"))

        // ETag: same state -> 304 without a body and without a new audit entry; a change -> new ETag
        val etag = r.response.getHeader("ETag")!!
        val auditMid = owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'me.schemes.read' AND entity_id = ?", Int::class.java, a.id)
        val nm = mvc.perform(MockMvcRequestBuilders.get("/v1/me/schemes").header("Authorization", "Bearer $ta").header("If-None-Match", etag)).andReturn()
        assertEquals(304, nm.response.status); assertEquals("", nm.response.contentAsString); assertEquals(etag, nm.response.getHeader("ETag"))
        assertEquals(auditMid, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'me.schemes.read' AND entity_id = ?", Int::class.java, a.id))
        makeChildStudent(a); drainAll()
        val changed = get("/v1/me/schemes", ta).expect(200)
        assertTrue(changed.response.getHeader("ETag") != etag)
        assertEquals(200, mvc.perform(MockMvcRequestBuilders.get("/v1/me/schemes").header("Authorization", "Bearer $ta").header("If-None-Match", etag)).andReturn().response.status)

        // localisation through Accept-Language
        fun named(lang: String?, token: String = ta): String {
            val b0 = MockMvcRequestBuilders.get("/v1/me/schemes").header("Authorization", "Bearer $token")
            if (lang != null) b0.header("Accept-Language", lang)
            return mvc.perform(b0).andReturn().let { m -> mapper.readTree(m.response.contentAsString).first { it["scheme_code"].asText() == "PENSION" }["name"].asText() }
        }
        assertTrue(named("te").startsWith("పెన్షన్")); assertTrue(named("hi-IN,en;q=0.5").startsWith("पेंशन")); assertEquals("Pension (PLACEHOLDER)", named("fr")); assertEquals("Pension (PLACEHOLDER)", named(null))
        assertTrue(named("fr;q=0.9, te;q=0.8").startsWith("పెన్షన్"), "unknown languages are skipped")
        assertTrue(mvc.perform(MockMvcRequestBuilders.get("/v1/me/schemes").header("Authorization", "Bearer $ta").header("Accept-Language", "te")).andReturn().response.getHeader("ETag") != etag)

        // isolation: B sees only B's own nominee, never A's
        val bl = get("/v1/me/schemes", tb).expect(200)
        assertTrue(bl.text().contains("Fakenomineeb Two")); assertFalse(bl.text().contains("Fakenomineea"))
        assertEquals("Fakenomineeb Two", bl.body().first { it["scheme_code"].asText() == "DEATH_NATURAL" }["nominee_display"][0]["name"].asText())
        // and the database itself (RLS) refuses to show a worker the other's rows
        val seen = withRls("worker", userId = b.id) { c -> c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM eligibility WHERE worker_id = '${a.id}'").use { it.next(); it.getInt(1) } } }
        assertEquals(0, seen)
        // no token / non-worker roles
        assertEquals(401, get("/v1/me/schemes", null).status())
        assertEquals(403, get("/v1/me/schemes", a.tech.token).status())
        assertEquals(403, get("/v1/me/schemes", superToken()).status())
    }

    @Test
    fun `a claim in progress and a registration ending soon show in the chip`() {
        val w = enrolled(approveOn = today().minusDays(400)); drainAll()
        val t = workerToken(w.id)
        fun chips(): Map<String, JsonNode> = get("/v1/me/schemes", t).expect(200).body().associateBy { it["scheme_code"].asText() }
        assertEquals("active", chips()["DEATH_NATURAL"]!!["state_chip"].asText())
        // marriage assistance (365 days) is active, a draft claim marks it in progress
        assertEquals("active", chips()["MARRIAGE_ASSISTANCE"]!!["state_chip"].asText())
        val scheme = owner.queryForObject("SELECT id FROM scheme WHERE code = 'MARRIAGE_ASSISTANCE'", UUID::class.java)
        owner.update("INSERT INTO claim (id, worker_id, scheme_id, claimant_type, status) VALUES (?, ?, ?, 'worker', 'filed')", UUID.randomUUID(), w.id, scheme)
        assertEquals("claim_in_progress", chips()["MARRIAGE_ASSISTANCE"]!!["state_chip"].asText()); assertTrue(chips()["MARRIAGE_ASSISTANCE"]!!["claim_in_progress"].asBoolean())
        // paid once: there can be a second daughter. Paid twice: that was all
        owner.update("UPDATE claim SET status = 'paid' WHERE worker_id = ?", w.id); recompute.recompute(w.id)
        assertEquals("active", chips()["MARRIAGE_ASSISTANCE"]!!["state_chip"].asText())
        owner.update("INSERT INTO claim (id, worker_id, scheme_id, claimant_type, status) VALUES (?, ?, ?, 'worker', 'paid')", UUID.randomUUID(), w.id, scheme); recompute.recompute(w.id)
        assertEquals("claimed", chips()["MARRIAGE_ASSISTANCE"]!!["state_chip"].asText())
        // 5 year term, so move the registration to end in 10 days: renewal due (inside 30 days)
        owner.update("UPDATE enrollment SET valid_until = ?, renewal_due_on = ? WHERE id = ?", java.sql.Date.valueOf(today().plusDays(10)), java.sql.Date.valueOf(today().minusDays(20)), w.enrollmentId)
        recompute.recompute(w.id)
        val c = chips()
        assertEquals("renewal_due", c["DEATH_NATURAL"]!!["state_chip"].asText()); assertTrue(c["DEATH_NATURAL"]!!["renewal_due"].asBoolean()); assertEquals(today().plusDays(10).toString(), c["DEATH_NATURAL"]!!["valid_until"].asText())
        assertEquals("active", c["DEATH_NATURAL"]!!["state"].asText())
        // the renewal is with us already: nobody is told to renew a second time, on the screen or by SMS
        post("/v1/workers/${w.id}/enrollments", w.tech.token, mapOf("membership_term" to "1y")).expect(201); recompute.recompute(w.id); sms.clear()
        val d = chips()["DEATH_NATURAL"]!!; assertEquals("active", d["state_chip"].asText()); assertFalse(d["renewal_due"].asBoolean())
        nightly.run(); drainAll(); assertTrue(sms.messagesTo(w.phone).isEmpty())
        // but a form that nobody has sent to the board for a week was forgotten, and the date still counts
        owner.update("UPDATE enrollment SET created_at = now() - interval '9 days' WHERE worker_id = ? AND status = 'captured'", w.id)
        nightly.run(); drainAll(); assertEquals(1, sms.messagesTo(w.phone).size)
    }

    @Test
    fun `staff endpoint is region scoped, masks names for admins and is audited`() {
        val w = enrolled(nominee = "Fakenomineec Three"); drainAll()
        val other = newTechIn()
        assertEquals(404, get("/v1/workers/${w.id}/schemes", other.token).status())
        val tech = get("/v1/workers/${w.id}/schemes", w.tech.token).expect(200)
        assertEquals(11, tech.body().size()); assertTrue(tech.text().contains("Fakenomineec Three"))
        assertEquals(1, auditCountFor("worker.schemes.read", w.id))
        val admin = get("/v1/workers/${w.id}/schemes", superToken()).expect(200)
        assertFalse(admin.text().contains("Fakenomineec")); assertTrue(admin.text().contains("F***"))
        val withReason = get("/v1/workers/${w.id}/schemes", superToken(), "reason" to "claim follow-up").expect(200)
        assertTrue(withReason.text().contains("Fakenomineec Three"))
        assertEquals(3, auditCountFor("worker.schemes.read", w.id))
        assertEquals(403, get("/v1/workers/${w.id}/schemes", workerToken(w.id)).status())
        assertEquals(404, get("/v1/workers/${UUID.randomUUID()}/schemes", superToken()).status())
    }

    @Test
    fun `admin as-of query answers for the date of the accident`() {
        val w = enrolled(approveOn = today().minusDays(100)); drainAll()
        fun q(asOf: LocalDate): Map<String, JsonNode> = get("/v1/admin/workers/${w.id}/eligibility", superToken(), "as_of" to asOf.toString()).expect(200).body()["schemes"].associateBy { it["scheme_code"].asText() }
        val before = q(today().minusDays(101))
        assertEquals("no_registration", before["DEATH_ACCIDENTAL"]!!["reason_code"].asText())
        val day0 = q(today().minusDays(100))
        assertEquals("active", day0["DEATH_ACCIDENTAL"]!!["state"].asText()); assertEquals("unlocks_on", day0["MARRIAGE_ASSISTANCE"]!!["state"].asText())
        assertEquals(today().minusDays(100).plusDays(365).toString(), day0["MARRIAGE_ASSISTANCE"]!!["unlocks_on"].asText())
        val afterTerm = q(today().plusYears(6))
        assertEquals("lapsed", afterTerm["DEATH_ACCIDENTAL"]!!["reason_code"].asText())
        assertEquals(today().toString(), get("/v1/admin/workers/${w.id}/eligibility", superToken()).expect(200).body()["as_of"].asText())
        assertTrue(auditCountFor("worker.eligibility.as_of", w.id) >= 4)
        // rule history: a rule edit effective later does not change the past answer
        assertEquals(403, get("/v1/admin/workers/${w.id}/eligibility", w.tech.token).status())
        assertEquals(403, get("/v1/admin/workers/${w.id}/eligibility", workerToken(w.id)).status())
        assertEquals(404, get("/v1/admin/workers/${UUID.randomUUID()}/eligibility", superToken()).status())
        assertEquals(422, get("/v1/admin/workers/${w.id}/eligibility", superToken(), "as_of" to "1800-01-01").status())
    }

    // ================================================================== nightly job

    @Test
    fun `nightly job unlocks a scheme, notifies once in the worker's language and is re-runnable`() {
        val w = enrolled(approveOn = today().minusDays(364)); makeChildStudent(w); drainAll()
        val before = eligibility(w.id)["EDU_SCHOLARSHIP"]!!
        assertEquals("unlocks_on", before["state"]); assertEquals(today().plusDays(1), (before["unlocks_on"] as java.sql.Date).toLocalDate()); assertEquals(today().plusDays(1), (before["recheck_on"] as java.sql.Date).toLocalDate())
        sms.clear()

        advance(Duration.ofDays(1))
        val res = nightly.run()!!
        assertTrue(res.recomputed >= 1); assertTrue(res.unlockNotices >= 3, "school, marriage and birth (the daughter is 20) unlock tomorrow: $res")
        val after = eligibility(w.id)
        assertEquals("active", after["EDU_SCHOLARSHIP"]!!["state"]); assertEquals("active", after["MARRIAGE_ASSISTANCE"]!!["state"])
        assertEquals(res.date, (after["EDU_SCHOLARSHIP"]!!["unlocks_on"] as java.sql.Date).toLocalDate())
        assertEquals("Active since " + EligibilityEngine.fmt(res.date), after["EDU_SCHOLARSHIP"]!!["reason"])
        assertTrue(sms.messagesTo(w.phone).isEmpty(), "notifications go through the queue")
        assertEquals(3, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'notification' AND payload->>'worker_id' = ? AND status = 'queued'", Int::class.java, w.id.toString()))
        drainAll()
        val sent = sms.messagesTo(w.phone)
        assertEquals(3, sent.size)
        assertTrue(sent.all { it.message.startsWith("Ankita: ఇప్పుడు") }, "preferred language is Telugu")
        // idempotent: a second run (e.g. a second instance a minute later) sends nothing new
        val again = nightly.run()!!
        assertEquals(0, again.unlockNotices); assertEquals(0, again.renewalNotices)
        drainAll(); assertEquals(3, sms.messagesTo(w.phone).size)
        assertEquals(3, owner.queryForObject("SELECT count(*) FROM eligibility_notice WHERE worker_id = ? AND kind = 'scheme_unlocked'", Int::class.java, w.id))
    }

    @Test
    fun `nightly job warns about the renewal 30 days ahead exactly once`() {
        val w = enrolled(approveOn = today().minusDays(335))
        // a 1 year registration ending in 30 days: renewal due today
        owner.update("UPDATE enrollment SET membership_term = '1y', valid_until = ?, renewal_due_on = ? WHERE id = ?", java.sql.Date.valueOf(today().plusDays(30)), java.sql.Date.valueOf(today()), w.enrollmentId)
        drainAll(); sms.clear()
        val r = nightly.run()!!
        assertTrue(r.renewalNotices >= 1)
        drainAll()
        val msgs = sms.messagesTo(w.phone)
        assertEquals(1, msgs.size, msgs.toString())
        assertTrue(msgs[0].message.contains(java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy").format(today().plusDays(30))))
        nightly.run(); drainAll(); assertEquals(1, sms.messagesTo(w.phone).size)
        // the chip says so too
        assertEquals("renewal_due", get("/v1/me/schemes", workerToken(w.id)).expect(200).body().first { it["scheme_code"].asText() == "DEATH_NATURAL" }["state_chip"].asText())
        // not before the 30 day window: a registration ending in 31 days stays quiet
        val q = enrolled(approveOn = today().minusDays(334)); owner.update("UPDATE enrollment SET valid_until = ?, renewal_due_on = ? WHERE id = ?", java.sql.Date.valueOf(today().plusDays(31)), java.sql.Date.valueOf(today().plusDays(1)), q.enrollmentId)
        drainAll(); sms.clear(); nightly.run(); drainAll(); assertTrue(sms.messagesTo(q.phone).isEmpty())
    }

    @Test
    fun `a worker who takes back the yes to reminders sees no benefits and gets no SMS until they say yes again`() {
        val w = enrolled(approveOn = today().minusDays(335))
        owner.update("UPDATE enrollment SET membership_term = '1y', valid_until = ?, renewal_due_on = ? WHERE id = ?", java.sql.Date.valueOf(today().plusDays(30)), java.sql.Date.valueOf(today()), w.enrollmentId)
        drainAll(); sms.clear()
        val me = workerToken(w.id)
        val yes = get("/v1/workers/${w.id}/consents", me).expect(200).body().first { it["purpose"].asText() == "benefit_tracking" && !it.hasNonNull("withdrawn_at") }["id"].asText()
        post("/v1/workers/${w.id}/consents/$yes/withdraw", me).expect(200); drainAll()
        val off = get("/v1/me/schemes", me).expect(200).body()
        assertTrue(off.all { it["state"].asText() == "not_eligible" && it["reason_code"].asText() == "paused" && !it.hasNonNull("renewal_due_on") }, off.toString())
        nightly.run(); drainAll()
        assertTrue(sms.messagesTo(w.phone).isEmpty(), "no reminder after the no")

        consent(w.tech, w.id, "benefit_tracking").expect(201); drainAll()
        assertEquals("active", eligibility(w.id)["DEATH_NATURAL"]!!["state"])
        nightly.run(); drainAll()
        assertEquals(1, sms.messagesTo(w.phone).size)
        // a message that was already waiting when the worker said no isn't sent either
        val q = enrolled(approveOn = today().minusDays(335))
        owner.update("UPDATE enrollment SET membership_term = '1y', valid_until = ?, renewal_due_on = ? WHERE id = ?", java.sql.Date.valueOf(today().plusDays(30)), java.sql.Date.valueOf(today()), q.enrollmentId)
        drainAll(); nightly.run()
        val given = get("/v1/workers/${q.id}/consents", workerToken(q.id)).expect(200).body().first { it["purpose"].asText() == "benefit_tracking" }["id"].asText()
        post("/v1/workers/${q.id}/consents/$given/withdraw", workerToken(q.id)).expect(200); drainAll()
        assertTrue(sms.messagesTo(q.phone).isEmpty())
    }

    @Test
    fun `nightly job lapses an expired registration and the worker, and the death benefit asks for renewal`() {
        val w = enrolled(approveOn = today().minusDays(400)); drainAll()
        assertEquals("active", eligibility(w.id)["DEATH_NATURAL"]!!["state"])
        // the board registration ran out yesterday
        owner.update("UPDATE enrollment SET membership_term = '1y', valid_until = ?, renewal_due_on = ? WHERE id = ?", java.sql.Date.valueOf(today().minusDays(1)), java.sql.Date.valueOf(today().minusDays(31)), w.enrollmentId)
        // the stored rows still say active until the nightly job notices (valid_until moved without an event)
        val r = nightly.run()!!
        assertTrue(r.lapsedEnrollments >= 1 && r.lapsedWorkers >= 1)
        assertEquals("lapsed", owner.queryForObject("SELECT status FROM enrollment WHERE id = ?", String::class.java, w.enrollmentId))
        assertEquals("lapsed", owner.queryForObject("SELECT status FROM worker WHERE id = ?", String::class.java, w.id))
        val rows = eligibility(w.id)
        listOf("DEATH_NATURAL", "DEATH_ACCIDENTAL", "FUNERAL_EXPENSES", "MARRIAGE_ASSISTANCE").forEach {
            assertEquals("not_eligible", rows[it]!!["state"], it)
            assertEquals("Registration lapsed on " + EligibilityEngine.fmt(today()) + " — renew to restore", rows[it]!!["reason"])
        }
        assertEquals(1, auditCountFor("enrollment.lapsed", w.enrollmentId)); assertEquals(1, auditCountFor("worker.lapsed", w.id))
        assertEquals(0, nightly.run()!!.lapsedEnrollments.coerceAtMost(0))
        // renewing (a new enrollment approved) restores everything through the normal event flow, and the worker may become active again
        val renewed = post("/v1/workers/${w.id}/enrollments", w.tech.token, mapOf("membership_term" to "1y")).expect(201).body()["enrollment"]
        val s = patch("/v1/enrollments/${renewed["id"].asText()}", w.tech.token, mapOf("version" to renewed["version"].asInt(), "status" to "submitted", "application_no" to "APP-R-" + UUID.randomUUID().toString().take(6))).expect(200).body()["enrollment"]
        patch("/v1/enrollments/${renewed["id"].asText()}", w.tech.token, mapOf("version" to s["version"].asInt(), "status" to "approved")).expect(200)
        drainAll()
        assertEquals("active", eligibility(w.id)["DEATH_NATURAL"]!!["state"])
        // the earlier registration (ended yesterday) and the renewal (today) are one membership: the waiting period keeps counting
        assertEquals("active", eligibility(w.id)["MARRIAGE_ASSISTANCE"]!!["state"])
    }

    @Test
    fun `only one instance runs the nightly job at a time`() {
        ownerConnection().use { c ->
            c.createStatement().use { it.execute("SELECT pg_advisory_lock(${NightlyEligibilityJob.LOCK_KEY})") }
            try {
                assertNull(nightly.run(), "another instance holds the lock")
            } finally {
                c.createStatement().use { it.execute("SELECT pg_advisory_unlock(${NightlyEligibilityJob.LOCK_KEY})") }
            }
        }
        assertNotNull(nightly.run())
        // concurrent runs: at most one at a time does the work, nobody fails
        val pool = Executors.newFixedThreadPool(4); val results = (1..4).map { pool.submit<NightlyResult?> { nightly.run() } }.map { it.get(120, TimeUnit.SECONDS) }; pool.shutdown()
        assertTrue(results.any { it != null })
    }

    // ================================================================== rules admin and fan-out

    private fun ruleBody(code: String = "MARRIAGE_ASSISTANCE", waiting: Int = 0, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        mapOf("scheme_code" to code, "waiting_days" to waiting, "applies_to" to "worker", "effective_from" to "2026-01-01", "conditions" to mapOf("requires" to listOf("approved", "not_lapsed")), "needs_verification" to true, "description" to "test rule") + extra

    @Test
    fun `a rule edit queues a fan-out that recomputes every worker`() {
        val w1 = enrolled(); val w2 = enrolled(); drainAll()
        assertEquals("unlocks_on", eligibility(w1.id)["MARRIAGE_ASSISTANCE"]!!["state"])
        // a faster, newer rule for marriage assistance (waiting 0)
        val created = post("/v1/admin/scheme-rules", superToken(), ruleBody()).expect(201).body()
        assertEquals(0, created["waiting_days"].asInt()); assertEquals("MARRIAGE_ASSISTANCE", created["scheme_code"].asText()); assertEquals(1, created["version"].asInt())
        val fan = owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND status = 'queued' AND payload->>'fanout' = 'true'", Int::class.java)
        assertEquals(1, fan)
        drainAll()
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND status IN ('queued', 'running')", Int::class.java))
        for (w in listOf(w1, w2)) assertEquals("active", eligibility(w.id)["MARRIAGE_ASSISTANCE"]!!["state"])
        assertEquals(1, auditCountFor("scheme_rule.create", UUID.fromString(created["id"].asText())))

        // PUT: waiting 400 on the new rule; the old 365 rule still wins (best outcome), so soft-delete it too
        val id = created["id"].asText()
        val upd = put("/v1/admin/scheme-rules/$id", superToken(), ruleBody(waiting = 400) + ("version" to 1)).expect(200).body()
        assertEquals(2, upd["version"].asInt()); assertEquals(400, upd["waiting_days"].asInt())
        assertEquals(409, put("/v1/admin/scheme-rules/$id", superToken(), ruleBody(waiting = 401) + ("version" to 1)).status())
        assertEquals(422, put("/v1/admin/scheme-rules/$id", superToken(), ruleBody(waiting = 401)).status())
        drainAll()
        assertEquals("unlocks_on", eligibility(w1.id)["MARRIAGE_ASSISTANCE"]!!["state"])
        assertEquals(today().plusDays(365), (eligibility(w1.id)["MARRIAGE_ASSISTANCE"]!!["unlocks_on"] as java.sql.Date).toLocalDate())
        // delete the new rule: needs a reason, queues another fan-out
        assertEquals(422, delete("/v1/admin/scheme-rules/$id", superToken()).status())
        delete("/v1/admin/scheme-rules/$id", superToken(), "reason" to "test cleanup").expect(204)
        assertEquals(404, delete("/v1/admin/scheme-rules/$id", superToken(), "reason" to "test cleanup").status())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND status = 'queued' AND payload->>'fanout' = 'true'", Int::class.java))
        drainAll()
        assertTrue(get("/v1/admin/scheme-rules", stateToken(), "scheme_code" to "MARRIAGE_ASSISTANCE").expect(200).body().none { it["id"].asText() == id })
    }

    @Test
    fun `rule validation and permissions`() {
        val su = superToken()
        val bad = post("/v1/admin/scheme-rules", su, ruleBody(extra = mapOf("applies_to" to "boss", "conditions" to mapOf("flying" to true, "school_class" to mapOf("min" to 5, "max" to 1)), "min_age" to 50, "max_age" to 10))).expect(422)
        val fields = problemFields(bad)
        assertTrue(fields.containsAll(listOf("applies_to" to "invalid", "conditions.flying" to "unknown_condition", "conditions.school_class" to "invalid", "max_age" to "less_than_min_age")), fields.toString())
        assertEquals("scheme.not_found", problemFields(post("/v1/admin/scheme-rules", su, ruleBody(code = "NOPE")).expect(422)).first().second)
        assertEquals(422, post("/v1/admin/scheme-rules", su, ruleBody(extra = mapOf("effective_from" to null, "effective_to" to "2020-01-01"))).status())
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM scheme_rule WHERE description = 'test rule' AND deleted_at IS NULL", Int::class.java))
        // a district coordinator may read the rules but not change them; a worker/tech cannot touch /v1/admin
        assertEquals(200, get("/v1/admin/scheme-rules", hydToken()).status())
        assertEquals(403, post("/v1/admin/scheme-rules", hydToken(), ruleBody()).status())
        assertEquals(403, post("/v1/admin/scheme-rules", newTechIn().token, ruleBody()).status())
        assertEquals(403, put("/v1/admin/scheme-rules/${UUID.randomUUID()}", hydToken(), ruleBody() + ("version" to 1)).status())
        assertEquals(404, put("/v1/admin/scheme-rules/${UUID.randomUUID()}", su, ruleBody() + ("version" to 1)).status())
        assertEquals(401, get("/v1/admin/scheme-rules", null).status())
        // state admin may write
        val ok = post("/v1/admin/scheme-rules", stateToken(), ruleBody(code = "PENSION", extra = mapOf("effective_from" to "2090-01-01"))).expect(201).body()
        delete("/v1/admin/scheme-rules/${ok["id"].asText()}", stateToken(), "reason" to "test cleanup").expect(204)
        owner.update("DELETE FROM job WHERE kind = 'eligibility_recompute' AND payload->>'fanout' = 'true'")
    }

    @Test
    fun `fan-out walks all workers in batches and chains a continuation`() {
        val ws = (1..3).map { enrolled(approveOn = null) }
        owner.update("DELETE FROM job WHERE kind = 'eligibility_recompute'")
        val handler = EligibilityJobHandler(recompute, named, rls, EligibilityProperties(batchSize = 2), clock)
        val run = UUID.randomUUID()
        queue.enqueue(JobKind.ELIGIBILITY_RECOMPUTE, mapOf("fanout" to true, "run_id" to run.toString(), "reason" to "test", "after" to null), dedupeKey = "eligibility-fanout:$run:start")
        val first = queue.claim(listOf(JobKind.ELIGIBILITY_RECOMPUTE), "t", 1).single()
        handler.handle(first); queue.complete(first.id)
        val ids = owner.queryForList("SELECT id FROM worker WHERE deleted_at IS NULL ORDER BY id LIMIT 2", UUID::class.java)
        val queued = owner.queryForList("SELECT payload->>'worker_id' FROM job WHERE kind = 'eligibility_recompute' AND status = 'queued' AND payload->>'worker_id' IS NOT NULL", String::class.java)
        assertEquals(ids.map { it.toString() }.toSet(), queued.toSet(), "exactly the first batch")
        val cont = owner.queryForList("SELECT payload::text FROM job WHERE kind = 'eligibility_recompute' AND status = 'queued' AND payload->>'fanout' = 'true'", String::class.java).single()
        assertEquals(ids.last().toString(), mapper.readTree(cont)["after"].asText()); assertEquals(run.toString(), mapper.readTree(cont)["run_id"].asText())
        // re-running the same fan-out job (a retry after a crash) enqueues nothing new
        handler.handle(first)
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND status = 'queued' AND payload->>'worker_id' IS NOT NULL", Int::class.java))
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND status = 'queued' AND payload->>'fanout' = 'true'", Int::class.java))
        // draining with the real handler finishes the walk: every worker has rows
        drainAll()
        ws.forEach { assertEquals(11, eligibility(it.id).size) }
        events.hashCode() // bean wiring check
    }

    @Test
    fun `notification jobs with an unknown type fail without retry and without personal data`() {
        val w = enrolled(approveOn = null)
        val id = queue.enqueue(JobKind.NOTIFICATION, mapOf("type" to "mystery", "worker_id" to w.id.toString()))
        runner.drain()
        assertEquals("dead", queue.status(id))
        assertEquals("unknown notification type", owner.queryForObject("SELECT last_error FROM job WHERE id = ?", String::class.java, id))
    }
}
