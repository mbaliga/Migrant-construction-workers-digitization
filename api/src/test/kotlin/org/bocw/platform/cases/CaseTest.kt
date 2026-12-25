package org.bocw.platform.cases

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.eligibility.EligibilityRecomputeService
import org.bocw.platform.enrollment.EnrollmentTestBase
import org.bocw.platform.identity.AdminDemo
import org.bocw.platform.todayInIndia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

/** What staff write down about one worker, and the claims that follow from it. */
class CaseTest : EnrollmentTestBase() {
    @Autowired lateinit var recompute: EligibilityRecomputeService
    @Autowired lateinit var tokens: org.bocw.platform.identity.TokenService

    private fun adminToken(role: Role, vararg regions: UUID) = jwt.issue(AuthenticatedPrincipal(UUID.randomUUID(), role, regions.toList(), org.bocw.platform.identity.RolePermissions.forRole(role))).token
    private fun workerToken(id: UUID) = jwt.issue(AuthenticatedPrincipal(id, Role.WORKER)).token
    private fun case(id: UUID, token: String): JsonNode { recompute.recompute(id); return get("/v1/workers/$id/case", token).expect(200).body() }
    private fun JsonNode.no(field: String) = path(field).let { it.isMissingNode || it.isNull }       // empty fields are left out of the answers
    private fun JsonNode.benefit(code: String) = this["benefits"].first { it["scheme_code"].asText() == code }

    /** Like somebody from the NGO's list with a card of [years] years: a name and a number, and nothing else. */
    private fun bare(tech: Tech, years: Long = 2): UUID {
        val id = workerId(createWorker(tech))
        owner.update("UPDATE worker SET gender = NULL, dob_enc = NULL, birth_year = NULL, age_declared = NULL WHERE id = ?", id)
        put("/v1/workers/$id/card", tech.token, mapOf("registration_no" to "ALOCSE/2024/" + UUID.randomUUID().toString().filter { it.isDigit() }.padEnd(6, '3').take(6),
            "approved_on" to todayInIndia().minusYears(years).toString(), "membership_term" to "5y")).expect(200)
        return id
    }

    @Test
    fun `an empty field asks, staff fill it in, and the benefit opens`() {
        val tech = newTechIn(AdminDemo.HYD); val id = bare(tech)
        val before = case(id, tech.token)
        assertTrue(before.no("gender") && before.no("age") && !before["birth_date_known"].asBoolean())
        for (code in listOf("MATERNITY", "EDU_SCHOLARSHIP")) assertEquals("details_missing", before.benefit(code)["reason_code"].asText(), code)

        put("/v1/workers/$id/case/person", tech.token, mapOf("gender" to "female", "age" to 31)).expect(204)
        post("/v1/workers/$id/case/family", tech.token, mapOf("name" to "Fakechild One", "relation" to "son", "age" to 9, "gender" to "male", "is_student" to true, "school_class" to "4")).expect(204)
        val after = case(id, tech.token)
        assertEquals("female", after["gender"].asText()); assertEquals(31, after["age"].asInt())
        assertEquals("Fakechild One", after["family"][0]["name"].asText()); assertEquals("4", after["family"][0]["school_class"].asText())
        assertEquals("active", after.benefit("MATERNITY")["state_chip"].asText()); assertEquals("worker", after.benefit("MATERNITY")["claim_for"].asText())
        assertEquals("active", after.benefit("EDU_SCHOLARSHIP")["state_chip"].asText())
        assertFalse(after.benefit("MATERNITY")["name"].asText().contains("PLACEHOLDER"))

        // a man of 63 is a man of 63, though the board takes nobody new at that age
        put("/v1/workers/$id/case/person", tech.token, mapOf("gender" to "male", "age" to 63)).expect(204)
        assertEquals("not_eligible", case(id, tech.token).benefit("MATERNITY")["state_chip"].asText())
        assertEquals("worker.age_declared", problemFields(put("/v1/workers/$id/case/person", tech.token, mapOf("age" to 12)).expect(422)).single().first)
        put("/v1/workers/$id/case/person", tech.token, mapOf("gender" to "robot")).expect(422)
        put("/v1/workers/$id/case/person", tech.token, mapOf("name" to "Fakename Written Right")).expect(204)
        assertEquals("Fakename Written Right", get("/v1/workers/$id", tech.token).expect(200).body()["full_name"].asText())
        // they want none of it any more, and somebody at the office writes it down
        assertEquals("never_asked", post("/v1/workers/$id/case/stop", tech.token).expect(409).body()["code"].asText())
        consent(tech, id, "benefit_tracking").expect(201)
        case(id, tech.token).let { assertFalse(it["stopped"].asBoolean()); assertTrue(it["tracked"].asBoolean()) }
        repeat(2) { post("/v1/workers/$id/case/stop", tech.token).expect(204) }
        case(id, tech.token).let { assertTrue(it["stopped"].asBoolean()); assertFalse(it["tracked"].asBoolean()) }
        post("/v1/workers/$id/case/stop", workerToken(id)).expect(403); post("/v1/workers/$id/case/stop", newTechIn().token).expect(404)
        put("/v1/workers/$id/case/person", tech.token, emptyMap<String, Any>()).expect(422)
        val exact = workerId(createWorker(tech))
        assertEquals("birth_date_known", put("/v1/workers/$exact/case/person", tech.token, mapOf("age" to 40)).expect(409).body()["code"].asText())

        val child = after["family"][0]["id"].asText()
        delete("/v1/workers/$id/case/family/$child", tech.token).expect(204)
        assertEquals(0, case(id, tech.token)["family"].size())
    }

