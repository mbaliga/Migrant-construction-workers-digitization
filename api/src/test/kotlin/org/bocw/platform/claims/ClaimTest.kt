package org.bocw.platform.claims

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import org.bocw.platform.INDIA
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.eligibility.EligibilityRecomputeService
import org.bocw.platform.enrollment.EnrollmentTestBase
import org.bocw.platform.identity.AdminDemo
import org.bocw.platform.jobs.JobRunner
import org.bocw.platform.todayInIndia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class ClaimTest : EnrollmentTestBase() {
    @Autowired lateinit var recompute: EligibilityRecomputeService

    /** The scheme with waiting 365 days, once per worker (seed V40 rule ...0007): active for a worker one year after enrolment. */
    private val schemeWaiting = UUID.fromString("018f4000-0000-7000-8000-000000000006")
    private val schemeDeathNatural = UUID.fromString("018f4000-0000-7000-8000-000000000001")

    private class W(val tech: Tech, val id: UUID, val nomineeId: String, val dependantId: String)

    /** A worker from a form (spouse + 2 children, nominee = spouse) with consents, active and an approved enrollment. */
    private fun enrolled(tech: Tech = newTechIn()): W {
        val r = postForm(tech, fullForm(phone = randomPhone())).expect(201).body()
        val id = workerId(r)
        giveConsents(tech, id); activate(tech, id).expect(200)
        val e = r["enrollment"]
        val sub = patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to e["version"].asInt(), "status" to "submitted", "application_no" to "APP-" + UUID.randomUUID().toString().take(8))).expect(200).body()["enrollment"]
        patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to sub["version"].asInt(), "status" to "approved")).expect(200)
        val nominee = get("/v1/workers/$id/nominees", tech.token).expect(200).body()["nominees"][0]["id"].asText()
        return W(tech, id, nominee, r["dependants"][0]["id"].asText())
    }

    /** Eligibility as it will be a year from now: the waiting scheme is active. */
    private fun unlockedAfterAYear(w: W) { recompute.recompute(w.id, todayInIndia().plusDays(400)) }

    private fun create(token: String, w: W, extra: Map<String, Any?> = emptyMap()) =
        post("/v1/claims", token, mapOf("worker_id" to w.id.toString(), "scheme_id" to schemeWaiting.toString(), "claimant_type" to "worker") + extra)

    private fun status(token: String, id: String, to: String, version: Int, extra: Map<String, Any?> = emptyMap()) =
        patch("/v1/claims/$id/status", token, mapOf("version" to version, "status" to to) + extra)

    private fun claim(token: String, id: String): JsonNode = get("/v1/claims/$id", token).expect(200).body()

    private fun hyd() = newTechIn(AdminDemo.HYD)

    // ================================================================== create

    @Test
    fun `a tech creates a draft claim for an active scheme and the eligibility recompute is queued`() {
        val w = enrolled(); unlockedAfterAYear(w)
        owner.update("DELETE FROM job WHERE kind = 'eligibility_recompute' AND payload->>'worker_id' = ?", w.id.toString())
        val c = create(w.tech.token, w, mapOf("amount_inr" to 5000)).expect(201).body()
        assertEquals("draft", c["status"].asText()); assertEquals(w.id.toString(), c["worker_id"].asText()); assertEquals(w.id.toString(), c["claimant_id"].asText())
        assertEquals(1, c["version"].asInt()); assertEquals(5000, c["amount_inr"].asInt()); assertEquals(schemeWaiting.toString(), c["scheme_id"].asText())
        assertTrue(c["filed_on"] == null || c["filed_on"].isNull)
        assertEquals(1, jobCount(w.id), "claim creation queues a recompute (chip claim_in_progress)")
        assertEquals(1, auditCountFor("claim.create", UUID.fromString(c["id"].asText())))
        // the home screen chip is derived from the open claim
        val me = get("/v1/workers/${w.id}/schemes", w.tech.token).expect(200).body().toString()
        assertTrue(me.contains("claim_in_progress"), me.take(400))
        // read back
        assertEquals(c["id"], claim(w.tech.token, c["id"].asText())["id"])
        // a second open claim for the same scheme is refused
        assertEquals("claim_exists", create(w.tech.token, w).expect(409).body()["code"].asText())
    }

    @Test
    fun `an inactive scheme is refused unless an admin overrides with a reason`() {
        val w = enrolled(newTechIn(AdminDemo.HYD))                        // enrolled today: the waiting scheme is not active yet
        recompute.recompute(w.id)
        val r = create(w.tech.token, w).expect(422).body()
        assertEquals("scheme_not_active", r["code"].asText()); assertEquals("unlocks_on", r["eligibility_state"].asText())
        // the tech may not override
        create(w.tech.token, w, mapOf("override_reason" to "board accepted it")).expect(403)
        // an admin must give a valid reason
        create(hydToken(), w, mapOf("override_reason" to "x")).expect(422)
        val c = create(hydToken(), w, mapOf("override_reason" to "board confirmed early payout")).expect(201).body()
        assertTrue(c["overridden"].asBoolean())
        val id = UUID.fromString(c["id"].asText())
        assertEquals(1, auditCountFor("claim.eligibility_override", id))
        assertEquals("board confirmed early payout", owner.queryForObject("SELECT reason FROM audit_log WHERE action = 'claim.eligibility_override' AND entity_id = ?", String::class.java, id))
        assertEquals("board confirmed early payout", owner.queryForObject("SELECT override_reason FROM claim WHERE id = ?", String::class.java, id))
    }

    @Test
    fun `claimant is validated against the workers own nominees and dependants`() {
        val w = enrolled(); unlockedAfterAYear(w); val other = enrolled(newTechIn()); unlockedAfterAYear(other)
        // someone else's nominee / dependant, a made-up id, and a missing id
        assertEquals("claimant.invalid", problemFields(create(w.tech.token, w, mapOf("claimant_type" to "nominee", "claimant_id" to other.nomineeId)).expect(422))[0].second)
        assertEquals("claimant.invalid", problemFields(create(w.tech.token, w, mapOf("claimant_type" to "dependant", "claimant_id" to other.dependantId)).expect(422))[0].second)
        assertEquals("claimant.invalid", problemFields(create(w.tech.token, w, mapOf("claimant_type" to "dependant", "claimant_id" to UUID.randomUUID().toString())).expect(422))[0].second)
        assertEquals("claimant_id.required", problemFields(create(w.tech.token, w, mapOf("claimant_type" to "nominee")).expect(422))[0].second)
        // a nominee id given as a dependant is not a dependant
        assertEquals("claimant.invalid", problemFields(create(w.tech.token, w, mapOf("claimant_type" to "dependant", "claimant_id" to w.nomineeId)).expect(422))[0].second)
        assertEquals("claimant.invalid", problemFields(create(w.tech.token, w, mapOf("claimant_type" to "worker", "claimant_id" to other.id.toString())).expect(422))[0].second)
        assertEquals("claimant_type.invalid", problemFields(create(w.tech.token, w, mapOf("claimant_type" to "cousin")).expect(422))[0].second)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM claim WHERE worker_id = ?", Int::class.java, w.id))
        // own dependant is fine
        assertEquals("dependant", create(w.tech.token, w, mapOf("claimant_type" to "dependant", "claimant_id" to w.dependantId)).expect(201).body()["claimant_type"].asText())
    }

    @Test
    fun `a worker creates a draft for themselves only`() {
        val w = enrolled(); unlockedAfterAYear(w); val other = enrolled(); unlockedAfterAYear(other)
        val token = jwt.issue(AuthenticatedPrincipal(w.id, Role.WORKER)).token
        post("/v1/claims", token, mapOf("worker_id" to other.id.toString(), "scheme_id" to schemeWaiting.toString(), "claimant_type" to "worker")).expect(403)
        val c = post("/v1/claims", token, mapOf("scheme_id" to schemeWaiting.toString(), "claimant_type" to "worker")).expect(201).body()
        assertEquals("draft", c["status"].asText()); assertEquals(w.id.toString(), c["worker_id"].asText())
        assertEquals(w.id.toString(), c["claimant_id"].asText())
        // the worker sees it, cannot file it, cannot override
        get("/v1/claims", token).expect(200).body()["items"].let { assertEquals(listOf(c["id"].asText()), it.map { x -> x["id"].asText() }) }
        status(token, c["id"].asText(), "filed", 1).expect(403)
        // and cannot read another worker's claim
        val oc = create(other.tech.token, other).expect(201).body()
        get("/v1/claims/${oc["id"].asText()}", token).expect(404)
    }

    // ================================================================== state machine

    @Test
    fun `the status machine walks draft filed under_review paid and records dates`() {
        val t = hyd(); val w = enrolled(t); unlockedAfterAYear(w)
        val c = create(t.token, w).expect(201).body(); val id = c["id"].asText()
        val admin = hydToken()
        // illegal edges
        status(admin, id, "paid", 1).expect(422).body().let { assertEquals("invalid_transition", it["code"].asText()) }
        status(admin, id, "under_review", 1).expect(422)
        val filed = status(t.token, id, "filed", 1).expect(200).body()
        assertEquals("filed", filed["status"].asText()); assertEquals(2, filed["version"].asInt()); assertEquals(todayInIndia().toString().take(7), filed["filed_on"].asText().take(7))
        // a tech cannot take the board-side edges
        status(t.token, id, "under_review", 2).expect(403).body().let { assertEquals("transition_not_permitted", it["code"].asText()) }
        assertEquals("under_review", status(admin, id, "under_review", 2).expect(200).body()["status"].asText())
        // paid needs amount and board reference
        assertEquals("amount.required", problemFields(status(admin, id, "paid", 3).expect(422))[0].second)
        assertEquals("board_ref_no.required", problemFields(status(admin, id, "paid", 3, mapOf("amount_inr" to 11111)).expect(422))[0].second)
        val paid = status(admin, id, "paid", 3, mapOf("amount_inr" to 11111, "board_ref_no" to "TSBOCW/2026/00042")).expect(200).body()
        assertEquals("paid", paid["status"].asText()); assertEquals(11111, paid["amount_inr"].asInt()); assertEquals("TSBOCW/2026/00042", paid["board_ref_no"].asText())
        // paid is final
        status(admin, id, "rejected", 4, mapOf("reason" to "mistake")).expect(422).body().let { assertEquals("claim_closed", it["code"].asText()) }
        patch("/v1/claims/$id", admin, mapOf("version" to 4, "amount_inr" to 1)).expect(422)
        assertEquals(4, owner.queryForObject("SELECT version FROM claim WHERE id = ?::uuid", Int::class.java, id))
        assertEquals(3, auditCountFor("claim.status", UUID.fromString(id)))
    }

    @Test
    fun `rejection needs a reason, a rejected claim can be reopened by an admin with a reason, filed can be recalled`() {
        val t = hyd(); val w = enrolled(t); unlockedAfterAYear(w); val admin = hydToken()
        val id = create(t.token, w).expect(201).body()["id"].asText()
        status(t.token, id, "filed", 1).expect(200)
        // recall by the tech and file again
        assertEquals("draft", status(t.token, id, "draft", 2).expect(200).body().let { it["status"].asText() })
        assertTrue(claim(t.token, id)["filed_on"].let { it == null || it.isNull })
        status(t.token, id, "filed", 3).expect(200)
        assertEquals("reason.required", problemFields(status(admin, id, "rejected", 4).expect(422))[0].second)
        val rej = status(admin, id, "rejected", 4, mapOf("reason" to "documents incomplete")).expect(200).body()
        assertEquals("rejected", rej["status"].asText()); assertEquals("documents incomplete", rej["status_reason"].asText())
        status(admin, id, "paid", 5, mapOf("amount_inr" to 1, "board_ref_no" to "X1")).expect(422)
        status(t.token, id, "under_review", 5, mapOf("reason" to "board agreed to look again")).expect(403)
        assertEquals("reason.required", problemFields(status(admin, id, "under_review", 5).expect(422))[0].second)
        assertEquals("under_review", status(admin, id, "under_review", 5, mapOf("reason" to "board agreed to look again")).expect(200).body()["status"].asText())
        // same-status and unknown status
        status(admin, id, "teleported", 6).expect(422)
    }

    @Test
    fun `claim writes need the version, a stale one is a 409 with a conflict row and nothing changes`() {
        val t = hyd(); val w = enrolled(t); unlockedAfterAYear(w)
        val id = create(t.token, w).expect(201).body()["id"].asText()
        patch("/v1/claims/$id/status", t.token, mapOf("status" to "filed")).expect(422).body().let { assertEquals("version.required", it["errors"][0]["code"].asText()) }
        patch("/v1/claims/$id/status", t.token, mapOf("version" to 1)).expect(422)
        patch("/v1/claims/$id", t.token, mapOf("version" to 1, "amount_inr" to 7000)).expect(200)
        val r = status(t.token, id, "filed", 1).expect(409).body()
        assertEquals("version_conflict", r["code"].asText()); assertEquals(2, r["current_version"].asInt()); assertNotNull(r["conflict_id"])
        assertEquals("draft", claim(t.token, id)["status"].asText())
        assertEquals("claim", owner.queryForObject("SELECT entity FROM conflict_review WHERE id = ?::uuid", String::class.java, r["conflict_id"].asText()))
        // If-Match works for claims, and validation of amount / board ref
        val ok = mvcPatch("/v1/claims/$id", t.token, "\"2\"", mapOf("board_ref_no" to "REF/1")).expect(200).body()
        assertEquals("REF/1", ok["board_ref_no"].asText())
        patch("/v1/claims/$id", t.token, mapOf("version" to 3, "amount_inr" to -5)).expect(422)
        patch("/v1/claims/$id", t.token, mapOf("version" to 3, "board_ref_no" to "<script>")).expect(422)
        // the conflict can be resolved by an admin, who says what is right now
        val resolve = "/v1/admin/conflicts/${r["conflict_id"].asText()}/resolve"
        assertEquals("changed_since", post(resolve, hydToken(), mapOf("resolution" to "apply_client")).expect(409).body()["code"].asText())       // the reference number came after it
        post(resolve, hydToken(), mapOf("resolution" to "merge", "merged_patch" to mapOf("status" to "filed"))).expect(200)
        assertEquals("filed", claim(t.token, id)["status"].asText())
    }

    private fun mvcPatch(path: String, token: String, ifMatch: String, body: Any) = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(path)
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).header("Authorization", "Bearer $token").header("If-Match", ifMatch).content(mapper.writeValueAsString(body))
        .let { mvc.perform(it).andReturn() }

    // ================================================================== follow-ups

    @Test
    fun `follow-ups are recorded with an encrypted note and move last_followup_at`() {
        val t = hyd(); val w = enrolled(t); unlockedAfterAYear(w); val admin = hydToken()
        val id = create(t.token, w).expect(201).body()["id"].asText()
        post("/v1/claims/$id/followups", t.token, mapOf("outcome" to "contacted")).expect(422).body().let { assertEquals("claim_not_filed", it["code"].asText()) }
        status(t.token, id, "filed", 1).expect(200)
        assertTrue(claim(t.token, id)["last_followup_at"].let { it == null || it.isNull })
        val f = post("/v1/claims/$id/followups", t.token, mapOf("note" to "Called the board clerk about Fakeperson Secretnote", "outcome" to "contacted")).expect(201).body()
        assertEquals("contacted", f["followup"]["outcome"].asText()); assertTrue(f["followup"]["has_note"].asBoolean())
        assertNotNull(f["claim"]["last_followup_at"]); assertEquals(3, f["claim"]["version"].asInt())
        val raw = owner.queryForObject("SELECT note_enc FROM claim_followup WHERE claim_id = ?::uuid", ByteArray::class.java, id)
        assertFalse(String(raw!!, Charsets.ISO_8859_1).contains("Secretnote"), "the note is encrypted at rest")
        val first = claim(t.token, id)["last_followup_at"].asText()
        Thread.sleep(5)
        post("/v1/claims/$id/followups", admin, mapOf("outcome" to "escalated")).expect(201)
        assertTrue(claim(t.token, id)["last_followup_at"].asText() >= first)
        // listing: the tech sees the note, the admin does not without reason
        val asTech = get("/v1/claims/$id/followups", t.token).expect(200).body()
        assertEquals(2, asTech.size()); assertTrue(asTech.any { it["note"] != null && it["note"].asText().contains("Secretnote") })
        val masked = get("/v1/claims/$id/followups", admin).expect(200).body()
        assertTrue(masked.all { it["note"] == null || it["note"].isNull }); assertTrue(masked.all { it["masked"].asBoolean() })
        assertTrue(get("/v1/claims/$id/followups", admin, "reason" to "audit of follow-ups").expect(200).body().any { it["note"] != null && !it["note"].isNull })
        assertEquals(2, auditCountFor("claim.followup", UUID.fromString(id)))
        // validation, version option, roles
        post("/v1/claims/$id/followups", t.token, mapOf("outcome" to "psychic")).expect(422)
        post("/v1/claims/$id/followups", t.token, mapOf("note" to "x".repeat(1001))).expect(422)
        post("/v1/claims/$id/followups", t.token, mapOf("outcome" to "other", "version" to 1)).expect(409)
        val workerToken = jwt.issue(AuthenticatedPrincipal(w.id, Role.WORKER)).token
        post("/v1/claims/$id/followups", workerToken, mapOf("outcome" to "other")).expect(403)
        val tech2 = newTechIn(AdminDemo.WGL)
        post("/v1/claims/$id/followups", tech2.token, mapOf("outcome" to "other")).expect(404)
    }

    // ================================================================== stale list, list and RLS

    @Test
    fun `stale list holds open claims older than N days for admins of the region`() {
        val t = newTechIn(AdminDemo.HYD); val admin = hydToken()
        val ids = (1..4).map { val w = enrolled(t); unlockedAfterAYear(w); create(t.token, w).expect(201).body()["id"].asText() }
        ids.take(3).forEachIndexed { i, id -> status(t.token, id, "filed", 1).expect(200) }
        status(admin, ids[0], "under_review", 2).expect(200)
        val ago = listOf(45, 31, 10)
        ids.take(3).forEachIndexed { i, id -> owner.update("UPDATE claim SET filed_on = ? WHERE id = ?::uuid", java.sql.Date.valueOf(todayInIndia().minusDays(ago[i].toLong())), id) }
        // an old follow-up on the 31 day claim
        post("/v1/claims/${ids[1]}/followups", t.token, mapOf("outcome" to "no_answer")).expect(201)

        val stale = get("/v1/claims/stale", admin, "days" to "30", "limit" to "200").expect(200).body()
        assertEquals(30, stale["days"].asInt())
        val mine = stale["items"].filter { it["claim"]["id"].asText() in ids }
        assertEquals(listOf(ids[0], ids[1]), mine.map { it["claim"]["id"].asText() }, "oldest first; the 10 day claim and the draft are not stale")
        assertEquals(45, mine[0]["days_open"].asInt()); assertTrue(mine[0]["days_since_followup"] == null || mine[0]["days_since_followup"].isNull)
        assertEquals(0, mine[1]["days_since_followup"].asInt())
        assertEquals(setOf(ids[0], ids[1], ids[2]), get("/v1/claims/stale", admin, "days" to "5", "limit" to "200").body()["items"].map { it["claim"]["id"].asText() }.filter { it in ids }.toSet())
        // without a filing date the status change counts, by its date in India: 00:30 there, 29 days ago, is still the day before in UTC
        owner.update("UPDATE claim SET filed_on = NULL, status_changed_at = ? WHERE id = ?::uuid", java.sql.Timestamp.from(todayInIndia().minusDays(29).atTime(0, 30).atZone(INDIA).toInstant()), ids[2])
        assertTrue(get("/v1/claims/stale", admin, "days" to "30", "limit" to "200").body()["items"].none { it["claim"]["id"].asText() == ids[2] })
        assertTrue(get("/v1/claims/stale", admin, "days" to "29", "limit" to "200").body()["items"].any { it["claim"]["id"].asText() == ids[2] })
        // another region's admin sees none, a tech and a worker are refused
        assertTrue(get("/v1/claims/stale", wglToken(), "days" to "30", "limit" to "200").expect(200).body()["items"].none { it["claim"]["id"].asText() in ids })
        get("/v1/claims/stale", t.token).expect(403)
        get("/v1/claims/stale", null).expect(401)
        // a paid claim is no longer stale
        status(admin, ids[0], "paid", 3, mapOf("amount_inr" to 5, "board_ref_no" to "R-1")).expect(200)
        assertTrue(get("/v1/claims/stale", admin, "days" to "30", "limit" to "200").body()["items"].none { it["claim"]["id"].asText() == ids[0] })
    }

    @Test
    fun `list filters by status and worker, paginates and is region scoped`() {
        val t = hyd(); val admin = hydToken()
        val ws = (1..3).map { enrolled(t).also { w -> unlockedAfterAYear(w) } }
        val ids = ws.map { create(t.token, it).expect(201).body()["id"].asText() }
        status(t.token, ids[0], "filed", 1).expect(200)
        val byWorker = get("/v1/claims", admin, "worker_id" to ws[1].id.toString()).expect(200).body()
        assertEquals(listOf(ids[1]), byWorker["items"].map { it["id"].asText() })
        val filed = get("/v1/claims", admin, "status" to "filed", "limit" to "200").body()["items"].map { it["id"].asText() }
        assertTrue(ids[0] in filed && ids[1] !in filed)
        val p1 = get("/v1/claims", admin, "limit" to "1").expect(200).body(); val p2 = get("/v1/claims", admin, "limit" to "1", "offset" to "1").body()
        assertEquals(1, p1["items"].size()); assertTrue(p1["has_more"].asBoolean()); assertTrue(p1["items"][0]["id"] != p2["items"][0]["id"])
        get("/v1/claims", admin, "status" to "nope").expect(422)
        // RLS: the other region sees and changes nothing
        val wgl = wglToken()
        assertTrue(get("/v1/claims", wgl, "limit" to "200").body()["items"].none { it["id"].asText() in ids })
        get("/v1/claims/${ids[0]}", wgl).expect(404)
        status(wgl, ids[0], "under_review", 2).expect(404)
        post("/v1/claims", wgl, mapOf("worker_id" to ws[0].id.toString(), "scheme_id" to schemeWaiting.toString(), "claimant_type" to "worker")).expect(404)
        val other = newTechIn(AdminDemo.WGL)
        get("/v1/claims/${ids[0]}", other.token).expect(404)
        get("/v1/claims", null).expect(401)
        // the state admin sees all
        assertTrue(get("/v1/claims", stateToken(), "worker_id" to ws[0].id.toString()).body()["items"].size() == 1)
    }

    // ================================================================== death benefit by the nominee

    @Test
    fun `death benefit - worker deceased, nominee claims, paid claim turns the eligibility into claimed`() {
        val t = hyd(); val w = enrolled(t); val admin = hydToken()
        recompute.recompute(w.id)
        val death = mapOf("worker_id" to w.id.toString(), "scheme_id" to schemeDeathNatural.toString(), "claimant_type" to "nominee", "claimant_id" to w.nomineeId)
        // a living worker has no death benefit to claim
        assertEquals("death_benefit_requires_nominee_of_deceased", post("/v1/claims", t.token, death).expect(422).body()["code"].asText())
        // the worker dies: status -> deceased, eligibility recomputed
        val v = version(t, w.id)
        patch("/v1/workers/${w.id}", t.token, mapOf("version" to v, "status" to "deceased")).expect(200)
        assertNotNull(owner.queryForObject("SELECT deceased_on FROM worker WHERE id = ?", java.sql.Date::class.java, w.id))
        recompute.recompute(w.id)
        assertEquals("active", owner.queryForObject("SELECT state FROM eligibility WHERE worker_id = ? AND scheme_id = ?", String::class.java, w.id, schemeDeathNatural))
        // the worker (or a dependant) cannot be the claimant of a death benefit, the nominee can
        post("/v1/claims", t.token, death + ("claimant_type" to "worker") + ("claimant_id" to null)).expect(422)
        post("/v1/claims", t.token, death + ("claimant_type" to "dependant") + ("claimant_id" to w.dependantId)).expect(422)
        val c = post("/v1/claims", t.token, death + ("amount_inr" to 11111)).expect(201).body(); val id = c["id"].asText()
        assertEquals("nominee", c["claimant_type"].asText()); assertEquals(w.nomineeId, c["claimant_id"].asText())
        // while the claim is open the chip says so; the stored state is still active
        assertTrue(get("/v1/workers/${w.id}/schemes", t.token).expect(200).body().toString().contains("claim_in_progress"))
        status(t.token, id, "filed", 1).expect(200)
        status(admin, id, "under_review", 2).expect(200)
        status(admin, id, "paid", 3, mapOf("board_ref_no" to "DEATH/2026/7")).expect(200)
        assertEquals(1, jobCount(w.id, "queued").coerceAtLeast(1))
        recompute.recompute(w.id)
        val state = owner.queryForMap("SELECT state, reason_code FROM eligibility WHERE worker_id = ? AND scheme_id = ?", w.id, schemeDeathNatural)
        assertEquals("claimed", state["state"]); assertEquals("claimed", state["reason_code"])
        // no second claim for a benefit that was paid out
        assertEquals("scheme_not_active", post("/v1/claims", t.token, death).expect(422).body()["code"].asText())
    }

    @Test
    fun `claims are part of the sync feed of the techs region`() {
        val t = newTechIn(); val other = newTechIn(); val w = enrolled(t); unlockedAfterAYear(w)
        val id = create(t.token, w).expect(201).body()["id"].asText()
        val mine = get("/v1/sync", t.token, "limit" to "500").expect(200).body()["changes"].filter { it["entity"].asText() == "claim" }
        assertEquals(listOf(id), mine.map { it["id"].asText() })
        assertEquals("draft", mine[0]["data"]["status"].asText()); assertEquals(1, mine[0]["version"].asInt())
        assertTrue(get("/v1/sync", other.token, "limit" to "500").body()["changes"].none { it["entity"].asText() == "claim" })
        // and a push of the status goes through the same machine
        val op = mapOf("op_id" to org.bocw.shared.id.Uuid7.generate(), "entity" to "claim", "entity_id" to id, "base_version" to 1, "patch" to mapOf("status" to "filed"))
        val res = post("/v1/sync/push", t.token, mapOf("operations" to listOf(op))).expect(200).body()["results"][0]
        assertEquals("applied", res["status"].asText()); assertEquals(2, res["new_version"].asInt())
        val bad = op + ("op_id" to org.bocw.shared.id.Uuid7.generate()) + ("patch" to mapOf("status" to "paid"))
        assertEquals("rejected", post("/v1/sync/push", t.token, mapOf("operations" to listOf(bad + ("base_version" to 2)))).body()["results"][0]["status"].asText())
    }
}
