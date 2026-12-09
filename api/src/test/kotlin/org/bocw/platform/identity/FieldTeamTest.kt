package org.bocw.platform.identity

import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.bocw.platform.fieldops.identity.TechLoginChallenge
import org.bocw.platform.jobs.JobRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch

/** Plan §6.1: tech CRUD, region limits (API and database), invites by SMS / in person, exit, device list, credential purge. */
@ExtendWith(OutputCaptureExtension::class)
class FieldTeamTest : IdentityTestBase() {
    @Autowired lateinit var runner: JobRunner
    @Autowired lateinit var purgeJob: CredentialPurgeJob

    private val hyd get() = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")
    private val wgl get() = adminToken("wgl@demo.bocw.example", "dev-wgl-1234")
    private val state get() = adminToken("state@demo.bocw.example", "dev-state-1234")

    private fun getJson(path: String, token: String): MvcResult = mvc.perform(get(path).header("Authorization", "Bearer $token")).andReturn()

    private fun patchJson(path: String, token: String, body: Any): MvcResult = mvc.perform(
        patch(path).header("Authorization", "Bearer $token").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)),
    ).andReturn()

    private fun createTech(token: String = hyd, region: UUID = AdminDemo.HYD, phone: String = randomPhone(), extra: Map<String, Any?> = emptyMap()): MvcResult =
        mvc.perform(postJson("/v1/admin/techs", mapOf("full_name" to "Fake Tech Person", "phone" to phone, "assigned_region_id" to region.toString(),
            "languages" to listOf("te", "HI"), "employment_type" to "contract") + extra, token)).andReturn()

    private fun digits(phone: String) = phone.removePrefix("+91")

    // ================================================================== CRUD + region limits

    @Test
    fun `create, list without phone, read, patch with version, region limits`() {
        val phone = randomPhone()
        val r = createTech(phone = phone)
        assertEquals(201, r.response.status, r.response.contentAsString)
        val t = json(r)
        val id = t["id"].asText()
        assertEquals("invited", t["status"].asText())
        assertTrue(Regex("T-\\d{6}").matches(t["employee_code"].asText()))
        assertEquals(phone, t["phone"].asText())
        assertEquals(listOf("te", "hi"), t["languages"].map { it.asText() })
        val inviter = DevAdminSeeder.demoId("admin:hyd@demo.bocw.example")
        assertEquals(inviter.toString(), t["invited_by"].asText())

        // encrypted under the tech's own key, blind-indexed
        val stored = owner.queryForMap("SELECT phone_enc, phone_bidx FROM field_tech WHERE id = ?::uuid", id)
        assertFalse(String(stored["phone_enc"] as ByteArray, Charsets.ISO_8859_1).contains(digits(phone)))
        assertNotNull(stored["phone_bidx"])
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM data_key WHERE owner_type = 'field_tech' AND owner_id = ?::uuid AND purpose = 'staff_data'", Int::class.java, id))

        // list: present for hyd, never a phone
        val list = getJson("/v1/admin/techs?limit=200&status=invited", hyd)
        assertEquals(200, list.response.status)
        assertTrue(json(list)["items"].any { it["id"].asText() == id })
        assertFalse(list.response.contentAsString.contains(digits(phone)))
        assertFalse(list.response.contentAsString.contains("\"phone\""))
        // other district: invisible (404, absent from list), may not create in hyd
        assertEquals(404, getJson("/v1/admin/techs/$id", wgl).response.status)
        assertTrue(json(getJson("/v1/admin/techs?limit=200", wgl))["items"].none { it["id"].asText() == id })
        val denied = createTech(token = wgl, region = AdminDemo.HYD)
        assertEquals(403, denied.response.status); assertEquals("region_not_permitted", json(denied)["code"].asText())
        // the state admin covers every district of the state
        assertEquals(200, getJson("/v1/admin/techs/$id", state).response.status)
        // duplicate phone, bad phone, field techs and workers cannot use the endpoints
        assertEquals("duplicate_phone", json(createTech(phone = phone))["code"].asText())
        assertEquals(422, createTech(phone = "12345").response.status)
        assertEquals(403, getJson("/v1/admin/techs", workerLogin(randomPhone().also { newWorker(it) })["access_token"].asText()).response.status)

        // patch: version required, stale = 409, status only active <-> on_leave
        val v = t["version"].asInt()
        assertEquals("version.required", json(patchJson("/v1/admin/techs/$id", hyd, mapOf("full_name" to "X")))["errors"][0]["code"].asText())
        val ok = patchJson("/v1/admin/techs/$id", hyd, mapOf("version" to v, "full_name" to "Renamed Fake Tech", "languages" to listOf("ur")))
        assertEquals(200, ok.response.status, ok.response.contentAsString)
        assertEquals("Renamed Fake Tech", json(ok)["full_name"].asText()); assertEquals(v + 1, json(ok)["version"].asInt())
        assertEquals(listOf("ur"), json(ok)["languages"].map { it.asText() })
        val stale = patchJson("/v1/admin/techs/$id", hyd, mapOf("version" to v, "full_name" to "Stale"))
        assertEquals(409, stale.response.status); assertEquals("version_conflict", json(stale)["code"].asText()); assertEquals(v + 1, json(stale)["current_version"].asInt())
        assertEquals("status_not_changeable", json(patchJson("/v1/admin/techs/$id", hyd, mapOf("version" to v + 1, "status" to "on_leave")))["code"].asText())
        assertEquals(422, patchJson("/v1/admin/techs/$id", hyd, mapOf("version" to v + 1, "status" to "invited")).response.status)
        // moving the tech out of the coordinator's district is refused
        assertEquals(403, patchJson("/v1/admin/techs/$id", hyd, mapOf("version" to v + 1, "assigned_region_id" to AdminDemo.WGL.toString())).response.status)
        assertEquals(404, patchJson("/v1/admin/techs/$id", wgl, mapOf("version" to v + 1, "full_name" to "Hijack")).response.status)
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'tech.create' AND entity_id = ?::uuid", Int::class.java, id))
        assertFalse(owner.queryForList("SELECT detail::text FROM audit_log WHERE entity_id = ?::uuid", String::class.java, id).any { it.contains(digits(phone)) })
    }

    // ================================================================== RLS in the database

    @Test
    fun `field team tables are region scoped in the database itself`() {
        val (techHyd, _) = newTech(region = AdminDemo.HYD)
        val (techWgl, _) = newTech(region = AdminDemo.WGL)
        val dev = UUID.randomUUID()
        owner.update("INSERT INTO device (id, tech_id, public_key) VALUES (?, ?, '\\x00')", dev, techHyd)
        owner.update("INSERT INTO tech_enrollment_code (id, tech_id, code_hash, expires_at) VALUES (?, ?, '\\x00', now() + interval '1 day')", UUID.randomUUID(), techHyd)
        val hydAdmin = DevAdminSeeder.demoId("admin:hyd@demo.bocw.example")
        val wglAdmin = DevAdminSeeder.demoId("admin:wgl@demo.bocw.example")

        fun count(c: java.sql.Connection, sql: String, vararg args: Any): Int = c.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { it.next(); it.getInt(1) }
        }
        val both = arrayOf<Any>(techHyd, techWgl)
        val techSql = "SELECT count(*) FROM field_tech WHERE id IN (?, ?)"
        withRls("district_coordinator", listOf(AdminDemo.HYD), hydAdmin) { c ->
            assertEquals(1, count(c, techSql, *both))
            assertEquals(1, count(c, "SELECT count(*) FROM device WHERE id = ?", dev))
            assertEquals(1, count(c, "SELECT count(*) FROM tech_enrollment_code WHERE tech_id = ?", techHyd))
            assertEquals(1, count(c, "SELECT count(*) FROM admin_user WHERE id IN (?, ?)", hydAdmin, wglAdmin), "an admin sees only their own admin_user row")
            // cannot move a tech into a region it does not hold
            assertEquals(0, c.prepareStatement("UPDATE field_tech SET full_name = 'x' WHERE id = ?").use { it.setObject(1, techWgl); it.executeUpdate() })
        }
        withRls("district_coordinator", listOf(AdminDemo.WGL), wglAdmin) { c ->
            assertEquals(0, count(c, "SELECT count(*) FROM field_tech WHERE id = ?", techHyd))
            assertEquals(0, count(c, "SELECT count(*) FROM device WHERE id = ?", dev))
            assertEquals(0, count(c, "SELECT count(*) FROM tech_enrollment_code WHERE tech_id = ?", techHyd))
        }
        // a tech sees their own row and device, never colleagues, codes or admins
        withRls("field_tech", listOf(AdminDemo.HYD), techHyd) { c ->
            assertEquals(1, count(c, techSql, *both))
            assertEquals(1, count(c, "SELECT count(*) FROM device WHERE id = ?", dev))
            assertEquals(0, count(c, "SELECT count(*) FROM tech_enrollment_code WHERE tech_id = ?", techHyd))
            assertEquals(0, count(c, "SELECT count(*) FROM admin_user"))
        }
        withRls("field_tech", listOf(AdminDemo.HYD), UUID.randomUUID()) { c -> assertEquals(0, count(c, techSql, *both)) }
        withRls("worker", emptyList(), UUID.randomUUID()) { c -> assertEquals(0, count(c, techSql, *both)) }
        // no context at all: nothing (fails closed)
        appConnection().use { c -> assertEquals(0, count(c, techSql, *both)); assertEquals(0, count(c, "SELECT count(*) FROM admin_user")) }
        withRls("system") { c -> assertEquals(2, count(c, techSql, *both)) }
        withRls("super_admin") { c -> assertEquals(2, count(c, techSql, *both)) }
    }

    // ================================================================== invites

    @Test
    fun `sms invite sends link and code as separate messages, keeps phone out of logs and payloads, enrolment activates`(output: CapturedOutput) {
        val phone = randomPhone()
        val t = json(createTech(phone = phone))
        val id = t["id"].asText(); val emp = t["employee_code"].asText()
        val r = mvc.perform(postJson("/v1/admin/techs/$id/invite", mapOf("channel" to "sms"), hyd)).andReturn()
        assertEquals(201, r.response.status, r.response.contentAsString)
        val inv = json(r)
        assertEquals("queued", inv["delivery_status"].asText())
        assertTrue(inv.path("code").isMissingNode, "the code is never returned for sms")
        assertEquals("https://ankita.support/join?e=$emp", inv["link"].asText())
        assertTrue(sms.messagesTo(phone).isEmpty(), "sent asynchronously by the job")
        val payload = owner.queryForObject("SELECT payload::text FROM job WHERE id = (SELECT job_id FROM tech_invite WHERE id = ?::uuid)", String::class.java, inv["invite_id"].asText())!!
        assertFalse(payload.contains(digits(phone)))
        assertTrue(payload.contains("tech_invite"))

        runner.drain()
        val msgs = sms.messagesTo(phone)
        assertEquals(2, msgs.size, "link and code are two separate SMS")
        val codeRegex = Regex("[A-Z0-9]{5}-[A-Z0-9]{5}")
        val link = msgs.single { it.message.contains("https://ankita.support/join?e=$emp") }
        val codeMsg = msgs.single { codeRegex.containsMatchIn(it.message) }
        assertFalse(codeRegex.containsMatchIn(link.message), "the link SMS carries no code")
        assertFalse(codeMsg.message.contains("http"), "the code SMS carries no link")
        val code = codeRegex.find(codeMsg.message)!!.value
        assertFalse(payload.contains(code))
        val row = owner.queryForMap("SELECT delivery_status, sent_at, code_enc FROM tech_invite WHERE id = ?::uuid", inv["invite_id"].asText())
        assertEquals("sent", row["delivery_status"]); assertNotNull(row["sent_at"]); assertNull(row["code_enc"], "the encrypted code is wiped once sent")
        // nothing personal in the logs: neither the number nor the code
        assertFalse(output.all.contains(digits(phone)), "phone number in logs")
        assertFalse(output.all.contains(code), "enrolment code in logs")

        // the code from the SMS enrols a device; the invited tech becomes active and the invite accepted
        val kp = newEcKeyPair()
        val e = mvc.perform(postJson("/v1/devices/enroll", mapOf("employee_code" to emp, "enrollment_code" to code, "public_key" to b64(kp.public.encoded)))).andReturn()
        assertEquals(201, e.response.status, e.response.contentAsString)
        assertEquals("active", owner.queryForObject("SELECT status FROM field_tech WHERE id = ?::uuid", String::class.java, id))
        assertNotNull(owner.queryForObject("SELECT accepted_at FROM tech_invite WHERE id = ?::uuid", Timestamp::class.java, inv["invite_id"].asText()))
    }

    @Test
    fun `in person invite returns the code once and a new invite revokes the previous code`() {
        val t = json(createTech())
        val id = t["id"].asText(); val emp = t["employee_code"].asText()
        val first = json(mvc.perform(postJson("/v1/admin/techs/$id/invite", mapOf("channel" to "in_person"), hyd)).andReturn())
        assertEquals("handed_over", first["delivery_status"].asText())
        val firstCode = first["code"].asText()
        val second = json(mvc.perform(postJson("/v1/admin/techs/$id/invite", mapOf("channel" to "in_person"), hyd)).andReturn())
        assertEquals("revoked", owner.queryForObject("SELECT delivery_status FROM tech_invite WHERE id = ?::uuid", String::class.java, first["invite_id"].asText()))
        val enroll = { code: String -> mvc.perform(postJson("/v1/devices/enroll", mapOf("employee_code" to emp, "enrollment_code" to code, "public_key" to b64(newEcKeyPair().public.encoded)))).andReturn() }
        assertEquals(401, enroll(firstCode).response.status)
        assertEquals(201, enroll(second["code"].asText()).response.status)
        // invited techs cannot log in before enrolling; other regions cannot invite; bad channel is 422
        assertEquals(404, mvc.perform(postJson("/v1/admin/techs/$id/invite", mapOf("channel" to "sms"), wgl)).andReturn().response.status)
        assertEquals(422, mvc.perform(postJson("/v1/admin/techs/$id/invite", mapOf("channel" to "email"), hyd)).andReturn().response.status)
    }

    // ================================================================== exit + devices

    @Test
    fun `exit revokes devices and refresh tokens and is idempotent, device list is region scoped`() {
        val t = json(createTech())
        val id = t["id"].asText(); val emp = t["employee_code"].asText()
        val code = json(mvc.perform(postJson("/v1/admin/techs/$id/invite", mapOf("channel" to "in_person"), hyd)).andReturn())["code"].asText()
        val kp = newEcKeyPair()
        val deviceId = json(mvc.perform(postJson("/v1/devices/enroll", mapOf("employee_code" to emp, "enrollment_code" to code, "public_key" to b64(kp.public.encoded), "model" to "Pixel 7"))).andReturn())["device_id"].asText()
        val ch = json(mvc.perform(postJson("/v1/auth/tech/challenge", mapOf("employee_code" to emp))).andReturn())
        val login = json(mvc.perform(postJson("/v1/auth/tech/login", mapOf("employee_code" to emp, "device_id" to deviceId, "challenge_id" to ch["challenge_id"].asText(),
            "signature" to sign(kp, TechLoginChallenge.signingBytes(ch["challenge_id"].asText(), ch["nonce"].asText(), deviceId, emp))))).andReturn())
        val access = login["access_token"].asText()
        assertEquals(200, getJson("/v1/auth/me", access).response.status)

        // device list: hyd sees it (no key material), wgl does not
        val devices = getJson("/v1/admin/devices?tech_id=$id", hyd)
        assertEquals(200, devices.response.status)
        val d = json(devices)["items"].single()
        assertEquals(deviceId, d["id"].asText()); assertEquals(emp, d["employee_code"].asText()); assertEquals("Pixel 7", d["model"].asText())
        assertFalse(devices.response.contentAsString.contains("public_key"))
        assertTrue(json(getJson("/v1/admin/devices?tech_id=$id", wgl))["items"].isEmpty)

        assertEquals(404, mvc.perform(postJson("/v1/admin/techs/$id/exit", mapOf("reason" to "left the NGO"), wgl)).andReturn().response.status)
        val ex = mvc.perform(postJson("/v1/admin/techs/$id/exit", mapOf("reason" to "left the NGO"), hyd)).andReturn()
        assertEquals(200, ex.response.status, ex.response.contentAsString)
        assertEquals(1, json(ex)["devices_revoked"].asInt()); assertTrue(json(ex)["tokens_revoked"].asInt() >= 1)
        assertEquals("exited", owner.queryForObject("SELECT status FROM field_tech WHERE id = ?::uuid", String::class.java, id))
        assertNotNull(owner.queryForObject("SELECT revoked_at FROM device WHERE id = ?::uuid", Timestamp::class.java, deviceId))
        // the access token dies with the device, the refresh token is revoked, login is refused
        assertEquals(401, getJson("/v1/auth/me", access).response.status)
        assertEquals(401, mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to login["refresh_token"].asText()))).andReturn().response.status)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM refresh_token WHERE subject_id = ?::uuid AND revoked_at IS NULL", Int::class.java, id))
        assertEquals(1, json(getJson("/v1/admin/devices?tech_id=$id&status=revoked", hyd))["items"].size())
        // repeat is harmless; an exited tech cannot be re-invited
        assertEquals(200, mvc.perform(postJson("/v1/admin/techs/$id/exit", mapOf("reason" to "left the NGO"), hyd)).andReturn().response.status)
        assertEquals("tech_not_invitable", json(mvc.perform(postJson("/v1/admin/techs/$id/invite", mapOf("channel" to "in_person"), hyd)).andReturn())["code"].asText())
        // the phone of an exited tech may be used again for a new record
        val phone = json(getJson("/v1/admin/techs/$id", hyd))["phone"].asText()
        assertEquals(201, createTech(phone = phone).response.status)
    }

    // ================================================================== purge

    @Test
    fun `nightly purge deletes expired credentials and keeps live ones`() {
        val (tech, _) = newTech(region = AdminDemo.HYD)
        val old = Timestamp.from(Instant.now().minus(3, ChronoUnit.DAYS))
        val future = Timestamp.from(Instant.now().plus(1, ChronoUnit.DAYS))
        fun otp(at: Timestamp) = UUID.randomUUID().also { owner.update("INSERT INTO otp_challenge (id, phone_bidx, code_hash, expires_at) VALUES (?, '\\x01', '\\x01', ?)", it, at) }
        fun challenge(at: Timestamp) = UUID.randomUUID().also { owner.update("INSERT INTO device_login_challenge (id, tech_id, nonce, expires_at) VALUES (?, ?, '\\x01', ?)", it, tech, at) }
        fun refresh(at: Timestamp) = UUID.randomUUID().also {
            owner.update("INSERT INTO refresh_token (id, family_id, subject_kind, subject_id, token_hash, expires_at) VALUES (?, ?, 'field_tech', ?, ?, ?)", it, UUID.randomUUID(), tech, it.toString().toByteArray(), at)
        }
        fun code(at: Timestamp) = UUID.randomUUID().also { owner.update("INSERT INTO tech_enrollment_code (id, tech_id, code_hash, expires_at) VALUES (?, ?, '\\x01', ?)", it, tech, at) }
        fun invite(at: Timestamp, codeId: UUID) = UUID.randomUUID().also {
            owner.update("INSERT INTO tech_invite (id, tech_id, enrollment_code_id, channel, delivery_status, expires_at) VALUES (?, ?, ?, 'in_person', 'handed_over', ?)", it, tech, codeId, at)
        }
        val expired = listOf("otp_challenge" to otp(old), "device_login_challenge" to challenge(old), "refresh_token" to refresh(old))
        val live = listOf("otp_challenge" to otp(future), "device_login_challenge" to challenge(future), "refresh_token" to refresh(future))
        val oldCode = code(old); val liveCode = code(future)
        val oldInvite = invite(old, oldCode); val liveInvite = invite(future, liveCode)

        val result = purgeJob.purge()
        assertFalse(result.skipped)
        fun exists(table: String, id: UUID) = owner.queryForObject("SELECT count(*) FROM $table WHERE id = ?", Int::class.java, id)!! == 1
        expired.forEach { (table, id) -> assertFalse(exists(table, id), "$table expired row purged") }
        live.forEach { (table, id) -> assertTrue(exists(table, id), "$table live row kept") }
        assertFalse(exists("tech_enrollment_code", oldCode)); assertTrue(exists("tech_enrollment_code", liveCode))
        assertFalse(exists("tech_invite", oldInvite)); assertTrue(exists("tech_invite", liveInvite))
        assertTrue(result.otpChallenges >= 1 && result.refreshTokens >= 1 && result.enrollmentCodes >= 1 && result.invites >= 1)
    }
}