    @Test
    fun `the office works a case in its own districts, sees initials without a reason, and nobody else gets in`() {
        val tech = newTechIn(AdminDemo.HYD); val id = bare(tech)
        val office = adminToken(Role.DISTRICT_COORDINATOR, AdminDemo.HYD)
        put("/v1/workers/$id/case/person", office, mapOf("gender" to "female")).expect(204)
        post("/v1/workers/$id/case/family", office, mapOf("name" to "Fakespouse Two", "relation" to "spouse", "age" to 34)).expect(204)
        put("/v1/workers/$id/case/nominee", office, mapOf("name" to "Fakespouse Two", "relation" to "spouse", "age" to 34)).expect(204)
        val short = case(id, office)
        assertTrue(short["masked"].asBoolean()); assertEquals("F*** T***", short["family"][0]["name"].asText()); assertEquals("F*** T***", short["nominees"][0]["name"].asText())
        assertEquals("Fakespouse Two", get("/v1/workers/$id/case", office, "reason" to "the family is here").expect(200).body()["nominees"][0]["name"].asText())

        for (stranger in listOf(adminToken(Role.DISTRICT_COORDINATOR, newRegion()), newTechIn().token)) {
            get("/v1/workers/$id/case", stranger).expect(404)
            put("/v1/workers/$id/case/person", stranger, mapOf("gender" to "male")).expect(404)
            put("/v1/workers/$id/case/death", stranger, mapOf("died_on" to todayInIndia().toString(), "certificate_seen" to true)).expect(404)
        }
        get("/v1/workers/$id/case", workerToken(id)).expect(403)
        put("/v1/workers/$id/case/death", workerToken(id), mapOf("died_on" to todayInIndia().toString(), "certificate_seen" to true)).expect(403)
    }

    @Test
    fun `after a death the nominee's claim can be made, and it can be taken back when it was the wrong worker`() {
        val tech = newTechIn(AdminDemo.HYD); val id = bare(tech); val office = adminToken(Role.DISTRICT_COORDINATOR, AdminDemo.HYD)
        val day = todayInIndia().minusDays(5).toString()
        fun died(on: String, seen: Boolean = true) = put("/v1/workers/$id/case/death", tech.token, mapOf("died_on" to on, "certificate_seen" to seen))
        put("/v1/workers/$id/case/nominee", tech.token, mapOf("name" to "Fakespouse Three", "relation" to "spouse", "age" to 40)).expect(204)
        val alive = case(id, tech.token)
        assertEquals("active", alive.benefit("DEATH_NATURAL")["state_chip"].asText()); assertTrue(alive.benefit("DEATH_NATURAL").no("claim_for"))
        died(day, seen = false).expect(422); died(todayInIndia().plusDays(1).toString()).expect(422)
        died(day).expect(204)
        assertEquals(1, auditCountFor("worker.deceased", id))
        val c = case(id, tech.token)
        assertEquals("deceased", c["status"].asText()); assertEquals(day, c["died_on"].asText())
        assertEquals("nominee", c.benefit("DEATH_NATURAL")["claim_for"].asText()); assertTrue(c.benefit("MARRIAGE_ASSISTANCE").no("claim_for"))
        assertEquals("nominee_chosen", put("/v1/workers/$id/case/nominee", tech.token, mapOf("name" to "Somebody Else", "relation" to "other", "age" to 50)).expect(409).body()["code"].asText())

        val nominee = c["nominees"][0]["id"].asText()
        for (r in listOf(post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Somebody Else", "relation" to "other", "age" to 50, "share_percent" to 10)),
            delete("/v1/workers/$id/nominees/$nominee?reason=changed", tech.token))) assertEquals("nominee_chosen", r.expect(409).body()["code"].asText())
        fun claim() = post("/v1/claims", tech.token, mapOf("worker_id" to id.toString(), "scheme_code" to "DEATH_NATURAL", "claimant_type" to "nominee", "claimant_id" to nominee))
        claim().expect(201)
        // the wrong worker: what was only started goes away with it
        delete("/v1/workers/$id/case/death", tech.token).expect(204)
        val back = case(id, tech.token)
        assertTrue(back.no("died_on")); assertEquals(0, back["claims"].size()); assertEquals("not_deceased", delete("/v1/workers/$id/case/death", tech.token).expect(409).body()["code"].asText())

        died(day).expect(204); recompute.recompute(id)
        val sent = claim().expect(201).body()
        patch("/v1/claims/${sent["id"].asText()}/status", tech.token, mapOf("version" to sent["version"].asInt(), "status" to "filed")).expect(200)
        assertEquals("claim_filed", delete("/v1/workers/$id/case/death", office).expect(409).body()["code"].asText())
        died(todayInIndia().minusDays(6).toString()).expect(204)        // the date can still be put right
        // the card's date still matters for the family, but it can't be after the death
        put("/v1/workers/$id/card", tech.token, mapOf("registration_no" to "ALOCSE/2024/777${id.toString().filter { it.isDigit() }.take(3)}", "approved_on" to todayInIndia().minusDays(1).toString())).expect(422)
        put("/v1/workers/$id/card", tech.token, mapOf("registration_no" to "ALOCSE/2024/777${id.toString().filter { it.isDigit() }.take(3)}", "approved_on" to todayInIndia().minusYears(3).toString())).expect(200)
    }

