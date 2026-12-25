package org.bocw.platform.enrollment

import java.util.UUID
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DataAccessException

class ConsentAndEnrollmentTest : EnrollmentTestBase() {
    @Autowired lateinit var rls: RlsTransactions
    @Autowired lateinit var events: DomainEvents

    private fun statusOf(id: UUID) = owner.queryForObject("SELECT status FROM worker WHERE id = ?", String::class.java, id)!!

    @Test
    fun `a worker cannot become active without both required consents (API)`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        val none = activate(tech, id).expect(422)
        assertEquals("consent_required", none.body()["code"].asText()); assertEquals(listOf("enrollment", "benefit_tracking"), none.body()["missing_purposes"].map { it.asText() })
        consent(tech, id, "enrollment").expect(201)
        assertEquals(listOf("benefit_tracking"), activate(tech, id).expect(422).body()["missing_purposes"].map { it.asText() })
        consent(tech, id, "research").expect(201)
        assertEquals("draft", statusOf(id))
        consent(tech, id, "benefit_tracking").expect(201)
        assertEquals("active", activate(tech, id).expect(200).body()["worker"]["status"].asText())
        assertEquals(setOf("benefit_tracking", "enrollment", "research"), get("/v1/workers/$id", tech.token).body()["consents"].map { it.asText() }.toSet())
    }

    @Test
    fun `the database refuses activation without consent even for the table owner`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        val e = assertThrows(DataAccessException::class.java) { owner.update("UPDATE worker SET status = 'active' WHERE id = ?", id) }
        assertTrue(e.message!!.contains("consent_required"))
        assertEquals("draft", statusOf(id))
        // a new row cannot start as active either
        val ex = assertThrows(DataAccessException::class.java) {
            owner.update("INSERT INTO worker (id, region_id, full_name_enc, status) VALUES (?, ?, ?, 'active')", UUID.randomUUID(), tech.region, byteArrayOf(1))
        }
        assertTrue(ex.message!!.contains("consent_required"))
        // a guardian consent for a minor dependant does not count; withdrawn consent does not count
        val dep = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Kid", "relation" to "son", "age" to 6)).expect(201).body()["dependant"]["id"].asText()
        listOf("enrollment", "benefit_tracking").forEach { consent(tech, id, it, mapOf("dependant_id" to dep)).expect(201) }
        assertThrows(DataAccessException::class.java) { owner.update("UPDATE worker SET status = 'active' WHERE id = ?", id) }
        giveConsents(tech, id)
        owner.update("UPDATE worker SET status = 'active' WHERE id = ?", id)
        assertEquals("active", statusOf(id))
        // an active worker cannot silently lose a required consent in the database either
        val e2 = assertThrows(DataAccessException::class.java) { owner.update("UPDATE consent SET withdrawn_at = now() WHERE worker_id = ? AND purpose = 'benefit_tracking' AND dependant_id IS NULL", id) }
        assertTrue(e2.message!!.contains("consent_required"))
        // the same through the application role under RLS
        assertThrows(DataIntegrityViolationException::class.java) {
            rls.run(RlsContext.system()) { jdbcUpdate("UPDATE worker SET status = 'draft' WHERE id = '$id'"); jdbcUpdate("UPDATE worker SET status = 'active' WHERE id = '$id' AND false"); jdbcUpdate("UPDATE consent SET deleted_at = now() WHERE worker_id = '$id' AND dependant_id IS NULL"); jdbcUpdate("UPDATE worker SET status = 'active' WHERE id = '$id'") }
        }
    }

    @Autowired lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate
    private fun jdbcUpdate(sql: String) = jdbc.update(sql)

    @Test
    fun `guardian consent is explicit and only for minors`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        val minor = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Kid", "relation" to "son", "age" to 6)).expect(201).body()["dependant"]["id"].asText()
        val adult = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Grown", "relation" to "son", "age" to 25)).expect(201).body()["dependant"]["id"].asText()
        val c = consent(tech, id, "enrollment", mapOf("dependant_id" to minor)).expect(201).body()
        assertEquals("guardian_for_minor", c["given_by"].asText()); assertEquals(minor, c["dependant_id"].asText())
        assertEquals("dependant_not_minor", consent(tech, id, "enrollment", mapOf("dependant_id" to adult)).expect(422).body()["code"].asText())
        assertTrue(problemFields(consent(tech, id, "enrollment", mapOf("dependant_id" to UUID.randomUUID())).expect(422)).any { it.second == "dependant.not_found" })
        assertTrue(get("/v1/workers/$id", tech.token).body()["consents"].isEmpty)
        // repeating the same consent is idempotent (200, no second row)
        val own = consent(tech, id, "enrollment").expect(201).body()
        assertEquals(own["id"].asText(), consent(tech, id, "enrollment").expect(200).body()["id"].asText())
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM consent WHERE worker_id = ? AND purpose = 'enrollment'", Int::class.java, id))
    }

    @Test
    fun `consent input is validated`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        val r = post("/v1/workers/$id/consents", tech.token, mapOf("purpose" to "marketing", "method" to "carrier_pigeon", "language" to "Telugu!", "given_at" to "2999-01-01T00:00:00Z")).expect(422)
        val fields = problemFields(r).map { it.first }.toSet()
        assertTrue(fields.containsAll(setOf("purpose", "method", "language", "notice_version", "given_at")), fields.toString())
        consent(tech, id, "enrollment", mapOf("evidence_key" to "consents/${UUID.randomUUID()}.jpg", "given_at" to "2026-01-05T10:00:00Z", "method" to "voice_recorded")).expect(201)
        assertEquals("voice_recorded", get("/v1/workers/$id/consents", tech.token).body()[0]["method"].asText())
    }

    @Test
    fun `withdrawing benefit_tracking returns an active worker to draft, research has no effect, enrollment cannot be withdrawn`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech)); giveConsents(tech, id)
        val research = consent(tech, id, "research").expect(201).body()["id"].asText()
        activate(tech, id).expect(200)
        val w1 = post("/v1/workers/$id/consents/$research/withdraw", tech.token).expect(200).body()
        assertEquals("active", w1["worker_status"].asText()); assertTrue(w1["consent"]["withdrawn_at"].asText().isNotEmpty())
        post("/v1/workers/$id/consents/$research/withdraw", tech.token).expect(200)   // idempotent
        val consents = get("/v1/workers/$id/consents", tech.token).body()
        val enrollment = consents.first { it["purpose"].asText() == "enrollment" }["id"].asText()
        val tracking = consents.first { it["purpose"].asText() == "benefit_tracking" }["id"].asText()
        assertEquals("withdrawal_not_supported", post("/v1/workers/$id/consents/$enrollment/withdraw", tech.token).expect(409).body()["code"].asText())
        val w2 = post("/v1/workers/$id/consents/$tracking/withdraw", tech.token).expect(200).body()
        assertEquals("draft", w2["worker_status"].asText()); assertEquals("draft", statusOf(id))
        assertEquals(listOf("enrollment"), get("/v1/workers/$id", tech.token).body()["consents"].map { it.asText() })
        assertEquals("consent_required", activate(tech, id).expect(422).body()["code"].asText())
        consent(tech, id, "benefit_tracking", mapOf("notice_version" to "v2")).expect(201)
        activate(tech, id).expect(200)
        assertTrue(jobCount(id) >= 1)
        // yes to two versions of the notice: one no ends both
        val newer = consent(tech, id, "benefit_tracking", mapOf("notice_version" to "v3")).expect(201).body()["id"].asText()
        post("/v1/workers/$id/consents/$newer/withdraw", tech.token).expect(200)
        assertEquals(listOf("enrollment"), get("/v1/workers/$id", tech.token).body()["consents"].map { it.asText() })
    }

    // ---------------------------------------------------------------- enrollment

    @Test
    fun `enrollment fees and terms are validated through MembershipPolicy`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        assertTrue(problemFields(post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "5y", "membership_fee_inr" to 12)).expect(422)).any { it.second == "fees.invalid_combination" })
        assertTrue(problemFields(post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y", "registration_fee_inr" to 100)).expect(422)).any { it.second == "fees.invalid_combination" })
        assertTrue(problemFields(post("/v1/workers/$id/enrollments", tech.token, mapOf("registration_fee_inr" to 7)).expect(422)).any { it.second == "fees.invalid_combination" })
        assertTrue(problemFields(post("/v1/workers/$id/enrollments", tech.token, emptyMap<String, Any>()).expect(422)).any { it.second == "term.required" })
        assertTrue(problemFields(post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "3y")).expect(422)).any { it.second == "term.invalid" })
        assertTrue(problemFields(post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y", "board" to "KA-BOCW")).expect(422)).any { it.second == "board.unsupported" })
        assertTrue(problemFields(post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y", "documents_attached" to listOf("passport"))).expect(422)).any { it.second == "documents_attached.invalid" })
        // fees may be given instead of the term
        val e = post("/v1/workers/$id/enrollments", tech.token, mapOf("registration_fee_inr" to 50, "membership_fee_inr" to 60, "documents_attached" to listOf("photos", "aadhaar"), "signature_type" to "signature",
            "declared_place" to "Hyderabad", "declared_on" to today().minusDays(1).toString())).expect(201).body()["enrollment"]
        assertEquals("5y", e["membership_term"].asText()); assertEquals("captured", e["status"].asText()); assertEquals("TS-BOCWWB", e["board"].asText())
        assertEquals("Hyderabad", e["declared_place"].asText()); assertEquals(listOf("photos", "aadhaar"), e["documents_attached"].map { it.asText() })
        assertEquals("enrollment_exists", post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(409).body()["code"].asText())
        assertEquals(1, get("/v1/workers/$id/enrollments", tech.token).body().size())
    }

    @Test
    fun `status machine records office numbers and approval computes validity and queues an eligibility job`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        val e0 = post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "5y")).expect(201).body()["enrollment"]
        val eid = e0["id"].asText(); var v = e0["version"].asInt()
        fun p(body: Map<String, Any?>) = patch("/v1/enrollments/$eid", tech.token, body + ("version" to v))
        assertEquals("invalid_transition", p(mapOf("status" to "approved")).expect(409).body()["code"].asText())
        val sub = p(mapOf("status" to "submitted", "application_no" to "APP-2026-001", "acknowledgement_no" to "ACK-77")).expect(200).body()["enrollment"]; v = sub["version"].asInt()
        assertEquals("submitted", sub["status"].asText()); assertEquals("APP-2026-001", sub["application_no"].asText()); assertEquals("ACK-77", sub["acknowledgement_no"].asText())
        assertNull(sub["enrolled_on"])
        // stale version
        patch("/v1/enrollments/$eid", tech.token, mapOf("version" to v - 1, "registration_no" to "R1")).expect(409)
        val approved = p(mapOf("status" to "approved", "registration_no" to "REG-9", "enrolled_on" to "2026-02-01")).expect(200).body()["enrollment"]; v = approved["version"].asInt()
        assertEquals("approved", approved["status"].asText()); assertEquals("2026-02-01", approved["enrolled_on"].asText())
        assertEquals("2031-02-01", approved["valid_until"].asText()); assertEquals("2031-01-02", approved["renewal_due_on"].asText())
        assertEquals("invalid_transition", p(mapOf("status" to "submitted")).expect(409).body()["code"].asText())
        // eligibility recompute is queued once for the worker, however many changes happened (dedupe)
        assertEquals(1, jobCount(id)); assertEquals(1, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND dedupe_key = ?", Int::class.java, "eligibility:$id"))
        val payload = owner.queryForObject("SELECT payload::text FROM job WHERE kind = 'eligibility_recompute' AND dedupe_key = ? AND status = 'queued'", String::class.java, "eligibility:$id")!!
        assertTrue(payload.contains(id.toString())); assertTrue(payload.contains("reason"))
        // lapse: the active worker lapses with the last approved enrollment
        giveConsents(tech, id); activate(tech, id).expect(200)
        p(mapOf("status" to "lapsed")).expect(200)
        assertEquals("lapsed", statusOf(id))
        post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201)   // a new application is possible after lapsing
    }

    @Test
    fun `approval needs an office number, rejection is final, duplicate application numbers conflict, one year term`() {
        val tech = newTechIn(); val a = workerId(createWorker(tech)); val b = workerId(createWorker(tech))
        val ea = post("/v1/workers/$a/enrollments", tech.token, mapOf("membership_term" to "1y", "application_no" to "APP-DUP-1")).expect(201).body()["enrollment"]
        assertEquals("application_no_in_use", post("/v1/workers/$b/enrollments", tech.token, mapOf("membership_term" to "1y", "application_no" to "APP-DUP-1")).expect(409).body()["code"].asText())
        val eb = post("/v1/workers/$b/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201).body()["enrollment"]
        val sub = patch("/v1/enrollments/${eb["id"].asText()}", tech.token, mapOf("version" to eb["version"].asInt(), "status" to "submitted")).expect(200).body()["enrollment"]
        assertTrue(problemFields(patch("/v1/enrollments/${eb["id"].asText()}", tech.token, mapOf("version" to sub["version"].asInt(), "status" to "approved")).expect(422)).any { it.second == "office_number.required" })
        assertEquals("application_no_in_use", patch("/v1/enrollments/${eb["id"].asText()}", tech.token, mapOf("version" to sub["version"].asInt(), "application_no" to "APP-DUP-1")).expect(409).body()["code"].asText())
        val rej = patch("/v1/enrollments/${eb["id"].asText()}", tech.token, mapOf("version" to sub["version"].asInt(), "status" to "rejected")).expect(200).body()["enrollment"]
        assertEquals("rejected", rej["status"].asText())
        assertEquals("invalid_transition", patch("/v1/enrollments/${eb["id"].asText()}", tech.token, mapOf("version" to rej["version"].asInt(), "status" to "submitted")).expect(409).body()["code"].asText())
        // 1y approval on a leap day rolls to 28 Feb
        val s = patch("/v1/enrollments/${ea["id"].asText()}", tech.token, mapOf("version" to ea["version"].asInt(), "status" to "submitted")).expect(200).body()["enrollment"]
        val ap = patch("/v1/enrollments/${ea["id"].asText()}", tech.token, mapOf("version" to s["version"].asInt(), "status" to "approved", "enrolled_on" to "2024-02-29")).expect(200).body()["enrollment"]
        assertEquals("2025-02-28", ap["valid_until"].asText()); assertEquals("2025-01-29", ap["renewal_due_on"].asText())
        assertEquals(404, get("/v1/enrollments/${UUID.randomUUID()}", tech.token).status())
    }

    @Test
    fun `domain events are a transactional outbox and refuse to run outside a transaction`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        owner.update("DELETE FROM job WHERE kind = 'eligibility_recompute' AND payload->>'worker_id' = ?", id.toString())
        assertThrows(IllegalStateException::class.java) { events.eligibilityRecompute(id, "test.outside") }
        assertThrows(RuntimeException::class.java) { rls.run(RlsContext.system()) { events.eligibilityRecompute(id, "test.rolled_back"); throw RuntimeException("boom") } }
        assertEquals(0, jobCount(id))
        rls.run(RlsContext.system()) { events.eligibilityRecompute(id, "test.committed"); events.eligibilityRecompute(id, "test.again") }
        assertEquals(1, jobCount(id))
        assertFalse(owner.queryForObject("SELECT payload::text FROM job WHERE kind = 'eligibility_recompute' AND payload->>'worker_id' = ?", String::class.java, id.toString())!!.contains("name"))
    }
}
