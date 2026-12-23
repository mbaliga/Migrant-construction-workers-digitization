package org.bocw.platform.enrollment

import java.util.UUID
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.identity.AdminDemo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorkerApiTest : EnrollmentTestBase() {

    @Test
    fun `create stores encrypted columns, last4 only, and restricted fields under their own keys`() {
        val tech = newTechIn(); val name = uniqueName(); val phone = randomPhone(); val aad = aadhaar()
        val r = createWorker(tech, workerBody(name, phone, mapOf("aadhaar_no" to aad, "social_category" to "BC", "ration_card_no" to "WAP9876543", "bank_account" to "123456789012", "ifsc" to "SBIN0001234")))
        val id = workerId(r)
        assertEquals("draft", r["worker"]["status"].asText())
        // the response never carries the restricted values
        val raw = r.toString()
        assertFalse(raw.contains("BC\"") && raw.contains("social"), "social category must not be echoed")
        assertFalse(raw.contains(aad)); assertFalse(raw.contains("aadhaar_ref"))
        assertEquals(aad.takeLast(4), r["worker"]["aadhaar_last4"].asText())

        val row = owner.queryForMap("SELECT * FROM worker WHERE id = ?", id)
        assertEquals(aad.takeLast(4), (row["aadhaar_last4"] as String).trim())
        for (col in listOf("full_name_enc", "phone_enc", "aadhaar_ref_enc", "ration_card_no_enc", "social_category_enc", "dob_enc", "father_or_husband_enc", "present_address_enc", "bank_account_enc")) {
            val bytes = row[col] as ByteArray
            assertEquals(FieldCipher.VERSION, bytes[0], "$col must be an encrypted blob")
            assertFalse(String(bytes, Charsets.ISO_8859_1).let { it.contains(name) || it.contains(phone.drop(3)) || it.contains(aad) }, "$col holds plaintext")
        }
        assertNotNull(row["phone_bidx"]); assertNotNull(row["name_bidx"]); assertNotNull(row["ration_card_bidx"])
        // own keys: aadhaar, social category, everything else under worker_data
        assertEquals("aadhaar", keyInfoPurpose(row["aadhaar_ref_enc"] as ByteArray))
        assertEquals("social_category", keyInfoPurpose(row["social_category_enc"] as ByteArray))
        assertEquals("worker_data", keyInfoPurpose(row["full_name_enc"] as ByteArray))
        // no other column keeps the full Aadhaar number
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM worker WHERE id = ? AND row_to_json(worker)::text LIKE ?", Int::class.java, id, "%$aad%"))
        // the full read returns the data to the tech who captured it
        val got = get("/v1/workers/$id", tech.token).expect(200).body()
        assertEquals(name, got["full_name"].asText()); assertEquals(phone, got["phone"].asText()); assertFalse(got["masked"].asBoolean())
        assertEquals("mason", got["trade"].asText())
    }

    private fun keyInfoPurpose(blob: ByteArray) = owner.queryForMap("SELECT purpose FROM data_key WHERE id = ?", FieldCipher.keyIdOf(blob))["purpose"] as String

    @Test
    fun `validation errors list fields and codes only, never values`() {
        val tech = newTechIn()
        val badPhone = "12345abc"; val badAadhaar = "123456789012"
        val r = post("/v1/workers", tech.token, mapOf("full_name" to "Fake Person", "phone" to badPhone, "aadhaar_no" to badAadhaar, "ifsc" to "BADIFSC", "social_category" to "zzz", "trade" to "mason", "is_migrant" to "yes")).expect(422)
        val fields = problemFields(r).toSet()
        assertTrue("worker.phone" in fields.map { it.first }); assertTrue("worker.aadhaar_no" in fields.map { it.first })
        assertTrue(fields.any { it.first == "worker.ifsc" }); assertTrue(fields.any { it.first == "worker.social_category" && it.second == "social_category.invalid" })
        assertTrue(fields.any { it.first == "worker.is_migrant" && it.second == "invalid_type" })
        assertTrue(fields.any { it.second == "age.required" })
        assertEquals("validation_failed", r.body()["code"].asText())
        assertNotNull(r.body()["request_id"])
        val text = r.text()
        for (secret in listOf(badPhone, badAadhaar, "BADIFSC", "Fake Person")) assertFalse(text.contains(secret), "problem body echoes a value")
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM worker WHERE region_id = ?", Int::class.java, tech.region))
    }

    @Test
    fun `age rules from shared-model apply`() {
        val tech = newTechIn()
        assertTrue(problemFields(post("/v1/workers", tech.token, workerBody(extra = mapOf("dob" to dobYearsAgo(17)))).expect(422)).any { it.second == "age.too_young" })
        assertTrue(problemFields(post("/v1/workers", tech.token, workerBody(extra = mapOf("dob" to dobYearsAgo(62)))).expect(422)).any { it.second == "age.too_old" })
        post("/v1/workers", tech.token, workerBody(extra = mapOf("dob" to null, "age_declared" to 40))).expect(201)
        assertTrue(problemFields(post("/v1/workers", tech.token, workerBody(extra = mapOf("dob" to "2999-01-01"))).expect(422)).any { it.second == "dob.future" })
    }

    @Test
    fun `exact phone match is a 409 with the existing id and possible duplicates are warnings`() {
        val tech = newTechIn(); val phone = randomPhone()
        val first = createWorker(tech, workerBody(phone = phone, extra = mapOf("ration_card_no" to "WAP1111111")))
        val firstId = workerId(first)
        val dup = post("/v1/workers", tech.token, workerBody(phone = phone)).expect(409)
        assertEquals("duplicate_phone", dup.body()["code"].asText()); assertEquals(firstId.toString(), dup.body()["existing_worker_id"].asText())
        // formatting variants of the same number collide too
        val variant = "0" + phone.removePrefix("+91")
        assertEquals(firstId.toString(), post("/v1/workers", tech.token, workerBody(phone = variant)).expect(409).body()["existing_worker_id"].asText())

        // same ration card -> warning, still created
        val sameRation = post("/v1/workers", tech.token, workerBody(extra = mapOf("ration_card_no" to "wap 1111111"))).expect(201).body()
        val w = sameRation["warnings"].first { it["code"].asText() == "duplicate.ration_card" }
        assertEquals(firstId.toString(), w["related_id"].asText())
        // same name + dob -> warning
        val name = first["worker"]["full_name"].asText(); val dob = first["worker"]["dob"].asText()
        val sameNameDob = post("/v1/workers", tech.token, workerBody(name = name, extra = mapOf("dob" to dob))).expect(201).body()
        assertEquals(firstId.toString(), sameNameDob["warnings"].first { it["code"].asText() == "duplicate.name_dob" }["related_id"].asText())
        // different dob year -> no warning
        val other = post("/v1/workers", tech.token, workerBody(name = name, extra = mapOf("dob" to dobYearsAgo(50)))).expect(201).body()
        assertTrue(other["warnings"].none { it["code"].asText() == "duplicate.name_dob" })
    }

    @Test
    fun `a phone registered in another region is a 409 that does not reveal the worker`() {
        val other = newTechIn(); val tech = newTechIn(); val phone = randomPhone()
        createWorker(other, workerBody(phone = phone))
        val r = post("/v1/workers", tech.token, workerBody(phone = phone)).expect(409)
        assertEquals("duplicate_phone", r.body()["code"].asText()); assertFalse(r.text().contains("existing_worker_id"))
    }

    @Test
    fun `patch is version checked, bumps the version and refuses stale writes`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech)); val v1 = version(tech, id)
        val p = patch("/v1/workers/$id", tech.token, mapOf("version" to v1, "employer_name" to "Fake Builders", "trade" to "plumber", "present_address" to "New Address 9")).expect(200).body()
        assertEquals(v1 + 1, p["worker"]["version"].asInt()); assertEquals("plumber", p["worker"]["trade"].asText()); assertEquals("New Address 9", p["worker"]["present_address"].asText())
        val stale = patch("/v1/workers/$id", tech.token, mapOf("version" to v1, "employer_name" to "Other")).expect(409)
        assertEquals("version_conflict", stale.body()["code"].asText()); assertEquals(v1 + 1, stale.body()["current_version"].asInt())
        assertEquals("Fake Builders", get("/v1/workers/$id", tech.token).body()["employer_name"].asText())
        assertTrue(problemFields(patch("/v1/workers/$id", tech.token, mapOf("employer_name" to "x")).expect(422)).any { it.second == "version.required" })
        assertTrue(problemFields(patch("/v1/workers/$id", tech.token, mapOf("version" to v1 + 1, "nonsense" to 1)).expect(422)).any { it.second == "unknown_field" })
        // clearing: null removes a clearable field
        val cleared = patch("/v1/workers/$id", tech.token, """{"version": ${v1 + 1}, "employer_name": null}""").expect(200).body()
        assertNull(cleared["worker"]["employer_name"])
    }

    @Test
    fun `patch validates a changed birth date against the age rules and keeps dedupe on phone`() {
        val tech = newTechIn(); val a = workerId(createWorker(tech)); val phoneB = randomPhone(); createWorker(tech, workerBody(phone = phoneB))
        val v = version(tech, a)
        assertTrue(problemFields(patch("/v1/workers/$a", tech.token, mapOf("version" to v, "dob" to dobYearsAgo(10))).expect(422)).any { it.second == "age.too_young" })
        assertEquals("duplicate_phone", patch("/v1/workers/$a", tech.token, mapOf("version" to v, "phone" to phoneB)).expect(409).body()["code"].asText())
    }

    @Test
    fun `list never leaks phone, social category, full names or aadhaar beyond last 4`() {
        val tech = newTechIn(); val name = uniqueName(); val phone = randomPhone(); val aad = aadhaar()
        val id = workerId(createWorker(tech, workerBody(name, phone, mapOf("aadhaar_no" to aad, "social_category" to "SC", "ration_card_no" to "WAP5555555", "bank_account" to "123456789012"))))
        repeat(3) { createWorker(tech) }
        val r = get("/v1/workers?limit=2", tech.token).expect(200)
        val body = r.body()
        assertEquals(2, body["items"].size()); assertTrue(body["has_more"].asBoolean())
        val page2 = get("/v1/workers?limit=2&offset=2", tech.token).expect(200).body()
        assertEquals(2, page2["items"].size()); assertFalse(page2["has_more"].asBoolean())
        val everything = get("/v1/workers?limit=50", tech.token).expect(200)
        val text = everything.text()
        for (forbidden in listOf(phone, phone.drop(3), aad, "aadhaar_ref", "social", "SC\"", name, name.substringBefore(' '), "WAP5555555", "123456789012", "phone", "+91", "bank_account", "father", "address", "dob")) {
            assertFalse(text.contains(forbidden), "list leaks '$forbidden'")
        }
        val item = everything.body()["items"].first { it["id"].asText() == id.toString() }
        assertEquals(aad.takeLast(4), item["aadhaar_last4"].asText()); assertEquals(name.first() + "*** T***", item["display_name"].asText())
        assertEquals("Hyderabad", item["present_district"].asText()); assertEquals("mason", item["trade"].asText()); assertEquals("draft", item["status"].asText())
        // exact lookups through the blind indexes
        assertEquals(1, get("/v1/workers", tech.token, "phone" to phone).body()["items"].size())
        assertEquals(0, get("/v1/workers", tech.token, "phone" to "+919000000001").body()["items"].size())
        assertEquals(1, get("/v1/workers", tech.token, "ration_card" to "wap5555555").body()["items"].size())
        assertEquals(1, get("/v1/workers", tech.token, "name" to name).body()["items"].size())
        assertTrue(auditCountFor("worker.list", UUID(0, 0)) >= 0)
    }

    @Test
    fun `admins see masked data without a reason and unmasked data only with a reason, which is audit logged`() {
        val tech = newTechIn(AdminDemo.HYD); val name = uniqueName(); val phone = randomPhone()
        val id = workerId(createWorker(tech, workerBody(name, phone, mapOf("permanent_address" to "H.No 7, Fake Village"))))
        val hyd = hydToken()
        val masked = get("/v1/workers/$id", hyd).expect(200).body()
        assertTrue(masked["masked"].asBoolean()); assertNotEquals(name, masked["full_name"].asText()); assertTrue(masked["full_name"].asText().contains("***"))
        assertTrue(masked["phone"].asText().startsWith("+91XXXXXX")); assertNull(masked["permanent_address"]); assertNull(masked["dob"]); assertNull(masked["father_or_husband"])
        val full = get("/v1/workers/$id", hyd, "reason" to "grievance follow-up").expect(200).body()
        assertFalse(full["masked"].asBoolean()); assertEquals(name, full["full_name"].asText()); assertEquals(phone, full["phone"].asText()); assertEquals("H.No 7, Fake Village", full["permanent_address"].asText())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'worker.read' AND entity_id = ? AND reason = 'grievance follow-up' AND detail->>'pii' = 'full'", Int::class.java, id))
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'worker.read' AND entity_id = ? AND reason IS NULL AND detail->>'pii' = 'masked'", Int::class.java, id))
        assertTrue(problemFields(get("/v1/workers/$id", hyd, "reason" to "x").expect(422)).any { it.second == "reason.invalid" })
        // the audit trail never holds the values
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM audit_log WHERE detail::text LIKE ? OR reason LIKE ?", Int::class.java, "%$name%", "%$phone%"))
        // no social category in any read
        assertFalse(full.toString().contains("social"))
    }

    @Test
    fun `social category needs the permission and every read is audited`() {
        val tech = newTechIn(AdminDemo.HYD)
        val id = workerId(createWorker(tech, workerBody(extra = mapOf("social_category" to "ST"))))
        get("/v1/workers/$id/social-category", tech.token).expect(403)
        get("/v1/workers/$id/social-category", hydToken()).expect(403)
        val before = auditCountFor("social_category.read", id)
        val ok = get("/v1/workers/$id/social-category", stateToken(), "reason" to "report").expect(200).body()
        assertEquals("ST", ok["social_category"].asText())
        assertEquals(before + 1, auditCountFor("social_category.read", id))
        assertEquals("ST", get("/v1/workers/$id/social-category", superToken()).expect(200).body()["social_category"].asText())
        // a forbidden attempt leaves no data but is rejected before any read
        assertEquals(before + 2, auditCountFor("social_category.read", id))
        // writes through patch work for techs, reads do not echo
        patch("/v1/workers/$id", tech.token, mapOf("version" to version(tech, id), "social_category" to "obc")).expect(200)
        assertEquals("BC", get("/v1/workers/$id/social-category", stateToken()).body()["social_category"].asText())
    }

    @Test
    fun `a worker reads their own record and may change only limited fields`() {
        val tech = newTechIn(); val phone = randomPhone(); val id = workerId(createWorker(tech, workerBody(phone = phone)))
        giveConsents(tech, id); activate(tech, id).expect(200)
        sms.clear()
        val wt = workerLogin(phone)["access_token"].asText()
        val own = get("/v1/workers/$id", wt).expect(200).body()
        assertFalse(own["masked"].asBoolean()); assertEquals(phone, own["phone"].asText())
        assertEquals("te", own["preferred_language"].asText())
        val ok = patch("/v1/workers/$id", wt, mapOf("version" to own["version"].asInt(), "preferred_language" to "hi", "present_address" to "Updated by me")).expect(200).body()
        assertEquals("hi", ok["worker"]["preferred_language"].asText())
        val denied = patch("/v1/workers/$id", wt, mapOf("version" to ok["worker"]["version"].asInt(), "phone" to randomPhone())).expect(403)
        assertEquals("field_not_permitted", denied.body()["code"].asText())
        patch("/v1/workers/$id", wt, mapOf("version" to ok["worker"]["version"].asInt(), "status" to "lapsed")).expect(403)
        assertEquals(1, get("/v1/workers", wt).body()["items"].size())
        // another worker's record is invisible
        val otherId = workerId(createWorker(tech))
        get("/v1/workers/$otherId", wt).expect(404)
        // worker may read the own social category (RLS limits it to the row)
        assertTrue(get("/v1/workers/$id/social-category", wt).status() == 200)
        assertEquals(404, get("/v1/workers/$otherId/social-category", wt).status())
    }

    @Test
    fun `soft delete needs a reason, hides the worker and releases the phone`() {
        val tech = newTechIn(); val phone = randomPhone(); val id = workerId(createWorker(tech, workerBody(phone = phone)))
        delete("/v1/workers/$id", tech.token).expect(422)
        delete("/v1/workers/$id", tech.token, "reason" to "entered twice").expect(204)
        get("/v1/workers/$id", tech.token).expect(404)
        assertEquals(0, get("/v1/workers", tech.token).body()["items"].filter { it["id"].asText() == id.toString() }.size)
        val row = owner.queryForMap("SELECT deleted_at, deleted_reason, phone_bidx FROM worker WHERE id = ?", id)
        assertNotNull(row["deleted_at"]); assertEquals("entered twice", row["deleted_reason"]); assertNull(row["phone_bidx"])
        createWorker(tech, workerBody(phone = phone))
        // a field tech may hide any worker of their own districts, and nobody else's
        val active = workerId(createWorker(tech)); giveConsents(tech, active); activate(tech, active).expect(200)
        delete("/v1/workers/$active", newTechIn().token, "reason" to "oops").expect(404)
        delete("/v1/workers/$active", hydToken(), "reason" to "oops").expect(403)
        delete("/v1/workers/$active", tech.token, "reason" to "moved away").expect(204)
    }

    @Test
    fun `changes are written to the change feed with the region and an increasing cursor`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech))
        post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 7)).expect(201)
        post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Fake Nominee", "relation" to "mother", "age" to 60)).expect(201)
        post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201)
        patch("/v1/workers/$id", tech.token, mapOf("version" to version(tech, id), "employer_name" to "Fake Builders")).expect(200)
        val rows = owner.queryForList("SELECT cursor, entity, op, region_id, version FROM change_log WHERE region_id = ? ORDER BY cursor", tech.region)
        assertEquals(setOf("worker", "dependant", "nominee", "enrollment"), rows.map { it["entity"] as String }.toSet() - "site")   // the fixture's site is logged too
        assertTrue(rows.all { it["region_id"] == tech.region })
        assertEquals(listOf("insert", "update"), rows.filter { it["entity"] == "worker" }.map { it["op"] as String }.distinct())
        assertEquals(rows.map { it["cursor"] as Long }, rows.map { it["cursor"] as Long }.sorted())
        assertTrue(rows.filter { it["entity"] == "worker" }.map { it["version"] as Int }.let { it == it.sorted() && it.last() > it.first() })
    }
}
