package org.bocw.platform.fieldops

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.fieldops.FieldopsTestBase.Companion.LAT_A
import org.bocw.platform.fieldops.FieldopsTestBase.Companion.LAT_B
import org.bocw.platform.fieldops.FieldopsTestBase.Companion.LNG_A
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult

class ShiftFlowTest : FieldopsTestBase() {
    private fun code(r: MvcResult) = json(r)["code"].asText()
    private fun at(fx: Fx, offsetSeconds: Long = 0) = clock.now.plusSeconds(offsetSeconds)

    @Test
    fun `valid check-in and check-out`() {
        val fx = fixture()
        val p = payload(fx, at(fx))
        val r = checkIn(fx, p)
        assertEquals(201, r.response.status, r.response.contentAsString)
        val body = json(r)
        assertEquals("open", body["shift"]["status"].asText())
        assertEquals(fx.techId.toString(), body["shift"]["tech_id"].asText())
        assertTrue(body["event"]["in_geofence"].asBoolean())
        assertTrue(flags(r).isEmpty())
        assertFalse(body["event"]["replayed"].asBoolean())
        // stored signature and canonical payload
        val row = owner.queryForMap("SELECT check_in_sig, check_in_payload, region_id, version FROM shift WHERE id = ?::uuid", body["shift"]["id"].asText())
        assertEquals(fx.region, row["region_id"])
        assertNotNull(row["check_in_sig"])
        assertTrue((row["check_in_payload"] as String).startsWith("{\"accuracy\":10,\"device_id\""), row["check_in_payload"] as String)

        val cur = current(fx)
        assertEquals(200, cur.response.status)
        assertEquals(body["shift"]["id"].asText(), json(cur)["id"].asText())

        clock.now = clock.now.plusSeconds(8 * 3600)
        val out = checkOut(fx, payload(fx, clock.now, lat = LAT_A + 0.0002))
        assertEquals(200, out.response.status, out.response.contentAsString)
        val o = json(out)["shift"]
        assertEquals("closed", o["status"].asText())
        assertEquals(body["shift"]["id"].asText(), o["id"].asText())
        assertNotNull(o["check_out_at"])
        assertTrue(o["out_geofence"].asBoolean())
        assertEquals(1, shiftCount(fx.techId))
        assertEquals(2, eventCount(fx.techId))
        assertNotNull(owner.queryForObject("SELECT check_out_sig FROM shift WHERE tech_id = ?", ByteArray::class.java, fx.techId))
        assertEquals(404, current(fx).response.status)
        assertEquals("no_open_shift", code(current(fx)))
        assertEquals(1, auditCount("shift.check_in", fx.techId))
        assertEquals(1, auditCount("shift.check_out", fx.techId))
        // a new shift can be opened afterwards
        assertEquals(201, checkIn(fx, payload(fx, clock.now.plusSeconds(60))).response.status)
    }

    @Test
    fun `bad signature is 401 problem+json and audited, nothing stored`() {
        val fx = fixture()
        val other = newEcKeyPair()
        val r = checkIn(fx, payload(fx, at(fx)), kp = other)
        assertEquals(401, r.response.status)
        assertTrue(r.response.contentType!!.startsWith("application/problem+json"))
        assertEquals("invalid_signature", code(r))
        assertNotNull(json(r)["request_id"])
        assertEquals(0, shiftCount(fx.techId)); assertEquals(0, eventCount(fx.techId))
        assertEquals(1, auditCount("shift.check_in.rejected", fx.techId, "invalid_signature"))
        // garbage signature encodings
        val p = payload(fx, at(fx, 1))
        val tok = techToken(fx.techId, fx.deviceId, fx.region)
        val notB64 = send("/v1/shifts/check-in", mapper.writeValueAsString(mapOf("payload" to p, "signature" to "!!!")), tok)
        assertEquals(422, notB64.response.status)
        val junk = send("/v1/shifts/check-in", mapper.writeValueAsString(mapOf("payload" to p, "signature" to b64(ByteArray(70)))), tok)
        assertEquals(401, junk.response.status)
    }

