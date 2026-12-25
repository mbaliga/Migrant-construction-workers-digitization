package org.bocw.platform.enrollment

import java.time.Duration
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.crypto.KeyDestroyedException
import org.bocw.platform.identity.AdminDemo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

@ExtendWith(OutputCaptureExtension::class)
class ReceiptEraseRlsTest : EnrollmentTestBase() {
    @Autowired lateinit var audit: AuditService

    /** The access token lives 15 minutes on the test clock: a new one after the clock moved. */
    private fun fresh(t: Tech) = techToken(t.fx.techId, t.fx.deviceId, t.fx.region)

    /** Worker with consents and an enrollment that already has an acknowledgement number. */
    private fun enrolled(tech: Tech, phone: String = randomPhone(), lang: String? = "te", ack: String? = "ACK-2026-555", app: String? = null, name: String = uniqueName()): Pair<UUID, String> {
        val extra = if (lang != null) mapOf("preferred_language" to lang) else mapOf("preferred_language" to null)
        val id = workerId(createWorker(tech, workerBody(name, phone, extra)))
        giveConsents(tech, id)
        val e = post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y", "acknowledgement_no" to ack, "application_no" to app)).expect(201).body()["enrollment"]
        return id to e["id"].asText()
    }

    @Test
    fun `receipt is refused until the office numbers exist`() {
        val tech = newTechIn(); val (_, eid) = enrolled(tech, ack = null)
        sms.clear()
        val r = post("/v1/enrollments/$eid/receipt", tech.token).expect(409)
        assertEquals("no_acknowledgement_yet", r.body()["code"].asText())
        assertTrue(sms.messages().isEmpty())
        val e = get("/v1/enrollments/$eid", tech.token).body()
        patch("/v1/enrollments/$eid", tech.token, mapOf("version" to e["version"].asInt(), "application_no" to "APP-RC-1")).expect(200)
        val ok = post("/v1/enrollments/$eid/receipt", tech.token).expect(200).body()
        assertEquals("APP-RC-1", ok["reference_no"].asText())   // application number when there is no acknowledgement yet
    }

