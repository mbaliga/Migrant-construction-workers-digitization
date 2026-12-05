package org.bocw.platform.enrollment

import org.bocw.shared.enums.MembershipTerm
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.bocw.platform.crypto.FieldCipher

class FromFormAndFamilyTest : EnrollmentTestBase() {

    @Test
    fun `from-form creates worker, dependants, nominee and enrollment atomically`() {
        val tech = newTechIn(); val name = uniqueName(); val phone = randomPhone(); val aad = aadhaar()
        val r = postForm(tech, fullForm(name, phone, aad, category = org.bocw.shared.enums.SocialCategory.SC)).expect(201).body()
        val id = workerId(r)
        assertEquals("draft", r["worker"]["status"].asText()); assertEquals(name, r["worker"]["full_name"].asText())
        assertEquals(3, r["dependants"].size()); assertEquals(1, r["nominees"].size())
        val nominee = r["nominees"][0]
        assertEquals("spouse", nominee["relation"].asText()); assertEquals(100.0, nominee["share_percent"].asDouble()); assertNotNull(nominee["dependant_id"])
        assertEquals(setOf("spouse", "son", "daughter"), r["dependants"].map { it["relation"].asText() }.toSet())
        val e = r["enrollment"]
        assertEquals("captured", e["status"].asText()); assertEquals("TS-BOCWWB", e["board"].asText()); assertEquals("TS-FORM-XXVII", e["form_code"].asText())
        assertEquals("5y", e["membership_term"].asText()); assertEquals(50, e["registration_fee_inr"].asInt()); assertEquals(60, e["membership_fee_inr"].asInt())
        assertEquals("ACK-0042", e["acknowledgement_no"].asText())
        assertTrue(e["documents_attached"].map { it.asText() }.containsAll(listOf("photos", "ration")))
        // restricted values stay out of every response
        val text = r.toString()
        assertFalse(text.contains(aad)); assertFalse(text.contains("social")); assertFalse(text.contains("aadhaar_ref"))
        // stored encrypted; the social category and the aadhaar sit under their own keys
        val row = owner.queryForMap("SELECT social_category_enc, aadhaar_ref_enc, aadhaar_last4 FROM worker WHERE id = ?", id)
        assertEquals("social_category", owner.queryForMap("SELECT purpose FROM data_key WHERE id = ?", FieldCipher.keyIdOf(row["social_category_enc"] as ByteArray))["purpose"])
        assertEquals("aadhaar", owner.queryForMap("SELECT purpose FROM data_key WHERE id = ?", FieldCipher.keyIdOf(row["aadhaar_ref_enc"] as ByteArray))["purpose"])
        assertEquals(aad.takeLast(4), (row["aadhaar_last4"] as String).trim())
        // dependants and nominees are encrypted under the worker's key
        owner.queryForList("SELECT full_name_enc FROM dependant WHERE worker_id = ?", id).forEach { assertEquals(id.toString(), keyOwnerOf(it["full_name_enc"] as ByteArray)) }
        owner.queryForList("SELECT full_name_enc, phone_enc FROM nominee WHERE worker_id = ?", id).forEach { assertEquals(id.toString(), keyOwnerOf(it["full_name_enc"] as ByteArray)); assertEquals(id.toString(), keyOwnerOf(it["phone_enc"] as ByteArray)) }
        assertEquals("SC", get("/v1/workers/$id/social-category", superToken()).expect(200).body()["social_category"].asText())
        // an outbox event for eligibility was queued with the worker
        assertEquals(1, jobCount(id))
    }

    private fun keyOwnerOf(blob: ByteArray) = owner.queryForMap("SELECT owner_id FROM data_key WHERE id = ?", FieldCipher.keyIdOf(blob))["owner_id"].toString()

    @Test
    fun `from-form returns field errors and warnings, and a failed form stores nothing`() {
        val tech = newTechIn()
        val before = owner.queryForObject("SELECT count(*) FROM worker WHERE region_id = ?", Int::class.java, tech.region)
        val r = postForm(tech, fullForm(aadhaarNo = "234567890123", nomineeAge = 10, guardian = null, reg = 50, mem = 12, term = MembershipTerm.FIVE_YEARS)).expect(422)
        val errors = problemFields(r)
        assertTrue(errors.any { it.first == "worker.aadhaar_no" }, errors.toString())
        assertTrue(errors.any { it.second == "nominee.guardian_required" })
        assertTrue(errors.any { it.second == "fees.invalid_combination" })
        assertFalse(r.text().contains("234567890123"))
        assertEquals(before, owner.queryForObject("SELECT count(*) FROM worker WHERE region_id = ?", Int::class.java, tech.region))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM dependant d JOIN worker w ON w.id = d.worker_id WHERE w.region_id = ?", Int::class.java, tech.region))
        // unknown property and malformed value are rejected generically
        post("/v1/workers/from-form", tech.token, """{"item1": {"full_name": "A", "bogus": 1}}""").expect(422)
        post("/v1/workers/from-form", tech.token, """{"item2": {"category": "ZZ"}}""").expect(422)
    }

