package org.bocw.platform.capture

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Upload completion, job enqueueing, ml-worker round trip with the shared golden fixtures, and the GET view. */
class BundleProcessingTest : CaptureTestBase() {
    private fun jobs(id: UUID) = owner.queryForList("SELECT kind, status, dedupe_key, payload::text AS payload FROM job WHERE bundle_id = ? ORDER BY kind, dedupe_key", id)
    private val ocrFixture: JsonNode by lazy { mapper.readTree(fixture("ocr_result.sample.json")) }
    private val lowInFixture: Int by lazy { ocrFixture["ocr"]["fields"].count { it["confidence"].asDouble() < 0.85 } }

    /** Creates a full form bundle (2 pages + a voice note), uploads, completes. */
    private fun fullBundle(fx: Fx, workerId: UUID? = null): BundleSpec {
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1"), scan("bocw_form_page2")), voices = listOf(voice("bho")), workerId = workerId)
        createBundle(fx, spec)
        uploadAll(spec)
        assertEquals(200, completeUploads(fx, spec.id).response.status)
        return spec
    }

    /** Plays the ml-worker: claims the bundle's jobs and posts the golden OCR/ASR samples (page 2 gets a small custom result). */
    private fun runMl(spec: BundleSpec) {
        val claimed = claimFor(spec.id)
        assertEquals(3, claimed.size)
        for (j in claimed) {
            val body = when {
                j["kind"].asText() == "asr" -> fixture("asr_result.sample.json")
                j["payload"]["page"].asInt() == 1 -> fixture("ocr_result.sample.json")
                else -> ocrResultBody(listOf(Triple("worker.employer_name", "Sri Sai Constructions", 0.9), Triple("worker.trade", "Mason", 0.95)))
            }
            val r = result(j["job_id"].asText(), body)
            assertEquals(204, r.response.status, r.response.contentAsString)
        }
    }

    @Test
    fun `upload completion verifies each file and reports why a file is not accepted`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1"), scan("bocw_form_page2"), scan("aadhaar_card")), voices = listOf(voice()))
        createBundle(fx, spec)
        val none = json(completeUploads(fx, spec.id))
        assertFalse(none["all_uploaded"].asBoolean()); assertEquals(0, none["jobs_enqueued"].asInt())
        assertTrue(none["files"].all { it["state"].asText() == "missing" })
        assertEquals(0, jobs(spec.id).size)