    @Test
    fun `what a worker starts on their phone waits on the list of staff until somebody takes it on`() {
        val tech = newTechIn(AdminDemo.HYD); val id = bare(tech); val office = adminToken(Role.DISTRICT_COORDINATOR, AdminDemo.HYD)
        owner.update("UPDATE worker SET gender = 'female', birth_year = ? WHERE id = ?", todayInIndia().year - 27, id)
        recompute.recompute(id)
        val mine = post("/v1/claims", workerToken(id), mapOf("scheme_code" to "MARRIAGE_ASSISTANCE")).expect(201).body()
        assertTrue(mine.no("worker_name"))
        fun waiting(token: String): List<JsonNode> = generateSequence(0) { it + 200 }.map { get("/v1/claims", token, "open" to "true", "limit" to "200", "offset" to "$it").expect(200).body() }
            .let { pages -> val out = mutableListOf<JsonNode>(); for (p in pages) { out += p["items"].toList(); if (!p["has_more"].asBoolean()) break }; out }
        for (staff in listOf(tech.token, office)) {
            val row = waiting(staff).single { it["id"] == mine["id"] }
            assertEquals("draft", row["status"].asText()); assertEquals("F*** T***", row["worker_name"].asText()); assertEquals("Hyderabad", row["worker_district"].asText())
            assertEquals("Marriage assistance", row["scheme_name"].asText())
        }
        assertTrue(waiting(newTechIn().token).none { it["id"] == mine["id"] })

        // it goes nowhere: taken off with a reason, and the benefit can be asked for again
        val path = "/v1/claims/${mine["id"].asText()}"
        delete(path, workerToken(id), "reason" to "changed my mind").expect(403)
        delete(path, tech.token, "reason" to "").expect(422)
        delete(path, tech.token, "reason" to "asked for twice").expect(204)
        assertTrue(waiting(tech.token).none { it["id"] == mine["id"] })
        val again = post("/v1/claims", tech.token, mapOf("worker_id" to id.toString(), "scheme_code" to "MARRIAGE_ASSISTANCE", "claimant_type" to "worker")).expect(201).body()
        patch("/v1/claims/${again["id"].asText()}/status", tech.token, mapOf("version" to 1, "status" to "filed")).expect(200)
        assertEquals("claim_not_draft", delete("/v1/claims/${again["id"].asText()}", tech.token, "reason" to "asked for twice").expect(422).body()["code"].asText())
    }