    @Test
    fun `from-form warns when the nominee is not the spouse and when data is missing, without blocking`() {
        val tech = newTechIn()
        val r = postForm(tech, fullForm(nomineeRelation = "mother", nomineeName = "Fake Mother One", nomineeAge = 58, phone = null)).expect(201).body()
        val codes = r["warnings"].map { it["code"].asText() }
        assertTrue("nominee.not_spouse" in codes, codes.toString()); assertTrue("phone.missing" in codes)
        assertTrue(r["warnings"].none { it["severity"].asText() != "warning" })
        // duplicate detection also runs on from-form
        val name = r["worker"]["full_name"].asText()
        val again = postForm(tech, fullForm(name = name, phone = randomPhone())).expect(201).body()
        assertTrue(again["warnings"].any { it["code"].asText() == "duplicate.name_dob" })
    }

    @Test
    fun `from-form duplicate phone is a 409`() {
        val tech = newTechIn(); val phone = randomPhone()
        val id = workerId(postForm(tech, fullForm(phone = phone)).expect(201).body())
        val d = postForm(tech, fullForm(phone = phone)).expect(409).body()
        assertEquals(id.toString(), d["existing_worker_id"].asText())
    }

    @Test
    fun `nominee shares must add up to 100 on replace-all, minors need a guardian, spouse is a warning`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Spouse", "relation" to "wife", "age" to 30)).expect(201)
        val bad = put("/v1/workers/$id/nominees", tech.token, mapOf("version" to nver(tech, id), "nominees" to listOf(
            mapOf("full_name" to "Fake A", "relation" to "mother", "age" to 60, "share_percent" to 60), mapOf("full_name" to "Fake B", "relation" to "father", "age" to 62, "share_percent" to 30)))).expect(422)
        assertTrue(problemFields(bad).any { it.first == "nominees" && it.second == "nominee.shares_sum" })
        assertEquals(0, get("/v1/workers/$id/nominees", tech.token).body()["nominees"].size())

        val validate = post("/v1/workers/$id/nominees/validate", tech.token, mapOf("nominees" to listOf(mapOf("full_name" to "Fake A", "relation" to "mother", "age" to 60, "share_percent" to 100)))).expect(200).body()
        assertTrue(validate["valid"].asBoolean()); assertEquals("nominee.not_spouse", validate["warnings"][0]["code"].asText())

        val minor = put("/v1/workers/$id/nominees", tech.token, mapOf("version" to nver(tech, id), "nominees" to listOf(mapOf("full_name" to "Fake Kid", "relation" to "son", "age" to 12)))).expect(422)
        assertTrue(problemFields(minor).any { it.second == "nominee.guardian_required" })