    @Test
    fun `tampered payload fails verification`() {
        val fx = fixture()
        val p = payload(fx, at(fx))
        val signed = mapper.readTree(body(p, fx.kp))
        val tampered = mapper.createObjectNode().apply {
            set<com.fasterxml.jackson.databind.JsonNode>("payload", signed["payload"].deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("lat", LAT_A + 0.0001))
            set<com.fasterxml.jackson.databind.JsonNode>("signature", signed["signature"])
        }
        val r = send("/v1/shifts/check-in", mapper.writeValueAsString(tampered), techToken(fx.techId, fx.deviceId, fx.region))
        assertEquals(401, r.response.status)
        assertEquals("invalid_signature", code(r))
        assertEquals(0, shiftCount(fx.techId))
    }

    @Test
    fun `non-canonical but equivalent JSON text verifies`() {
        val fx = fixture()
        val p = payload(fx, at(fx), lat = 17.385, accuracy = 12.5)
        val sig = mapper.readTree(body(p, fx.kp))["signature"].asText()
        // reordered keys, whitespace, trailing zeros, exponent notation
        val text = """ { "signature" : "$sig", "payload" : { "nonce":"${p["nonce"]}", "site_id":"${p["site_id"]}", "device_timestamp":"${p["device_timestamp"]}",
            "accuracy":1.25E1, "lng":78.48670, "lat":17.3850, "device_id":"${p["device_id"]}", "tech_id":"${p["tech_id"]}" } } """
        val r = send("/v1/shifts/check-in", text, techToken(fx.techId, fx.deviceId, fx.region))
        assertEquals(201, r.response.status, r.response.contentAsString)
    }

    @Test
    fun `revoked device and foreign device are rejected`() {
        val fx = fixture()
        val (revoked, kpR) = newDevice(fx.techId, revoked = true)
        val r = checkIn(fx, payload(fx, at(fx), device = revoked), kp = kpR)
        assertEquals(403, r.response.status)
        assertEquals("device_revoked", code(r))
        assertEquals(1, auditCount("shift.check_in.rejected", fx.techId, "device_revoked"))

        val other = fixture()
        val r2 = checkIn(fx, payload(fx, at(fx), device = other.deviceId), kp = other.kp)
        assertEquals("device_not_owned", code(r2)); assertEquals(403, r2.response.status)
        // unknown device
        val r3 = checkIn(fx, payload(fx, at(fx), device = UUID.randomUUID()))
        assertEquals("device_not_owned", code(r3))
        // one device of this tech cannot sign in the name of another
        val (second, kp2) = newDevice(fx.techId)
        assertEquals("invalid_signature", code(checkIn(fx, payload(fx, at(fx), device = second), kp = fx.kp)))
        assertEquals(0, shiftCount(fx.techId))
    }

    @Test
    fun `a check-in signed before the phone got a new key still counts, until that key is revoked`() {
        val fx = fixture()
        val (earlier, kpE) = newDevice(fx.techId)
        val r = checkIn(fx, payload(fx, at(fx), device = earlier), kp = kpE)      // the session is the new device's
        assertEquals(201, r.response.status, r.response.contentAsString)
        assertEquals(1, shiftCount(fx.techId))
    }

