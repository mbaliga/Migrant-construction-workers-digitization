package org.bocw.platform.capture

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BundleCreateTest : CaptureTestBase() {
    private fun code(r: org.springframework.test.web.servlet.MvcResult) = json(r)["code"].asText()
    private fun bundleCount(id: UUID) = owner.queryForObject("SELECT count(*) FROM capture_bundle WHERE id = ?", Int::class.java, id)!!

    @Test
    fun `create stores bundle, files and returns presigned PUT urls`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan("bocw_form_page1"), scan("bocw_form_page2"), scan("aadhaar_card")), voices = listOf(voice()))
        val r = postBundle(fx, bundleBody(spec, fx.kp))
        assertEquals(201, r.response.status, r.response.contentAsString)
        val body = json(r)
        assertEquals("awaiting_upload", body["bundle"]["status"].asText())
        assertEquals(3, body["bundle"]["scan_count"].asInt()); assertEquals(1, body["bundle"]["voice_note_count"].asInt())
        assertEquals(4, body["uploads"].size())
        val first = body["uploads"].first { it["id"].asText() == spec.scans[0].id.toString() }
        assertEquals("PUT", first["method"].asText())
        assertEquals("incoming/bundles/${spec.id}/scan/${spec.scans[0].id}", keyOf(first["url"].asText()), "phones upload to the staging key only")
        assertEquals("image/png", first["headers"]["content-type"].asText())
        assertEquals(spec.scans[0].bytes.size.toString(), first["headers"]["content-length"].asText())

        val row = owner.queryForMap("SELECT tech_id, device_id, region_id, sig_verified, review_status, processing_status, version, signed_payload_enc FROM capture_bundle WHERE id = ?", spec.id)
        assertEquals(fx.techId, row["tech_id"]); assertEquals(fx.deviceId, row["device_id"]); assertEquals(fx.region, row["region_id"])
        assertEquals(true, row["sig_verified"]); assertEquals("pending", row["review_status"]); assertEquals("pending", row["processing_status"])
        assertNotNull(row["signed_payload_enc"])
        val scans = owner.queryForList("SELECT doc_type, page, template, upload_status, ocr_status, object_key FROM document_scan WHERE bundle_id = ? ORDER BY doc_type", spec.id)
        assertEquals(listOf("aadhaar_card", "bocw_form_page1", "bocw_form_page2"), scans.map { it["doc_type"] })
        assertEquals(listOf("skipped", "pending", "pending"), scans.map { it["ocr_status"] }, "documents without a template are stored only")
        assertEquals(listOf(null, 1, 2), scans.map { (it["page"] as Number?)?.toInt() })
        assertTrue(scans.all { it["upload_status"] == "awaiting_upload" })
        assertEquals("awaiting_upload", owner.queryForObject("SELECT upload_status FROM voice_note WHERE bundle_id = ?", String::class.java, spec.id))
        assertEquals(1, bundleAudit("bundle.create", spec.id))
        // non-personal metadata only
        assertFalse(owner.queryForObject("SELECT manifest::text FROM capture_bundle WHERE id = ?", String::class.java, spec.id)!!.contains("fields"))
    }

    @Test
    fun `repeating the same bundle returns 200 with the existing record and fresh upload urls`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan()), voices = listOf(voice()))
        val body = bundleBody(spec, fx.kp)
        assertEquals(201, postBundle(fx, body).response.status)
        uploadAll(spec, spec.voices[0].id)
        completeUploads(fx, spec.id)   // the scan is uploaded, the voice note is not
        val again = postBundle(fx, body)
        assertEquals(200, again.response.status)
        assertEquals(spec.id.toString(), json(again)["bundle"]["id"].asText())
        assertEquals(listOf(spec.voices[0].id.toString()), json(again)["uploads"].map { it["id"].asText() }, "only the file still missing gets a new URL")
        assertEquals(1, bundleCount(spec.id))
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM document_scan WHERE bundle_id = ?", Int::class.java, spec.id))
        assertEquals(1, bundleAudit("bundle.create", spec.id), "a replay is not a second creation")
    }

    @Test
    fun `same id with a different payload_hash is 409 and changes nothing`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan()))
        assertEquals(201, postBundle(fx, bundleBody(spec, fx.kp)).response.status)
        val changed = BundleSpec(id = spec.id, scans = spec.scans, lat = 18.0)   // properly signed, but a different payload
        val r = postBundle(fx, bundleBody(changed, fx.kp))
        assertEquals(409, r.response.status)
        assertEquals("payload_hash_mismatch", code(r))
        assertEquals(17.385044, owner.queryForObject("SELECT lat FROM capture_bundle WHERE id = ?", Double::class.java, spec.id))
        assertEquals(1, bundleAudit("bundle.create.rejected", spec.id, "payload_hash_mismatch"))
    }

    @Test
    fun `another technician cannot claim an existing bundle id`() {
        val fx = fixture(); val other = fixture(fx.region)
        val spec = BundleSpec(scans = listOf(scan()))
        val body = bundleBody(spec, fx.kp)
        assertEquals(201, postBundle(fx, body).response.status)
        val r = postBundle(other, bundleBody(spec, other.kp), token = techToken(other.techId, other.deviceId, other.region))
        assertEquals(409, r.response.status); assertEquals("bundle_id_in_use", code(r))
    }

    @Test
    fun `a signature by another key is 422 and nothing is stored except an audit entry`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan()))
        val r = postBundle(fx, bundleBody(spec, newEcKeyPair()))
        assertEquals(422, r.response.status)
        assertEquals("invalid_signature", code(r))
        assertTrue(r.response.contentType!!.startsWith("application/problem+json"))
        assertNotNull(json(r)["request_id"])
        assertEquals(0, bundleCount(spec.id))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM document_scan WHERE bundle_id = ?", Int::class.java, spec.id))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM job WHERE bundle_id = ?", Int::class.java, spec.id))
        assertEquals(1, bundleAudit("bundle.create.rejected", spec.id, "invalid_signature"))
        // garbage signature bytes (valid base64, not DER)
        val env = envelope(BundleSpec(scans = listOf(scan())))
        val bad = mapper.writeValueAsString(env + mapOf("payload_hash" to hex(sha256(org.bocw.shared.canonical.CanonicalJson.canonicalize(mapper.writeValueAsString(env)).toByteArray())), "signature" to b64(ByteArray(70))))
        assertEquals(422, postBundle(fx, bad).response.status)
    }

    @Test
    fun `payload_hash that is not the SHA-256 of the canonical envelope is 422`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan()))
        val r = postBundle(fx, signedBody(envelope(spec), fx.kp, hashOverride = "ab".repeat(32)))
        assertEquals(422, r.response.status)
        assertEquals("payload_hash_invalid", code(r))
        assertEquals(0, bundleCount(spec.id))
    }

    @Test
    fun `tampering with any signed field after signing is detected`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan()))
        val signed = mapper.readTree(bundleBody(spec, fx.kp)) as com.fasterxml.jackson.databind.node.ObjectNode
        signed.put("lat", 12.5)   // move the capture location after signing
        val r = postBundle(fx, mapper.writeValueAsString(signed))
        assertEquals(422, r.response.status); assertEquals("payload_hash_invalid", code(r))
    }

    @Test
    fun `the canonical form makes key order and number spelling irrelevant`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan()))
        val env = envelope(spec)
        val body = signedBody(env, fx.kp)
        // re-serialise reversed with different number spellings: lat 17.385044 -> 1.7385044E1, accuracy 8.5 -> 8.50
        val tree = mapper.readTree(body) as com.fasterxml.jackson.databind.node.ObjectNode
        val rewritten = "{" + tree.fieldNames().asSequence().toList().reversed().joinToString(",") { k ->
            "\"$k\":" + when (k) { "lat" -> "1.7385044E1"; "gps_accuracy_m" -> "8.50"; else -> mapper.writeValueAsString(tree[k]) }
        } + "}"
        assertEquals(201, postBundle(fx, rewritten).response.status)
    }

    @Test
    fun `ids must be UUIDv7 and bodies are validated without echoing values`() {
        val fx = fixture()
        val v4 = BundleSpec(id = UUID.randomUUID(), scans = listOf(scan()))
        val r = postBundle(fx, bundleBody(v4, fx.kp))
        assertEquals(422, r.response.status)
        assertEquals("validation_failed", code(r))
        assertTrue(json(r)["errors"].any { it["field"].asText() == "id" && it["code"].asText() == "invalid_uuid_v7" })
        assertEquals(0, bundleCount(v4.id))

        val secret = "Konda-Ramayya-9000000001"
        val env = envelope(BundleSpec(scans = listOf(scan()), fields = listOf(Triple("worker.full_name", secret, "typed"), Triple("Bad Key", "x", "typed"), Triple("worker.phone", "1", "ocr"))))
        env["surprise"] = "x"
        val r2 = postBundle(fx, signedBody(env, fx.kp))
        assertEquals(422, r2.response.status)
        val text = r2.response.contentAsString
        assertFalse(text.contains(secret))
        val errs = json(r2)["errors"].map { it["field"].asText() + ":" + it["code"].asText() }
        assertTrue("manifest.fields[1].field_key:invalid_field_key" in errs && "manifest.fields[2].source:invalid_source" in errs && "body.unknown_field:not_allowed" in errs, errs.toString())
        assertEquals(400, postBundle(fx, "{not json").response.status)
        val empty = postBundle(fx, signedBody(envelope(BundleSpec()), fx.kp))
        assertEquals(422, empty.response.status)
        assertTrue(json(empty)["errors"].any { it["code"].asText() == "empty_bundle" })
    }

    @Test
    fun `unknown shift or worker and devices that are revoked or not bound are rejected`() {
        val fx = fixture()
        val r = postBundle(fx, bundleBody(BundleSpec(scans = listOf(scan()), shiftId = UUID.randomUUID(), workerId = UUID.randomUUID()), fx.kp))
        assertEquals(422, r.response.status)
        val fields = json(r)["errors"].map { it["field"].asText() }
        assertTrue("shift_id" in fields && "worker_id" in fields)

        val (dev, kp) = newDevice(fx.techId, revoked = true)
        val revoked = postBundle(fx, bundleBody(BundleSpec(scans = listOf(scan())), kp), token = techToken(fx.techId, dev, fx.region))
        assertEquals(401, revoked.response.status, "a token bound to a revoked device is dead at the JWT filter")
        val unbound = postBundle(fx, bundleBody(BundleSpec(scans = listOf(scan())), fx.kp), token = techToken(fx.techId, null, fx.region))
        assertEquals(403, unbound.response.status); assertEquals("device_required", code(unbound))
        // worker role / anonymous
        val w = workerLogin(randomPhone().also { newWorker(it, fx.region) })["access_token"].asText()
        assertEquals(403, postBundle(fx, bundleBody(BundleSpec(scans = listOf(scan())), fx.kp), token = w).response.status)
        assertEquals(401, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/v1/bundles").contentType("application/json").content("{}")).andReturn().response.status)
    }

    @Test
    fun `typed and corrected fields are stored encrypted and a bundle without files is complete at once`() {
        val fx = fixture()
        val spec = BundleSpec(fields = listOf(Triple("worker.full_name", "Test Person", "typed"), Triple("worker.full_name", "Test Person Corrected", "corrected"), Triple("worker.social_category", "SC", "typed")))
        val r = postBundle(fx, bundleBody(spec, fx.kp))
        assertEquals(201, r.response.status, r.response.contentAsString)
        assertEquals("extracted", json(r)["bundle"]["status"].asText())
        assertEquals(0, json(r)["uploads"].size())
        val blobs = owner.queryForList("SELECT field_key, value_enc FROM field_value WHERE bundle_id = ?", spec.id)
        assertEquals(3, blobs.size)
        blobs.forEach { assertFalse(String(it["value_enc"] as ByteArray, Charsets.ISO_8859_1).contains("Test Person")) }
        val social = blobs.first { it["field_key"] == "worker.social_category" }["value_enc"] as ByteArray
        assertEquals("bundle" to "social_category", keyInfoOf(social))
        assertEquals("bundle" to "bundle", keyInfoOf(blobs.first { it["field_key"] == "worker.full_name" }["value_enc"] as ByteArray))
        val d = json(getBundle(spec.id, techTok(fx)))
        assertEquals("Test Person Corrected", field(d, "worker.full_name")!!["value"].asText())
        assertEquals("corrected", field(d, "worker.full_name")!!["source"].asText())
        assertNull(field(d, "worker.social_category")!!["value"])
    }
}