        val (p1, p2, other) = spec.scans
        s3.put(staged(spec.id, "scan", p1.id), p1.bytes + 1, p1.contentType)                                        // wrong size
        s3.put(staged(spec.id, "scan", p2.id), p2.bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }, p2.contentType)     // same size, other bytes
        s3.put(staged(spec.id, "scan", other.id), other.bytes, "application/pdf")                                    // wrong content type
        val bad = json(completeUploads(fx, spec.id))["files"].associate { it["id"].asText() to it["state"].asText() }
        assertEquals("size_mismatch", bad[p1.id.toString()]); assertEquals("hash_mismatch", bad[p2.id.toString()])
        assertEquals("content_type_mismatch", bad[other.id.toString()]); assertEquals("missing", bad[spec.voices[0].id.toString()])
        assertEquals(0, jobs(spec.id).size, "nothing unverified is processed")
        assertEquals("awaiting_upload", json(getBundle(spec.id, techTok(fx)))["status"].asText())

        uploadAll(spec)   // the real files arrive
        val ok = json(completeUploads(fx, spec.id))
        assertTrue(ok["all_uploaded"].asBoolean())
        assertEquals(3, ok["jobs_enqueued"].asInt(), "two form pages and one voice note; the non-form document is not OCR'd")
        assertEquals("processing", ok["status"].asText())
        val js = jobs(spec.id)
        assertEquals(listOf("asr", "ocr", "ocr"), js.map { it["kind"] })
        assertTrue(js.all { it["status"] == "queued" })
        val ocr1 = mapper.readTree(js.first { it["dedupe_key"] == "ocr:${p1.id}" }["payload"] as String)
        assertEquals("ts_form_xxvii", ocr1["template"].asText()); assertEquals(1, ocr1["page"].asInt()); assertEquals(p1.id.toString(), ocr1["scan_id"].asText())
        assertEquals("te", ocr1["script_hints"]["worker.full_name"].asText()); assertEquals("en", ocr1["script_hints"]["worker.phone"].asText())
        assertEquals("te", ocr1["script_hints"]["dependant[0].name"].asText()); assertEquals("en", ocr1["script_hints"]["dependant[5].age"].asText())
        assertFalse(ocr1.has("object_key"), "the job row holds ids only")
        val asr = mapper.readTree(js.first { it["kind"] == "asr" }["payload"] as String)
        assertEquals("bho", asr["language_hint"].asText()); assertEquals(spec.voices[0].id.toString(), asr["voice_note_id"].asText())
        assertEquals("processing", owner.queryForObject("SELECT processing_status FROM capture_bundle WHERE id = ?", String::class.java, spec.id))
    }

    @Test
    fun `retrying the completion call never enqueues twice, even concurrently`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1")), voices = listOf(voice()))
        createBundle(fx, spec)
        uploadAll(spec)
        val pool = Executors.newFixedThreadPool(4)
        val barrier = CyclicBarrier(4)
        val enq = (1..4).map { pool.submit<Int> { barrier.await(); json(completeUploads(fx, spec.id))["jobs_enqueued"].asInt() } }.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(2, enq.sum(), "exactly one OCR and one ASR job in total: $enq")
        assertEquals(2, jobs(spec.id).size)
        assertEquals(0, json(completeUploads(fx, spec.id))["jobs_enqueued"].asInt())
        assertEquals(setOf("ocr:${spec.scans[0].id}", "asr:${spec.voices[0].id}"), jobs(spec.id).map { it["dedupe_key"] }.toSet())
        // another technician cannot complete someone else's bundle
        val other = fixture(fx.region)
        assertEquals(404, completeUploads(other, spec.id, techToken(other.techId, other.deviceId, other.region)).response.status)
    }

    @Test
    fun `claim hands out content paths in the contract shape and claimers get disjoint jobs`() {
        val fx = fixture()
        val spec = fullBundle(fx)
        val first = claim(listOf("ocr"), max = 1)
        assertEquals(200, first.response.status)
        val a = json(first)
        assertEquals(1, a.size())
        val j = a[0]
        assertEquals(setOf("job_id", "kind", "bundle_id", "attempt", "payload"), j.fieldNames().asSequence().toSet())
        assertEquals("ocr", j["kind"].asText()); assertEquals(1, j["attempt"].asInt()); assertEquals(spec.id.toString(), j["bundle_id"].asText())
        assertEquals(setOf("scan_id", "doc_type", "template", "page", "content_path", "script_hints"), j["payload"].fieldNames().asSequence().toSet())
        assertEquals("/internal/v1/jobs/${j["job_id"].asText()}/content", j["payload"]["content_path"].asText())
        val rest = claimFor(spec.id)
        assertEquals(2, rest.size, "the other two jobs; the first one is not handed out twice")
        assertTrue(rest.none { it["job_id"].asText() == j["job_id"].asText() })
        val asr = rest.first { it["kind"].asText() == "asr" }
        assertEquals(setOf("voice_note_id", "content_path", "language_hint"), asr["payload"].fieldNames().asSequence().toSet())
        assertEquals("bho", asr["payload"]["language_hint"].asText())
        assertEquals("running", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, j["job_id"].asText()))
        assertEquals("ml-test", owner.queryForObject("SELECT locked_by FROM job WHERE id = ?::uuid", String::class.java, j["job_id"].asText()))
        assertEquals(422, claim(listOf("notification")).response.status)
        assertEquals(422, claim(emptyList()).response.status)
    }

    @Test
    fun `end to end with the shared golden results - fields with confidence, restrictions, voice suggestions`() {
        val fx = fixture()
        val spec = fullBundle(fx)
        runMl(spec)

        val r = getBundle(spec.id, techTok(fx))
        assertEquals(200, r.response.status)
        val d = json(r)
        assertEquals("needs_review", d["status"].asText()); assertEquals("needs_review", d["review_status"].asText())
        assertEquals(0.85, d["confidence_threshold"].asDouble())
        assertTrue(d["scans"].all { it["upload_status"].asText() == "uploaded" && it["ocr_status"].asText() == "done" && it["ocr_engine"].asText() == "mock-ocr" })
        val name = field(d, "worker.full_name")!!
        assertEquals("కొండా రామయ్య", name["value"].asText()); assertEquals("Konda Ramayya", name["value_en"].asText())
        assertEquals("ocr", name["source"].asText()); assertEquals("te", name["script"].asText())
        assertEquals(0.93, name["confidence"].asDouble(), 1e-6); assertFalse(name["needs_confirmation"].asBoolean()); assertNull(name["confirmed_by"])
        assertEquals(4, name["bbox"].size())
        val low = field(d, "dependant[2].name")!!
        assertEquals(0.58, low["confidence"].asDouble(), 1e-6); assertTrue(low["needs_confirmation"].asBoolean())
        assertEquals(lowInFixture, d["fields"].count { it["needs_confirmation"].asBoolean() })
        assertTrue(field(d, "worker.employer_name") != null, "page 2 fields are merged")
        // restricted fields: value withheld from a tech, not their confidence
        val social = field(d, "worker.social_category")!!
        assertNull(social["value"]); assertTrue(social["restricted"].asBoolean()); assertEquals(0.88, social["confidence"].asDouble(), 1e-6)
        assertTrue(field(d, "worker.aadhaar_no")!!["restricted"].asBoolean()); assertNull(field(d, "worker.aadhaar_no")!!["value"])
        assertFalse(r.response.contentAsString.contains("234123412346"))
        // voice note + suggestions
        val vn = d["voice_notes"][0]
        assertEquals("done", vn["asr_status"].asText()); assertEquals("bho", vn["detected_language"].asText())
        assertTrue(vn["transcript_en"].asText().startsWith("My wife is Sunita"))
        assertTrue(vn["transcript_orig"].asText().isNotBlank())
        val sug = d["suggestions"].associateBy { it["type"].asText() }
        assertEquals("Sunita", sug["spouse"]!!["value"]["name"].asText()); assertEquals(2, sug["children"]!!["value"]["count"].asInt())
        assertEquals("worker.origin_village_town", sug["origin"]!!["field_key"].asText())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM field_value WHERE bundle_id = ? AND source = 'voice'", Int::class.java, spec.id))
        assertNull(field(d, "worker.origin_village_town")?.takeIf { it["source"].asText() == "voice" }, "voice never appears as a field value, only as a suggestion")

        // everything personal is ciphertext at rest; restricted fields use their own keys
        val rows = owner.queryForList("SELECT field_key, value_enc, value_en_enc FROM field_value WHERE bundle_id = ? AND source = 'ocr'", spec.id)
        rows.forEach { assertFalse(String(it["value_enc"] as ByteArray, Charsets.ISO_8859_1).contains("Ramayya")) }
        assertEquals("bundle" to "social_category", keyInfoOf(rows.first { it["field_key"] == "worker.social_category" }["value_enc"] as ByteArray))
        assertEquals("bundle" to "aadhaar", keyInfoOf(rows.first { it["field_key"] == "worker.aadhaar_no" }["value_enc"] as ByteArray))
        assertEquals("bundle" to "bundle", keyInfoOf(rows.first { it["field_key"] == "worker.full_name" }["value_enc"] as ByteArray))
        val raw = owner.queryForObject("SELECT ocr_raw::text FROM document_scan WHERE id = ?", String::class.java, spec.scans[0].id)!!
        assertFalse(raw.contains("Ramayya") || raw.contains("BC\""), "non-personal ocr_raw holds keys, confidences and boxes only")
        assertEquals(lowInFixture, owner.queryForObject("SELECT count(*) FROM field_value WHERE bundle_id = ? AND source = 'ocr' AND confidence < 0.85", Int::class.java, spec.id))
        assertEquals(3, owner.queryForObject("SELECT count(*) FROM job WHERE bundle_id = ? AND status = 'done'", Int::class.java, spec.id))
        assertEquals("done", owner.queryForObject("SELECT processing_status FROM capture_bundle WHERE id = ?", String::class.java, spec.id))
        assertEquals(2, bundleAudit("bundle.ocr_result", spec.id)); assertEquals(1, bundleAudit("bundle.asr_result", spec.id))
    }

    @Test
    fun `social category is only disclosed to callers with the permission and every read is audited`() {
        val fx = fixture()
        val spec = fullBundle(fx)
        runMl(spec)
        val tech = json(getBundle(spec.id, techTok(fx)))
        assertNull(field(tech, "worker.social_category")!!["value"])
        assertEquals(1, bundleAudit("bundle.read", spec.id))
        assertEquals(0, bundleAudit("bundle.read.restricted_field", spec.id))

        val admin = json(getBundle(spec.id, superToken()))
        assertEquals("BC", field(admin, "worker.social_category")!!["value"].asText())
        assertNull(field(admin, "worker.social_category")!!["restricted"])
        assertEquals("234123412346", field(admin, "worker.aadhaar_no")!!["value"].asText())
        assertEquals(2, bundleAudit("bundle.read", spec.id))
        assertEquals(2, bundleAudit("bundle.read.restricted_field", spec.id), "social category and aadhaar number are each logged")
        val detail = owner.queryForObject("SELECT detail::text FROM audit_log WHERE action = 'bundle.read' AND entity_id = ? ORDER BY id DESC LIMIT 1", String::class.java, spec.id)!!
        assertTrue(detail.contains("restricted_disclosed") && !detail.contains("BC\"") && !detail.contains("Ramayya"))

        // a district coordinator has no view_social_category permission, and regions outside theirs are invisible (RLS)
        val hyd = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")
        assertEquals(404, getBundle(spec.id, hyd).response.status)
        // a coordinator whose region contains the bundle sees it but never the restricted values
        val coordRegionBundle = owner.queryForObject("SELECT id FROM admin_user WHERE email = 'hyd@demo.bocw.example'", UUID::class.java)
        owner.update("UPDATE admin_user SET region_ids = region_ids || ?::uuid WHERE id = ?", fx.region, coordRegionBundle)
        val coordTok = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")
        val seen = json(getBundle(spec.id, coordTok))
        assertTrue(field(seen, "worker.social_category")!!["restricted"].asBoolean()); assertNull(field(seen, "worker.social_category")!!["value"])
        assertEquals("కొండా రామయ్య", field(seen, "worker.full_name")!!["value"].asText())
        owner.update("UPDATE admin_user SET region_ids = array_remove(region_ids, ?::uuid) WHERE id = ?", fx.region, coordRegionBundle)

        // another technician in the same region cannot read it
        val other = fixture(fx.region)
        assertEquals(404, getBundle(spec.id, techToken(other.techId, other.deviceId, other.region)).response.status)
        // workers are not allowed at all
        val w = workerLogin(randomPhone().also { newWorker(it, fx.region) })["access_token"].asText()
        assertEquals(403, getBundle(spec.id, w).response.status)
        assertEquals(401, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/bundles/${spec.id}")).andReturn().response.status)
    }

    @Test
    fun `high confidence results make the bundle extracted and results are idempotent`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1")))
        createBundle(fx, spec); uploadAll(spec); completeUploads(fx, spec.id)
        val job = claimFor(spec.id).single()
        val body = ocrResultBody(listOf(Triple("worker.full_name", "Test Person", 0.95), Triple("worker.phone", "9000000002", 0.99)))
        assertEquals(204, result(job["job_id"].asText(), body).response.status)
        val d = json(getBundle(spec.id, techTok(fx)))
        assertEquals("extracted", d["status"].asText()); assertEquals("auto_ok", d["review_status"].asText())
        val version = d["version"].asInt()
        // redelivery of the same result (the worker did not see our 204): no change, no duplicates
        assertEquals(204, result(job["job_id"].asText(), body).response.status)
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM field_value WHERE bundle_id = ?", Int::class.java, spec.id))
        assertEquals(version, json(getBundle(spec.id, techTok(fx)))["version"].asInt())
        // a re-run after lease expiry (job back in the queue, result arrives late) is accepted and closes the job
        owner.update("UPDATE job SET status = 'queued', locked_by = NULL WHERE id = ?::uuid", job["job_id"].asText())
        val changed = ocrResultBody(listOf(Triple("worker.full_name", "Test Person", 0.97), Triple("worker.phone", "9000000002", 0.99)))
        assertEquals(204, result(job["job_id"].asText(), changed).response.status)
        assertEquals("done", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, job["job_id"].asText()))
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM field_value WHERE bundle_id = ?", Int::class.java, spec.id))
        assertEquals(0.97, field(json(getBundle(spec.id, techTok(fx))), "worker.full_name")!!["confidence"].asDouble(), 1e-6)
    }

    @Test
    fun `a failed job is retried with backoff and a dead one sends the bundle to review`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1")))
        createBundle(fx, spec); uploadAll(spec); completeUploads(fx, spec.id)
        val job = claimFor(spec.id).single()
        val id = job["job_id"].asText()
        val failed = mapper.writeValueAsString(mapOf("status" to "failed", "error" to "scan is not a readable image", "ocr" to null, "asr" to null))
        assertEquals(204, result(id, failed).response.status)
        assertEquals("queued", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, id))
        assertEquals("scan is not a readable image", owner.queryForObject("SELECT last_error FROM job WHERE id = ?::uuid", String::class.java, id))
        assertTrue(claimFor(spec.id).isEmpty(), "backoff: not due yet")
        clock.now = clock.now.plusSeconds(31)
        val again = claimFor(spec.id).single()
        assertEquals(2, again["attempt"].asInt())
        owner.update("UPDATE job SET max_attempts = 2 WHERE id = ?::uuid", id)
        assertEquals(204, result(id, failed).response.status)
        assertEquals("dead", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, id))
        assertEquals("failed", owner.queryForObject("SELECT ocr_status FROM document_scan WHERE id = ?", String::class.java, spec.scans[0].id))
        val d = json(getBundle(spec.id, techTok(fx)))
        assertEquals("needs_review", d["status"].asText())
        assertEquals(409, result(id, failed).response.status, "a dead job accepts no more results")
        assertEquals(1, bundleAudit("bundle.job_dead", spec.id))
    }

    @Test
    fun `a job whose lease expires on its last attempt sends the bundle to review through the ml claim endpoint`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1")))
        createBundle(fx, spec); uploadAll(spec); completeUploads(fx, spec.id)
        val job = claimFor(spec.id).single()
        val id = job["job_id"].asText()
        owner.update("UPDATE job SET attempts = max_attempts WHERE id = ?::uuid", id)
        clock.now = clock.now.plusSeconds(3600)   // lease long expired
        assertTrue(claimFor(spec.id).isEmpty())
        assertEquals("dead", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, id))
        assertEquals("failed", owner.queryForObject("SELECT ocr_status FROM document_scan WHERE id = ?", String::class.java, spec.scans[0].id))
        assertEquals("needs_review", json(getBundle(spec.id, techTok(fx)))["status"].asText())
    }

    @Test
    fun `invalid results are rejected without touching the bundle`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1")), voices = listOf(voice()))
        createBundle(fx, spec); uploadAll(spec); completeUploads(fx, spec.id)
        val (ocr, asr) = claimFor(spec.id).let { l -> l.first { it["kind"].asText() == "ocr" } to l.first { it["kind"].asText() == "asr" } }
        assertEquals(422, result(ocr["job_id"].asText(), ocrResultBody(listOf(Triple("worker.full_name", "x", 1.5)))).response.status)
        assertEquals(422, result(ocr["job_id"].asText(), ocrResultBody(listOf(Triple("Not A Key", "x", 0.5)))).response.status)
        assertEquals(422, result(ocr["job_id"].asText(), fixture("asr_result.sample.json")).response.status, "an asr body for an ocr job")
        assertEquals(422, result(asr["job_id"].asText(), fixture("ocr_result.sample.json")).response.status)
        assertEquals(422, result(ocr["job_id"].asText(), """{"status":"weird"}""").response.status)
        assertEquals(400, result(ocr["job_id"].asText(), """{"nonsense":true}""").response.status)
        assertEquals(404, result(UUID.randomUUID().toString(), fixture("ocr_result.sample.json")).response.status)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM field_value WHERE bundle_id = ?", Int::class.java, spec.id))
        assertEquals("running", owner.queryForObject("SELECT status FROM job WHERE id = ?::uuid", String::class.java, ocr["job_id"].asText()))
    }

    @Test
    fun `list is paginated, scoped to the callers own bundles and never contains values`() {
        val fx = fixture(); val other = fixture(fx.region)
        val specs = (1..3).map { BundleSpec(fields = listOf(Triple("worker.full_name", "Visible Name $it", "typed")), scans = listOf(scan())) }
        specs.forEach { createBundle(fx, it) }
        createBundle(other, BundleSpec(fields = listOf(Triple("worker.full_name", "Other Techs Person", "typed"))))
        val tok = techTok(fx)
        fun page(q: String) = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/bundles$q").header("Authorization", "Bearer $tok")).andReturn()
        val p1 = page("?limit=2")
        assertEquals(200, p1.response.status)
        assertEquals(2, json(p1)["items"].size()); assertTrue(json(p1)["has_more"].asBoolean())
        val p2 = json(page("?limit=2&offset=2"))
        assertEquals(1, p2["items"].size()); assertFalse(p2["has_more"].asBoolean())
        val all = (json(p1)["items"] + p2["items"]).map { it["id"].asText() }.toSet()
        assertEquals(specs.map { it.id.toString() }.toSet(), all)
        val text = p1.response.contentAsString + p2.toString()
        assertFalse(text.contains("Visible Name") || text.contains("Other Techs"))
        assertEquals(setOf("awaiting_upload"), json(page("?status=awaiting_upload"))["items"].map { it["status"].asText() }.toSet())
        assertEquals(0, json(page("?status=accepted"))["items"].size())
        // admin: region scoped by RLS
        val adminList = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/bundles?limit=200").header("Authorization", "Bearer ${superToken()}")).andReturn()
        assertTrue(json(adminList)["items"].size() >= 4)
        val hyd = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/bundles?limit=200").header("Authorization", "Bearer ${adminToken("hyd@demo.bocw.example", "dev-hyd-1234")}")).andReturn()
        assertTrue(json(hyd)["items"].none { it["id"].asText() in all })
    }

    @Test
    fun `confirming and correcting fields uses optimistic versions and accept needs everything confirmed`() {
        val fx = fixture()
        val spec = fullBundle(fx)
        runMl(spec)
        val tok = techTok(fx)
        val d = json(getBundle(spec.id, tok))
        val v = d["version"].asInt()
        val lows = d["fields"].filter { it["needs_confirmation"].asBoolean() }.map { it["field_key"].asText() }
        assertTrue(lows.size >= 2)

        assertEquals(409, patchFields(spec.id, tok, mapOf("version" to v - 1, "fields" to listOf(mapOf("field_key" to lows[0], "confirm" to true)))).response.status)
        val stale = patchFields(spec.id, tok, mapOf("version" to v - 1, "fields" to listOf(mapOf("field_key" to lows[0], "confirm" to true))))
        assertEquals("version_conflict", json(stale)["code"].asText()); assertEquals(v, json(stale)["current_version"].asInt())
        val notReady = patchFields(spec.id, tok, mapOf("version" to v, "fields" to emptyList<Any>(), "accept" to true))
        assertEquals(409, notReady.response.status); assertEquals("not_ready_for_acceptance", json(notReady)["code"].asText())
        assertEquals("needs_review", json(getBundle(spec.id, tok))["status"].asText(), "the refused accept changed nothing")

        // correct the first low-confidence field, confirm the rest
        val patch = listOf(mapOf("field_key" to lows[0], "value" to "Corrected Value")) + lows.drop(1).map { mapOf("field_key" to it, "confirm" to true) }
        val ok = patchFields(spec.id, tok, mapOf("version" to v, "fields" to patch))
        assertEquals(200, ok.response.status, ok.response.contentAsString)
        assertEquals("extracted", json(ok)["status"].asText()); assertEquals(0, json(ok)["unconfirmed_count"].asInt())
        assertTrue(json(ok)["version"].asInt() > v)
        val after = json(getBundle(spec.id, tok))
        val corrected = field(after, lows[0])!!
        assertEquals("corrected", corrected["source"].asText()); assertEquals("Corrected Value", corrected["value"].asText())
        assertEquals(fx.techId.toString(), corrected["confirmed_by"].asText()); assertFalse(corrected["needs_confirmation"].asBoolean())
        lows.drop(1).forEach { assertEquals(fx.techId.toString(), field(after, it)!!["confirmed_by"].asText()) }
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM field_value WHERE bundle_id = ? AND field_key = ?", Int::class.java, spec.id, lows[0]), "the OCR original is kept next to the correction")
        assertEquals(1, bundleAudit("bundle.fields.update", spec.id))

        // validation
        assertEquals(422, patchFields(spec.id, tok, mapOf("version" to after["version"].asInt(), "fields" to listOf(mapOf("field_key" to "worker.nothing_here", "confirm" to true)))).response.status)
        assertEquals(422, patchFields(spec.id, tok, mapOf("version" to after["version"].asInt(), "fields" to listOf(mapOf("field_key" to "worker.phone")))).response.status)
        assertEquals(422, patchFields(spec.id, tok, mapOf("version" to after["version"].asInt(), "fields" to emptyList<Any>())).response.status)

        val nobody = patchFields(spec.id, tok, mapOf("version" to after["version"].asInt(), "fields" to emptyList<Any>(), "accept" to true))
        assertEquals(409, nobody.response.status); assertEquals("no_record_yet", json(nobody)["code"].asText(), "a form cannot be ticked off while the worker has no record")
        val worker = newWorker(region = fx.region)
        assertEquals("person_differs", json(attach(spec.id, tok, worker))["code"].asText(), "the name on the form is somebody else's")
        assertEquals(200, attach(spec.id, tok, worker, sure = true).response.status)
        val attached = json(getBundle(spec.id, tok))["version"].asInt()
        val accepted = patchFields(spec.id, tok, mapOf("version" to attached, "fields" to emptyList<Any>(), "accept" to true))
        assertEquals(200, accepted.response.status); assertEquals("accepted", json(accepted)["status"].asText())
        assertEquals("accepted", json(getBundle(spec.id, tok))["status"].asText())
        // a late machine result never un-accepts a bundle
        assertEquals("accepted", owner.queryForObject("SELECT review_status FROM capture_bundle WHERE id = ?", String::class.java, spec.id))
    }

    @Test
    fun `attaching the worker re-encrypts every value under the worker keys and destroys the bundle key`() {
        val fx = fixture()
        val spec = fullBundle(fx)
        runMl(spec)
        val tok = techTok(fx)
        val before = json(getBundle(spec.id, superToken()))
        val worker = newWorker(region = fx.region)
        val r = attach(spec.id, tok, worker, sure = true)
        assertEquals(200, r.response.status, r.response.contentAsString)
        assertEquals(worker.toString(), json(r)["worker_id"].asText())
        // once the form is somebody's, the office reads it like the record: with a reason
        val closed = json(getBundle(spec.id, superToken()))
        assertTrue(closed["fields"].all { it["value"] == null && it["restricted"].asBoolean() }, closed["fields"].toString()); assertNull(closed["voice_notes"][0]["transcript_en"]); assertEquals(0, closed["suggestions"].size())
        val after = json(getBundle(spec.id, superToken(), "checking the form"))
        assertEquals("checking the form", owner.queryForObject("SELECT reason FROM audit_log WHERE action = 'bundle.read' AND entity_id = ? ORDER BY id DESC LIMIT 1", String::class.java, spec.id))
        assertEquals(before["fields"].toString(), after["fields"].toString(), "values are identical after re-keying (only the key changed)")
        assertEquals(before["voice_notes"][0]["transcript_en"], after["voice_notes"][0]["transcript_en"])
        val rows = owner.queryForList("SELECT field_key, value_enc FROM field_value WHERE bundle_id = ? AND source = 'ocr'", spec.id)
        rows.forEach { row ->
            val info = keyInfoOf(row["value_enc"] as ByteArray)
            val expectPurpose = when (row["field_key"]) { "worker.social_category" -> "social_category"; "worker.aadhaar_no" -> "aadhaar"; else -> "worker_data" }
            assertEquals("worker" to expectPurpose, info, row["field_key"] as String)
        }
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM data_key WHERE owner_type = 'bundle' AND owner_id = ? AND destroyed_at IS NULL", Int::class.java, spec.id))
        assertTrue(owner.queryForObject("SELECT count(*) FROM data_key WHERE owner_type = 'bundle' AND owner_id = ? AND destroyed_at IS NOT NULL", Int::class.java, spec.id)!! >= 3)
        assertEquals(200, attach(spec.id, tok, worker).response.status, "idempotent for the same worker")
        val other = newWorker(region = fx.region)
        assertEquals(409, attach(spec.id, tok, other).response.status)
        assertEquals(404, attach(BundleSpec().id, tok, worker).response.status)
    }

    @Test
    fun `a bundle created with its worker is encrypted under the worker keys and crypto-shredding makes it unreadable`() {
        val fx = fixture()
        val worker = newWorker(region = fx.region)
        val spec = BundleSpec(workerId = worker, fields = listOf(Triple("worker.full_name", "Shred Me", "typed"), Triple("worker.social_category", "ST", "typed")), scans = listOf(scan()))
        createBundle(fx, spec)
        val rows = owner.queryForList("SELECT field_key, value_enc FROM field_value WHERE bundle_id = ?", spec.id)
        assertEquals("worker" to "worker_data", keyInfoOf(rows.first { it["field_key"] == "worker.full_name" }["value_enc"] as ByteArray))
        assertEquals("worker" to "social_category", keyInfoOf(rows.first { it["field_key"] == "worker.social_category" }["value_enc"] as ByteArray))
        assertEquals("Shred Me", field(json(getBundle(spec.id, techTok(fx))), "worker.full_name")!!["value"].asText())
        assertEquals("ST", field(json(getBundle(spec.id, superToken(), "checking the form")), "worker.social_category")!!["value"].asText())

        allChecks(worker); keyService.destroyKeys(worker)
        val gone = json(getBundle(spec.id, techTok(fx)))
        val f = field(gone, "worker.full_name")!!
        assertNull(f["value"]); assertTrue(f["erased"].asBoolean())
        assertNotNull(gone["id"])
    }

    @org.springframework.beans.factory.annotation.Autowired lateinit var keyService: org.bocw.platform.crypto.KeyService
}