    @Test
    fun `each of two nominees claims their own share, and paid on the wrong claim can be put right`() {
        val tech = newTechIn(AdminDemo.HYD); val id = bare(tech); val office = adminToken(Role.DISTRICT_COORDINATOR, AdminDemo.HYD)
        for (n in listOf("Fakewife One", "Fakemother Two")) {
            post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to n, "relation" to if (n == "Fakewife One") "spouse" else "mother", "age" to 50, "share_percent" to 50)).expect(201)
        }
        put("/v1/workers/$id/case/death", tech.token, mapOf("died_on" to todayInIndia().minusDays(3).toString(), "certificate_seen" to true)).expect(204)
        fun death() = case(id, tech.token).benefit("DEATH_NATURAL")
        val both = death()["claim_nominees"].map { it.asText() }; assertEquals(2, both.size)
        fun claim(n: String) = post("/v1/claims", tech.token, mapOf("worker_id" to id.toString(), "scheme_code" to "DEATH_NATURAL", "claimant_type" to "nominee", "claimant_id" to n))
        val first = claim(both[0]).expect(201).body()["id"].asText()
        assertEquals("nominee", death()["claim_for"].asText()); assertEquals(listOf(both[1]), death()["claim_nominees"].map { it.asText() })
        assertEquals("claim_exists", claim(both[0]).expect(409).body()["code"].asText())
        val second = claim(both[1]).expect(201).body()["id"].asText()
        assertTrue(death().no("claim_for") && death().no("claim_nominees"))
        fun step(claim: String, to: String, vararg more: Pair<String, Any>) = patch("/v1/claims/$claim/status", office,
            mapOf("version" to get("/v1/claims/$claim", office).expect(200).body()["version"].asInt(), "status" to to) + more)
        for (s in listOf("filed", "under_review")) step(first, s).expect(200)
        step(first, "paid", "amount_inr" to 30000, "board_ref_no" to "SAMPLE-1").expect(200)
        assertEquals("claim_exists", claim(both[0]).expect(409).body()["code"].asText(), "paid once is paid")
        for (s in listOf("filed", "under_review")) step(second, s).expect(200)

        // it was the other one's money
        step(first, "under_review").expect(422)
        val back = step(first, "under_review", "reason" to "written down on the wrong claim").expect(200).body()
        assertEquals("under_review", back["status"].asText()); assertTrue(back.no("amount_inr"))
        assertEquals("claim_closed", step(second, "paid", "amount_inr" to 30000, "board_ref_no" to "SAMPLE-1").expect(200).let { step(second, "draft").expect(422) }.body()["code"].asText())
        step(first, "paid", "amount_inr" to 30000, "board_ref_no" to "SAMPLE-2").expect(200)
        assertEquals("claimed", death()["state_chip"].asText())
    }

    @Test
    fun `a new number signs the old phone out, a shared one is said, and none is possible`() {
        val tech = newTechIn(AdminDemo.HYD); val phone = randomPhone(); val id = workerId(createWorker(tech, workerBody(phone = phone)))
        fun set(who: UUID, vararg v: Pair<String, Any?>) = put("/v1/workers/$who/case/phone", tech.token, mapOf(*v))
        fun signedIn(who: UUID) = owner.queryForObject("SELECT count(*) FROM refresh_token WHERE subject_id = ? AND revoked_at IS NULL", Int::class.java, who)!!
        tokens.issueNewSession(AuthenticatedPrincipal(id, Role.WORKER)); assertEquals(1, signedIn(id))
        set(id, "phone" to phone).expect(204); assertEquals(1, signedIn(id), "the same number is no change")
        set(id, "phone" to "12").expect(422)
        val new = randomPhone(); set(id, "phone" to new).expect(204)
        assertEquals(0, signedIn(id)); assertEquals(new, get("/v1/workers/$id", tech.token).expect(200).body()["phone"].asText())

        // by the other way too
        tokens.issueNewSession(AuthenticatedPrincipal(id, Role.WORKER)); fun version() = get("/v1/workers/$id", tech.token).expect(200).body()["version"].asInt()
        patch("/v1/workers/$id", tech.token, mapOf("version" to version(), "phone" to new)).expect(200); assertEquals(1, signedIn(id), "the same number is no change")
        val newest = randomPhone(); patch("/v1/workers/$id", tech.token, mapOf("version" to version(), "phone" to newest)).expect(200); assertEquals(0, signedIn(id))
        set(id, "phone" to new).expect(204)

        val brother = workerId(createWorker(tech))
        assertEquals("duplicate_phone", set(brother, "phone" to new).expect(409).body()["code"].asText())
        set(brother, "phone" to new, "shared" to true).expect(204)
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM worker WHERE id IN (?, ?) AND phone_shared", Int::class.java, id, brother))
        set(brother).expect(204); assertTrue(get("/v1/workers/$brother", tech.token).expect(200).body().no("phone"))
        set(id, "phone" to randomPhone()).expect(204)
        put("/v1/workers/$id/case/phone", newTechIn().token, mapOf("phone" to randomPhone())).expect(404)
        put("/v1/workers/$id/case/phone", workerToken(id), mapOf("phone" to randomPhone())).expect(403)
    }
}