    @Test
    fun `wrong tech and wrong role`() {
        val fx = fixture()
        val other = fixture(fx.region)
        // payload names another tech
        assertEquals("tech_mismatch", code(checkIn(fx, payload(fx, at(fx), tech = other.techId))))
        // other tech's token with this tech's signed payload
        val r = checkIn(fx, payload(fx, at(fx)), token = techToken(other.techId, other.deviceId, other.region))
        assertEquals(403, r.response.status); assertEquals("tech_mismatch", code(r))
        // no token / admin token
        assertEquals(401, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/v1/shifts/check-in").contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().response.status)
        assertEquals(403, send("/v1/shifts/check-in", "{}", superToken()).response.status)
        assertEquals(0, shiftCount(fx.techId))
    }

    @Test
    fun `site must belong to the techs region`() {
        val fx = fixture()
        val foreignSite = newSite(newRegion(), LAT_A, LNG_A)
        val r = checkIn(fx, payload(fx, at(fx), site = foreignSite))
        assertEquals(403, r.response.status); assertEquals("site_not_assigned", code(r))
        assertEquals("site_not_assigned", code(checkIn(fx, payload(fx, at(fx, 1), site = UUID.randomUUID()))))
    }

    @Test
    fun `replay protection and idempotent retry`() {
        val fx = fixture()
        val p = payload(fx, at(fx))
        val first = checkIn(fx, p)
        assertEquals(201, first.response.status)
        // identical signed event again: same result, nothing written
        val again = checkIn(fx, p)
        assertEquals(200, again.response.status)
        assertTrue(json(again)["event"]["replayed"].asBoolean())
        assertEquals(json(first)["shift"]["id"], json(again)["shift"]["id"])
        assertEquals(1, shiftCount(fx.techId)); assertEquals(1, eventCount(fx.techId))
        // same nonce, different content (re-signed): replay
        val sameNonce = checkIn(fx, payload(fx, at(fx, 30), nonce = p["nonce"] as String))
        assertEquals(409, sameNonce.response.status); assertEquals("replay_detected", code(sameNonce))
        // same device timestamp, new nonce: replay
        val sameTime = checkIn(fx, payload(fx, at(fx)))
        assertEquals("replay_detected", code(sameTime))
        // a captured check-in cannot be reused as check-out
        val asOut = checkOut(fx, p)
        assertEquals(409, asOut.response.status); assertEquals("replay_detected", code(asOut))
        // explicit event binding
        val wrongEvent = checkOut(fx, payload(fx, at(fx, 60), event = "check_in"))
        assertEquals(422, wrongEvent.response.status)
        assertEquals("event_mismatch", json(wrongEvent)["errors"][0]["code"].asText())
        assertEquals(200, checkOut(fx, payload(fx, at(fx, 90), event = "check_out")).response.status)
        assertEquals(2, eventCount(fx.techId))
    }

    @Test
    fun `geofence rule with accuracy buffer`() {
        data class Case(val lat: Double, val acc: Double, val inside: Boolean)
        // polygon edge at LAT_A + 0.001; +0.0005 deg is ~55.6 m outside the edge
        val cases = listOf(
            Case(LAT_A, 10.0, true),
            Case(LAT_A + 0.001, 5.0, true),           // on the boundary (ST_Covers)
            Case(LAT_A + 0.0015, 10.0, false),        // 55 m out, accuracy 10 m
            Case(LAT_A + 0.0015, 80.0, true),         // 55 m out, accuracy 80 m reaches the polygon
            Case(LAT_A + 0.0015, 50_000.0, true),     // 55 m out, huge accuracy is capped at 100 m, which still reaches the polygon
            Case(LAT_A + 0.0030, 50_000.0, false),    // 222 m out, huge accuracy only buys 100 m
            Case(LAT_A + 0.02, 5.0, false),
        )
        cases.forEachIndexed { i, c ->
            val fx = fixture()
            val r = checkIn(fx, payload(fx, at(fx), lat = c.lat, accuracy = c.acc))
            assertEquals(201, r.response.status, "case $i")
            val expected = c.inside
            assertEquals(expected, json(r)["event"]["in_geofence"].asBoolean(), "case $i")
            assertEquals(!expected, "out_of_geofence" in flags(r), "case $i")
            assertEquals(expected, owner.queryForObject("SELECT in_geofence FROM shift WHERE tech_id = ?", Boolean::class.java, fx.techId), "case $i")
            if (!expected) assertTrue("out_of_geofence" in json(r)["shift"]["integrity_flags"].map { it.asText() })
        }
        // site without a geofence: unknown, not flagged
        val fx = fixture()
        val open = newSite(fx.region, 0.0, null, withFence = false)
        val r = checkIn(fx, payload(fx, at(fx), site = open))
        assertEquals(201, r.response.status)
        assertTrue(json(r)["event"].path("in_geofence").isMissingNode)
        assertTrue(flags(r).isEmpty())
    }

    @Test
    fun `clock skew edge exactly five minutes versus just over`() {
        fun run(offsetMillis: Long): Set<String> {
            val fx = fixture()
            val r = checkIn(fx, payload(fx, clock.now.plusMillis(offsetMillis)))
            assertEquals(201, r.response.status, r.response.contentAsString)
            return flags(r)
        }
        assertTrue(run(-300_000).isEmpty())
        assertEquals(setOf("clock_skew"), run(-301_000))
        assertTrue(run(300_000).isEmpty())
        assertEquals(setOf("clock_skew"), run(300_001))
        // flagged event is accepted and the flag is stored on the shift
        val fx = fixture()
        val r = checkIn(fx, payload(fx, clock.now.minus(Duration.ofHours(2))))
        assertEquals(201, r.response.status)
        assertEquals(listOf("clock_skew"), json(r)["shift"]["integrity_flags"].map { it.asText() })
        assertEquals("{clock_skew}", owner.queryForObject("SELECT integrity_flags::text FROM shift WHERE tech_id = ?", String::class.java, fx.techId))
    }

    @Test
    fun `impossible travel with real geometry`() {
        val fx = fixture()
        val dist = owner.queryForObject(
            "SELECT ST_Distance(ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography)", Double::class.java, LNG_A, LAT_A, LNG_A, LAT_B,
        )!!
        assertTrue(dist in 79_000.0..81_000.0, "dist=$dist")
        val t0 = clock.now
        val first = checkIn(fx, payload(fx, t0))
        assertTrue(flags(first).isEmpty(), "first event is never travel-flagged")
        // check-out at site A's id but reported ~80 km away, 20 minutes later (240 km/h)
        clock.now = t0.plusSeconds(20 * 60)
        val out = checkOut(fx, payload(fx, clock.now, lat = LAT_B, site = fx.siteA))
        assertEquals(200, out.response.status, out.response.contentAsString)
        assertEquals(setOf("impossible_travel", "out_of_geofence"), flags(out))
        assertEquals(setOf("impossible_travel", "out_of_geofence"), json(out)["shift"]["integrity_flags"].map { it.asText() }.toSet())

        // second tech: normal check-out at A, then check-in at B 80 km away 20 minutes later
        val fy = fixture()
        val s0 = clock.now
        assertEquals(201, checkIn(fy, payload(fy, s0)).response.status)
        assertEquals(200, checkOut(fy, payload(fy, s0.plusSeconds(3600))).response.status)
        clock.now = s0.plusSeconds(3600 + 20 * 60)
        val atB = checkIn(fy, payload(fy, clock.now, lat = LAT_B, site = fy.siteB))
        assertEquals(201, atB.response.status, atB.response.contentAsString)
        assertEquals(setOf("impossible_travel"), flags(atB))
        assertTrue(json(atB)["event"]["in_geofence"].asBoolean())

        // same distance but 3 hours later: 27 km/h, fine
        val fz = fixture()
        val z0 = clock.now
        checkIn(fz, payload(fz, z0)); checkOut(fz, payload(fz, z0.plusSeconds(60)))
        clock.now = z0.plusSeconds(3 * 3600)
        assertTrue(flags(checkIn(fz, payload(fz, clock.now, lat = LAT_B, site = fz.siteB))).isEmpty())

        // tiny time delta, a few metres apart: not flagged
        val fw = fixture()
        val w0 = clock.now
        checkIn(fw, payload(fw, w0))
        assertTrue(flags(checkOut(fw, payload(fw, w0.plusMillis(1500), lat = LAT_A + 0.0001))).isEmpty())
    }

    @Test
    fun `mock location reported by the client is flagged but accepted`() {
        val fx = fixture()
        val r = checkIn(fx, payload(fx, at(fx), mock = true))
        assertEquals(201, r.response.status)
        assertEquals(setOf("mock_location"), flags(r))
        val fy = fixture()
        assertTrue(flags(checkIn(fy, payload(fy, at(fy), mock = false))).isEmpty())
        val fz = fixture()
        assertEquals(422, checkIn(fz, payload(fz, at(fz)).also { it["mock_location"] = "yes" }).response.status)
    }

    @Test
    fun `double check-in and check-out without a shift`() {
        val fx = fixture()
        val noShift = checkOut(fx, payload(fx, at(fx)))
        assertEquals(409, noShift.response.status); assertEquals("no_open_shift", code(noShift))
        assertEquals(201, checkIn(fx, payload(fx, at(fx, 1))).response.status)
        val dup = checkIn(fx, payload(fx, at(fx, 2)))
        assertEquals(409, dup.response.status)
        assertTrue(dup.response.contentType!!.startsWith("application/problem+json"))
        assertEquals("shift_already_open", code(dup))
        assertEquals(1, shiftCount(fx.techId))
        assertEquals(1, auditCount("shift.check_in.rejected", fx.techId, "shift_already_open"))
        // check-out validation
        assertEquals("site_mismatch", code(checkOut(fx, payload(fx, at(fx, 3), site = fx.siteB))))
        assertEquals("timestamp_before_check_in", code(checkOut(fx, payload(fx, at(fx, -600)))))
        assertEquals(200, checkOut(fx, payload(fx, at(fx, 4))).response.status)
        assertEquals("no_open_shift", code(checkOut(fx, payload(fx, at(fx, 5)))))
    }

    @Test
    fun `a check-in with a clock that was a day ahead can be ended once the clock is right`() {
        val fx = fixture()
        assertEquals(201, checkIn(fx, payload(fx, at(fx, 86_400))).response.status)
        assertEquals("timestamp_before_check_in", code(checkOut(fx, payload(fx, at(fx, -600)))))
        assertEquals(200, checkOut(fx, payload(fx, at(fx, 60))).response.status)
    }

    @Test
    fun `malformed bodies and validation`() {
        val fx = fixture()
        val tok = techToken(fx.techId, fx.deviceId, fx.region)
        assertEquals(400, send("/v1/shifts/check-in", "{not json", tok).response.status)
        assertEquals("malformed_json", code(send("/v1/shifts/check-in", "{\"payload\":{},\"payload\":{}}", tok)))
        val missing = send("/v1/shifts/check-in", "{\"payload\":{\"lat\":91.7531864297},\"signature\":\"AAAA\"}", tok)
        assertEquals(422, missing.response.status)
        assertEquals("validation_failed", code(missing))
        val fields = json(missing)["errors"].map { it["field"].asText() }
        assertTrue("payload.lat" in fields && "payload.tech_id" in fields && "payload.nonce" in fields, fields.toString())
        // A long, distinctive sentinel: a bare "91" also matches random request ids.
        assertFalse(missing.response.contentAsString.contains("7531864297"), "must not echo values")
        val p = payload(fx, at(fx)).also { it["surprise"] = 1 }
        assertEquals(422, checkIn(fx, p).response.status)
        val noZ = payload(fx, at(fx)).also { it["device_timestamp"] = "2026-01-05T10:00:00+05:30" }
        assertEquals(422, checkIn(fx, noZ).response.status)
        assertEquals(422, checkIn(fx, payload(fx, at(fx)).also { it["nonce"] = "short" }).response.status)
        assertEquals(0, shiftCount(fx.techId))
    }

    @Test
    fun `published signing test vector verifies`() {
        // Same vector as docs/signing.md: fixed device key, canonical payload and signature (made once with Java SHA256withECDSA).
        val canonical = org.bocw.shared.canonical.CanonicalJson.canonicalize(
            """{"tech_id":"0190a1b2-0000-7000-8000-00000000e001","device_id":"0190a1b2-0000-7000-8000-00000000d001","lat":17.385044,"lng":78.486671,"accuracy":12.50,
               "device_timestamp":"2026-01-05T04:30:00Z","site_id":"0190a1b2-0000-7000-8000-00000000a001","mock_location":false,"nonce":"k3J9x0Qe7mTn2VbA"}""",
        )
        assertEquals(
            """{"accuracy":12.5,"device_id":"0190a1b2-0000-7000-8000-00000000d001","device_timestamp":"2026-01-05T04:30:00Z","lat":17.385044,"lng":78.486671,"mock_location":false,"nonce":"k3J9x0Qe7mTn2VbA","site_id":"0190a1b2-0000-7000-8000-00000000a001","tech_id":"0190a1b2-0000-7000-8000-00000000e001"}""",
            canonical,
        )
        val pub = java.util.Base64.getDecoder().decode(VECTOR_PUBLIC_KEY)
        val v = org.bocw.platform.fieldops.identity.DeviceSignatureVerifier()
        assertTrue(v.verifyBase64(pub, canonical.toByteArray(), VECTOR_SIGNATURE))
        assertFalse(v.verifyBase64(pub, canonical.replace("17.385044", "17.385045").toByteArray(), VECTOR_SIGNATURE))
    }

    @Test
    fun `admin listing is region scoped by RLS and audited`() {
        val hydRegion = org.bocw.platform.identity.DevAdminSeeder.demoId("district:Hyderabad")
        val a = fixture(hydRegion)
        val b = fixture() // some other region
        assertEquals(201, checkIn(a, payload(a, at(a), mock = true)).response.status)
        assertEquals(201, checkIn(b, payload(b, at(b))).response.status)

        fun list(token: String, query: String = "") = mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/admin/shifts$query").header("Authorization", "Bearer $token"),
        ).andReturn()
        fun techs(r: MvcResult) = json(r)["items"].map { it["tech_id"].asText() }.toSet()

        val hyd = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")
        val asHyd = list(hyd, "?limit=200")
        assertEquals(200, asHyd.response.status, asHyd.response.contentAsString)
        assertTrue(a.techId.toString() in techs(asHyd))
        assertFalse(b.techId.toString() in techs(asHyd))
        assertTrue(techs(list(hyd, "?tech_id=${b.techId}")).isEmpty(), "other region's tech is invisible even when asked for by id")
        val wgl = adminToken("wgl@demo.bocw.example", "dev-wgl-1234")
        assertFalse(a.techId.toString() in techs(list(wgl, "?limit=200")))
        val sup = superToken()
        val all = techs(list(sup, "?limit=200"))
        assertTrue(a.techId.toString() in all && b.techId.toString() in all)

        // filters
        assertEquals(setOf(a.techId.toString()), techs(list(sup, "?tech_id=${a.techId}")))
        assertEquals(setOf(a.techId.toString()), techs(list(sup, "?tech_id=${a.techId}&flagged=true")))
        assertTrue(techs(list(sup, "?tech_id=${b.techId}&flagged=true")).isEmpty())
        assertEquals(setOf(b.techId.toString()), techs(list(sup, "?tech_id=${b.techId}&flagged=false")))
        val from = clock.now.minusSeconds(3600); val to = clock.now.plusSeconds(3600)
        assertEquals(setOf(a.techId.toString()), techs(list(sup, "?tech_id=${a.techId}&from=$from&to=$to")))
        assertTrue(techs(list(sup, "?tech_id=${a.techId}&from=$to")).isEmpty())
        assertTrue(techs(list(sup, "?tech_id=${a.techId}&to=$from")).isEmpty())
        val one = json(list(sup, "?tech_id=${a.techId}"))["items"][0]
        assertEquals(listOf("mock_location"), one["integrity_flags"].map { it.asText() })
        assertEquals(1, json(list(sup, "?limit=1"))["items"].size())
        assertTrue(json(list(sup, "?limit=1"))["has_more"].asBoolean())

        // audited, with the actor
        assertTrue(owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'shift.list' AND actor_role = 'district_coordinator'", Int::class.java)!! >= 1)
        // a field tech cannot use the admin endpoint; unauthenticated 401
        assertEquals(403, list(techToken(a.techId, a.deviceId, a.region)).response.status)
        assertEquals(401, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/admin/shifts")).andReturn().response.status)
        assertEquals(400, list(sup, "?tech_id=nope").response.status)
    }

    @Test
    fun `the office writes down a work site, the techs of that district get it, and check in there`() {
        val hyd = adminToken("hyd@demo.bocw.example", "dev-hyd-1234"); val wgl = adminToken("wgl@demo.bocw.example", "dev-wgl-1234")
        fun call(method: org.springframework.http.HttpMethod, path: String, token: String, body: Any? = null): MvcResult = mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(method, path).header("Authorization", "Bearer $token").contentType(MediaType.APPLICATION_JSON)
                .content(body?.let(mapper::writeValueAsString) ?: ""),
        ).andReturn()
        val get = org.springframework.http.HttpMethod.GET; val post = org.springframework.http.HttpMethod.POST; val put = org.springframework.http.HttpMethod.PUT
        val region = json(call(get, "/v1/me/regions", hyd)).first { !it["district"].isNull }["id"].asText()
        val fx = fixture(UUID.fromString(region)); val tech = techToken(fx.techId, fx.deviceId, fx.region)
        fun wanted(name: String, type: String = "labour camp") = mapOf("name" to name, "site_type" to type, "region_id" to region)
        assertEquals(403, call(post, "/v1/sites", wgl, wanted("Not mine")).response.status); assertEquals(403, call(post, "/v1/sites", tech, wanted("Not mine")).response.status)
        assertEquals(422, call(post, "/v1/sites", hyd, wanted("x")).response.status); assertEquals(422, call(post, "/v1/sites", hyd, wanted("Camp", "palace")).response.status)
        val made = json(call(post, "/v1/sites", hyd, wanted("  Sample   Camp ")).also { assertEquals(201, it.response.status, it.response.contentAsString) })
        assertEquals("Sample Camp", made["name"].asText()); val id = made["id"].asText()
        fun names(token: String) = json(call(get, "/v1/sites", token)).associate { it["id"].asText() to it["name"].asText() }
        assertEquals("Sample Camp", names(hyd)[id]); assertFalse(id in names(wgl))
        assertEquals(404, call(put, "/v1/sites/$id", wgl, wanted("Theirs")).response.status)
        assertEquals("Sample Camp 2", json(call(put, "/v1/sites/$id", hyd, wanted("Sample Camp 2", "naka")))["name"].asText())
        // the sample district is shared by all tests, so its first sync can have several pages
        var page = json(call(get, "/v1/sync?limit=200", tech)); val synced = StringBuilder(page.toString())
        while (page["has_more"].asBoolean()) { page = json(call(get, "/v1/sync?limit=200&since=" + page["next_cursor"].asText(), tech)); synced.append(page) }
        assertTrue(synced.contains("Sample Camp 2"), "it comes to the phone with the next sync")
        val r = checkIn(fx, payload(fx, at(fx), site = UUID.fromString(id)))
        assertEquals(201, r.response.status, r.response.contentAsString); assertTrue(flags(r).isEmpty())
    }

    @Test
    fun `current shift only shows the callers own open shift`() {
        val fx = fixture(); val other = fixture(fx.region)
        assertEquals(404, current(fx).response.status)
        checkIn(other, payload(other, at(other)))
        assertEquals(404, current(fx).response.status)
    }

    companion object {
        const val VECTOR_PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEBHM6ZTNDUnPCdfPoCBUctkJMQNgFhGwRl6fTkfvGTxHK0dd+VlEA0D5psl0JMIzCVvzZrhjicV3aZQErlxFOCg=="
        const val VECTOR_SIGNATURE = "MEQCID4lmBiwKTcseyhVRHZjTgZEv01aEI05ineHZrXMXLT9AiA8Er3+zEozCXVjQhMno5yN3EI+ZIRcN92EHWYT/Pdesg=="
    }
}