    @Test
    fun `receipt SMS carries the reference and date in the worker's language and nothing else, and the logs hold no phone`(output: CapturedOutput) {
        val tech = newTechIn(); val phone = randomPhone(); val name = uniqueName()
        val (wid, eid) = enrolled(tech, phone, "te", "ACK-2026-555", name = name)
        sms.clear()
        val r = post("/v1/enrollments/$eid/receipt", tech.token).expect(200).body()
        assertTrue(r["sms_sent"].asBoolean()); assertFalse(r["replayed"].asBoolean()); assertEquals("te", r["language"].asText()); assertEquals("ACK-2026-555", r["reference_no"].asText())
        val msg = sms.lastTo(phone)!!.message
        val date = java.time.LocalDate.ofInstant(clock.now, Biz.IST).format(java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy"))
        assertTrue(msg.contains("ACK-2026-555")); assertTrue(msg.contains(date)); assertTrue(msg.startsWith("Ankita: ") && msg.contains("సంఖ్య"), msg)
        assertEquals(ReceiptTemplates.render("te", "ACK-2026-555", java.time.LocalDate.ofInstant(clock.now, Biz.IST)), msg)
        assertFalse(msg.contains(name) || msg.contains(name.substringBefore(' ')) || msg.contains(phone.drop(3)))
        // recorded without phone or text; audit has no phone either
        val rec = owner.queryForMap("SELECT * FROM enrollment_receipt WHERE enrollment_id = ?::uuid", eid)
        assertEquals("ACK-2026-555", rec["reference_no"]); assertEquals("te", rec["language"]); assertEquals(wid, rec["worker_id"])
        assertTrue(rec.values.none { it?.toString()?.contains(phone.drop(3)) == true })
        assertEquals(1, auditCountFor("enrollment.receipt_sent", UUID.fromString(eid)))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ?::uuid AND (detail::text LIKE ? OR reason LIKE ?)", Int::class.java, eid, "%${phone.drop(3)}%", "%${phone.drop(3)}%"))
        val logs = output.all
        assertFalse(logs.contains(phone), "log holds the phone number"); assertFalse(logs.contains(phone.drop(3)), "log holds the national number")
        assertFalse(logs.contains("ACK-2026-555 ") && logs.contains("MOCK SMS to +91") && logs.contains(name))
    }

    @Test
    fun `receipt comes from Ankita, in the eight languages of the apps, with English for any other`() {
        val tech = newTechIn()
        fun sendFor(lang: String?): String {
            val phone = randomPhone(); val (_, eid) = enrolled(tech, phone, lang, "ACK-L-1")
            post("/v1/enrollments/$eid/receipt", tech.token).expect(200)
            return sms.lastTo(phone)!!.message
        }
        val en = "Ankita: your form"
        assertTrue(sendFor("en").startsWith(en))
        for (l in listOf("te", "hi", "bho", "kn", "ta", "or", "ur")) sendFor(l).let { assertTrue(it.startsWith("Ankita: ") && !it.startsWith(en) && it.contains("ACK-L-1"), it) }
        assertTrue(sendFor("mr").startsWith(en))
        // no language on record: the one they said yes in, which is Telugu here
        sendFor(null).let { assertTrue(it.startsWith("Ankita: ") && it.contains("సంఖ్య"), it) }
    }

    @Test
    fun `receipt is idempotent within the window and rate limited per day`() {
        val tech = newTechIn(); val phone = randomPhone(); val (_, eid) = enrolled(tech, phone, "en", "ACK-R-1")
        sms.clear()
        post("/v1/enrollments/$eid/receipt", fresh(tech)).expect(200)
        val again = post("/v1/enrollments/$eid/receipt", fresh(tech)).expect(200).body()
        assertTrue(again["replayed"].asBoolean()); assertFalse(again["sms_sent"].asBoolean())
        assertEquals(1, sms.messagesTo(phone).size)
        advance(Duration.ofMinutes(11))
        assertTrue(post("/v1/enrollments/$eid/receipt", fresh(tech)).expect(200).body()["sms_sent"].asBoolean())
        // a different reference may be sent again immediately
        val e = get("/v1/enrollments/$eid", fresh(tech)).body()
        patch("/v1/enrollments/$eid", fresh(tech), mapOf("version" to e["version"].asInt(), "acknowledgement_no" to "ACK-R-2")).expect(200)
        assertTrue(post("/v1/enrollments/$eid/receipt", fresh(tech)).expect(200).body()["sms_sent"].asBoolean())
        repeat(2) { advance(Duration.ofMinutes(11)); post("/v1/enrollments/$eid/receipt", fresh(tech)).expect(200) }
        assertEquals(5, owner.queryForObject("SELECT count(*) FROM enrollment_receipt WHERE enrollment_id = ?::uuid", Int::class.java, eid))
        advance(Duration.ofMinutes(11))
        assertEquals("receipt_rate_limited", post("/v1/enrollments/$eid/receipt", fresh(tech)).expect(429).body()["code"].asText())
        assertEquals(5, sms.messagesTo(phone).size)
        advance(Duration.ofDays(1))
        post("/v1/enrollments/$eid/receipt", fresh(tech)).expect(200)
    }

    @Test
    fun `receipt needs a phone, the enrollment consent and an allowed caller`() {
        val tech = newTechIn()
        val noPhone = workerId(createWorker(tech, workerBody(phone = null))); giveConsents(tech, noPhone)
        val e1 = post("/v1/workers/$noPhone/enrollments", tech.token, mapOf("membership_term" to "1y", "acknowledgement_no" to "ACK-N-1")).expect(201).body()["enrollment"]["id"].asText()
        assertEquals("phone_missing", post("/v1/enrollments/$e1/receipt", tech.token).expect(422).body()["code"].asText())
        val noConsent = workerId(createWorker(tech))
        val e2 = post("/v1/workers/$noConsent/enrollments", tech.token, mapOf("membership_term" to "1y", "acknowledgement_no" to "ACK-N-2")).expect(201).body()["enrollment"]["id"].asText()
        assertEquals("consent_required", post("/v1/enrollments/$e2/receipt", tech.token).expect(422).body()["code"].asText())
        val phone = randomPhone(); val (wid, e3) = enrolled(tech, phone); activate(tech, wid).expect(200)
        val wt = workerLogin(phone)["access_token"].asText()
        post("/v1/enrollments/$e3/receipt", wt).expect(403)
        post("/v1/enrollments/${UUID.randomUUID()}/receipt", tech.token).expect(404)
        post("/v1/enrollments/$e3/receipt", null).expect(401)
    }

    // ---------------------------------------------------------------- erasure

    @Test
    fun `erasure soft deletes, shreds the keys and makes every ciphertext unreadable`() {
        val tech = newTechIn(); val phone = randomPhone(); val name = uniqueName()
        val r = postForm(tech, fullForm(name, phone)).expect(201).body(); val id = workerId(r)
        giveConsents(tech, id); activate(tech, id).expect(200)
        val before = owner.queryForMap("SELECT full_name_enc, phone_enc, aadhaar_ref_enc, social_category_enc, phone_bidx FROM worker WHERE id = ?", id)
        val depBlob = owner.queryForObject("SELECT full_name_enc FROM dependant WHERE worker_id = ? LIMIT 1", ByteArray::class.java, id)!!
        val nomBlob = owner.queryForObject("SELECT full_name_enc FROM nominee WHERE worker_id = ? LIMIT 1", ByteArray::class.java, id)!!
        val eid = get("/v1/workers/$id/enrollments", tech.token).body()[0]
        patch("/v1/enrollments/${eid["id"].asText()}", tech.token, mapOf("version" to eid["version"].asInt(), "registration_no" to "REG-77001", "application_no" to "APP-77001", "acknowledgement_no" to "ACK-77001", "declared_place" to "Testpalli")).expect(200)
        val ec = columns.forRow("worker", id, id)
        assertEquals(name, ec.dec("full_name_enc", before["full_name_enc"] as ByteArray))   // readable before

        // only a super admin may erase
        post("/v1/admin/workers/$id/erase", tech.token, mapOf("reason" to "request")).expect(403)
        post("/v1/admin/workers/$id/erase", hydToken(), mapOf("reason" to "request")).expect(403)
        post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "")).expect(422)
        assertEquals("checks_missing", post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "request")).expect(409).body()["code"].asText())
        twoChecks(id)
        val res = post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "DPDP erasure request 42")).expect(200).body()
        assertTrue(res["keys_destroyed"].asInt() >= 3)   // worker_data, aadhaar, social_category

        // unreadable: decrypting any blob now fails
        assertThrows(KeyDestroyedException::class.java) { ec.dec("full_name_enc", before["full_name_enc"] as ByteArray) }
        assertThrows(KeyDestroyedException::class.java) { ec.dec("phone_enc", before["phone_enc"] as ByteArray) }
        assertThrows(KeyDestroyedException::class.java) { ec.dec("aadhaar_ref_enc", before["aadhaar_ref_enc"] as ByteArray) }
        assertThrows(KeyDestroyedException::class.java) { ec.dec("social_category_enc", before["social_category_enc"] as ByteArray) }
        assertThrows(CryptoException::class.java) { columns.forRow("dependant", UUID.randomUUID(), id).dec("full_name_enc", depBlob) }
        assertThrows(CryptoException::class.java) { columns.forRow("nominee", UUID.randomUUID(), id).dec("full_name_enc", nomBlob) }
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM data_key WHERE owner_id = ? AND destroyed_at IS NULL", Int::class.java, id))
        // the API no longer serves it; blind indexes and identifiers are gone
        get("/v1/workers/$id", tech.token).expect(404)
        get("/v1/workers/$id/social-category", superToken()).expect(404)
        assertEquals(0, get("/v1/workers", tech.token, "phone" to phone).body()["items"].size())
        val row = owner.queryForMap("SELECT deleted_at, deleted_reason, phone_bidx, name_bidx, ration_card_bidx, aadhaar_last4, employer_name FROM worker WHERE id = ?", id)
        assertTrue(row["deleted_at"] != null); assertTrue((row["deleted_reason"] as String).startsWith("erasure")); assertNull(row["phone_bidx"]); assertNull(row["name_bidx"]); assertNull(row["aadhaar_last4"])
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM dependant WHERE worker_id = ? AND deleted_at IS NULL", Int::class.java, id))
        assertEquals(1, auditCountFor("worker.erase", id))
        // what was never under the key is emptied: numbers, places, ages, the family
        for (t in listOf("worker", "dependant", "nominee", "enrollment", "enrollment_receipt", "claim", "capture_bundle", "camp_record")) {
            val rows = owner.queryForList("SELECT to_jsonb(x)::text FROM $t x WHERE ${if (t == "worker") "id" else "worker_id"} = ?", String::class.java, id)
            for (left in listOf("77001", "Testpalli")) assertFalse(rows.any { it.contains(left) }, "$t still holds $left")
        }
        val bare = owner.queryForMap("SELECT age_declared, birth_year, gender, trade, preferred_language FROM worker WHERE id = ?", id)
        assertTrue(bare.values.all { it == null }, bare.toString())
        // the phone can be registered again; the shredded owner is never re-keyed
        createWorker(tech, workerBody(phone = phone))
        assertThrows(CryptoException::class.java) { ec.enc("full_name_enc", "again") }
        // idempotent
        post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "retry")).expect(200)
    }

    @Test
    fun `an erased worker cannot log in`() {
        val tech = newTechIn(); val phone = randomPhone(); val id = workerId(createWorker(tech, workerBody(phone = phone)))
        giveConsents(tech, id); activate(tech, id).expect(200)
        workerLogin(phone); twoChecks(id)
        post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "request")).expect(200)
        sms.clear()
        mvc.perform(postJson("/v1/auth/worker/otp/request", mapOf("phone" to phone))).andReturn()
        assertTrue(sms.messagesTo(phone).isEmpty())
    }

    // ---------------------------------------------------------------- RLS

    @Test
    fun `a district coordinator of another district gets 404 or empty results`() {
        val tech = newTechIn(AdminDemo.HYD)
        val id = workerId(postForm(tech, fullForm()).expect(201).body()); giveConsents(tech, id)
        val e = get("/v1/workers/$id/enrollments", tech.token).body()[0]["id"].asText()
        val dep = get("/v1/workers/$id/dependants", tech.token).body()[0]["id"].asText()
        val wgl = wglToken()
        for (path in listOf("/v1/workers/$id", "/v1/workers/$id/dependants", "/v1/workers/$id/nominees", "/v1/workers/$id/consents", "/v1/workers/$id/enrollments", "/v1/enrollments/$e")) {
            assertEquals(404, get(path, wgl).status(), path)
        }
        assertEquals(403, get("/v1/workers/$id/social-category", wgl).status())   // no permission at all
        assertEquals(404, get("/v1/workers/$id", wgl, "reason" to "curious").status())
        assertEquals(0, get("/v1/workers", wgl).body()["items"].size())
        assertEquals(404, post("/v1/enrollments/$e/receipt", wgl).status())
        assertEquals(404, patch("/v1/enrollments/$e", wgl, mapOf("version" to 1, "registration_no" to "X")).status())
        assertEquals(404, patch("/v1/workers/$id", tech.token.let { newTechIn(AdminDemo.WGL).token }, mapOf("version" to 1, "employer_name" to "x")).status())
        // the own-district coordinator and the state admin see it
        val hyd = hydToken()
        assertEquals(200, get("/v1/workers/$id", hyd).status()); assertTrue(get("/v1/workers", hyd, "region_id" to AdminDemo.HYD.toString(), "limit" to "200").body()["items"].any { it["id"].asText() == id.toString() })   // other tests share the district
        assertEquals(200, get("/v1/workers/$id", stateToken()).status())
        assertEquals(200, get("/v1/enrollments/$e", hyd).status())
        // admins other than techs cannot create workers; techs cannot create outside their region
        post("/v1/workers", hyd, workerBody()).expect(403)
        post("/v1/workers", tech.token, workerBody(extra = mapOf("region_id" to AdminDemo.WGL.toString()))).expect(403)
        // an admin can approve with RLS applying: the HYD coordinator records the office numbers
        val v = get("/v1/enrollments/$e", hyd).body()["version"].asInt()
        patch("/v1/enrollments/$e", hyd, mapOf("version" to v, "registration_no" to "REG-1")).expect(200)
        assertEquals(200, post("/v1/enrollments/$e/receipt", hyd).status())
    }

    @Test
    fun `the write path of a super admin needs an existing region`() {
        val region = newRegion()
        val sup = superToken()
        assertTrue(problemFields(post("/v1/workers", sup, workerBody()).expect(422)).any { it.second == "region_id.required" })
        assertTrue(problemFields(post("/v1/workers", sup, workerBody(extra = mapOf("region_id" to UUID.randomUUID().toString()))).expect(422)).any { it.second == "region.not_found" })
        val ok = post("/v1/workers", sup, workerBody(extra = mapOf("region_id" to region.toString()))).expect(201).body()
        assertEquals(region.toString(), ok["worker"]["region_id"].asText())
    }
}