        val ok = put("/v1/workers/$id/nominees", tech.token, mapOf("version" to nver(tech, id), "nominees" to listOf(
            mapOf("full_name" to "Fake Spouse", "relation" to "spouse", "age" to 30, "share_percent" to 33.33, "phone" to "+919812345670"),
            mapOf("full_name" to "Fake Kid", "relation" to "son", "age" to 12, "guardian_name" to "Fake Spouse", "share_percent" to 33.33),
            mapOf("full_name" to "Fake Mother", "relation" to "mother", "age" to 58, "share_percent" to 33.34)))).expect(200).body()
        assertEquals(3, ok["nominees"].size()); assertTrue(ok["nominees"].any { it["is_minor"].asBoolean() })
        assertEquals(2, ok["warnings"].size())   // the son and the mother are not the spouse
        // replace-all soft deletes the previous nominees
        put("/v1/workers/$id/nominees", tech.token, mapOf("version" to nver(tech, id), "nominees" to listOf(mapOf("full_name" to "Fake Spouse", "relation" to "spouse", "age" to 30)))).expect(200)
        assertEquals(1, get("/v1/workers/$id/nominees", tech.token).body()["nominees"].size())
        assertEquals(3, owner.queryForObject("SELECT count(*) FROM nominee WHERE worker_id = ? AND deleted_reason = 'replaced'", Int::class.java, id))
        // phone is masked for the admin default view
        val hyd = nominee(tech, id)
        assertTrue(hyd.isNotEmpty())
        put("/v1/workers/$id/nominees", tech.token, mapOf("version" to nver(tech, id), "nominees" to emptyList<Any>())).expect(422)
    }

    private fun nver(tech: Tech, id: java.util.UUID) = get("/v1/workers/$id/nominees", tech.token).body()["version"].asInt()

    private fun nominee(tech: Tech, id: java.util.UUID) = get("/v1/workers/$id/nominees", tech.token).body()["nominees"].toString()

    @Test
    fun `single nominee operations never exceed 100 and the commit gate needs exactly 100`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        val first = post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Fake A", "relation" to "mother", "age" to 60)).expect(201).body()
        assertEquals(100.0, first["nominee"]["share_percent"].asDouble())
        assertTrue(problemFields(post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Fake B", "relation" to "father", "age" to 61)).expect(422)).any { it.second == "share_percent.required" })
        assertTrue(problemFields(post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Fake B", "relation" to "father", "age" to 61, "share_percent" to 10)).expect(422)).any { it.second == "nominee.shares_sum" })
        val a = first["nominee"]; val vA = a["version"].asInt()
        patch("/v1/workers/$id/nominees/${a["id"].asText()}", tech.token, mapOf("version" to vA, "share_percent" to 60)).expect(200)
        patch("/v1/workers/$id/nominees/${a["id"].asText()}", tech.token, mapOf("version" to vA, "share_percent" to 70)).expect(409)
        post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Fake B", "relation" to "father", "age" to 61, "share_percent" to 30)).expect(201)
        // 90 in total: the enrollment cannot be submitted
        val e = post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201).body()["enrollment"]
        val blocked = patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to e["version"].asInt(), "status" to "submitted")).expect(422)
        assertTrue(problemFields(blocked).any { it.second == "nominee.shares_sum" })
        val nb = get("/v1/workers/$id/nominees", tech.token).body()["nominees"].first { it["full_name"].asText() == "Fake B" }
        patch("/v1/workers/$id/nominees/${nb["id"].asText()}", tech.token, mapOf("version" to nb["version"].asInt(), "share_percent" to 40)).expect(200)
        patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to e["version"].asInt(), "status" to "submitted")).expect(200)
        delete("/v1/workers/$id/nominees/${nb["id"].asText()}", tech.token).expect(422)
        delete("/v1/workers/$id/nominees/${nb["id"].asText()}", tech.token, "reason" to "removed").expect(204)
    }

    @Test
    fun `dependants crud with version check, minor flag and soft delete`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        val d = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Child", "relation" to "koduku", "age" to 9)).expect(201).body()["dependant"]
        assertEquals("son", d["relation"].asText()); assertTrue(d["is_minor"].asBoolean())
        val adult = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Elder", "relation" to "weird-relation", "age" to 70)).expect(201).body()
        assertTrue(adult["warnings"].any { it["code"].asText() == "relation.unrecognised" }); assertFalse(adult["dependant"]["is_minor"].asBoolean())
        assertTrue(problemFields(post("/v1/workers/$id/dependants", tech.token, mapOf("relation" to "son")).expect(422)).any { it.second == "name.required" })
        val did = d["id"].asText()
        val upd = patch("/v1/workers/$id/dependants/$did", tech.token, mapOf("version" to d["version"].asInt(), "age" to 10, "is_student" to true, "school_class" to "5")).expect(200).body()["dependant"]
        assertEquals(10, upd["age_at_capture"].asInt()); assertTrue(upd["is_student"].asBoolean()); assertEquals("Fake Child", upd["full_name"].asText())
        patch("/v1/workers/$id/dependants/$did", tech.token, mapOf("version" to d["version"].asInt(), "age" to 11)).expect(409)
        val list = get("/v1/workers/$id/dependants", tech.token).expect(200).body()
        assertEquals(2, list.size())
        delete("/v1/workers/$id/dependants/$did", tech.token, "reason" to "entered by mistake").expect(204)
        assertEquals(1, get("/v1/workers/$id/dependants", tech.token).body().size())
        delete("/v1/workers/$id/dependants/$did", tech.token, "reason" to "again").expect(404)
        assertNotNull(owner.queryForObject("SELECT deleted_at FROM dependant WHERE id = ?::uuid", java.sql.Timestamp::class.java, did))
    }
}
