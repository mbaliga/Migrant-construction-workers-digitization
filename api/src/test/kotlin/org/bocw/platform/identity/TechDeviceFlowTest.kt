package org.bocw.platform.identity

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import org.bocw.platform.fieldops.identity.TechLoginChallenge
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

class TechDeviceFlowTest : IdentityTestBase() {
    private val hydCoordinator get() = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")

    private fun issueCode(token: String, techId: UUID) =
        mvc.perform(postJson("/v1/admin/techs/$techId/enrollment-code", emptyMap<String, String>(), token)).andReturn()

    private fun enroll(code: String, empCode: String, kp: KeyPair, model: String? = "Pixel 7") =
        mvc.perform(postJson("/v1/devices/enroll", mapOf(
            "employee_code" to empCode, "enrollment_code" to code, "public_key" to b64(kp.public.encoded), "model" to model, "android_version" to "14",
        ))).andReturn()

    private fun techLogin(empCode: String, deviceId: String, kp: KeyPair, tamper: Boolean = false) = run {
        val ch = json(mvc.perform(postJson("/v1/auth/tech/challenge", mapOf("employee_code" to empCode))).andExpect(status().isOk).andReturn())
        val bytes = TechLoginChallenge.signingBytes(ch["challenge_id"].asText(), ch["nonce"].asText(), deviceId, if (tamper) "other" else empCode)
        mvc.perform(postJson("/v1/auth/tech/login", mapOf(
            "employee_code" to empCode, "device_id" to deviceId, "challenge_id" to ch["challenge_id"].asText(), "signature" to sign(kp, bytes),
        ))).andReturn()
    }

    /** enrolled tech + device; returns (techId, employeeCode, deviceId, keypair) */
    private fun enrolled(region: UUID? = null): Quad {
        val (techId, emp) = newTech(region = region)
        val code = json(issueCode(superToken(), techId))["code"].asText()
        val kp = newEcKeyPair()
        val r = enroll(code, emp, kp)
        assertEquals(201, r.response.status)
        return Quad(techId, emp, json(r)["device_id"].asText(), kp)
    }

    data class Quad(val techId: UUID, val emp: String, val deviceId: String, val kp: KeyPair)

    @Test
    fun `enrol, login with signed challenge, device bound jwt`() {
        val region = newRegion()
        val d = enrolled(region)
        val stored = owner.queryForObject("SELECT public_key FROM device WHERE id = ?::uuid", ByteArray::class.java, d.deviceId)!!
        assertTrue(stored.contentEquals(d.kp.public.encoded))
        val r = techLogin(d.emp, d.deviceId, d.kp)
        assertEquals(200, r.response.status)
        val tokens = json(r)
        assertEquals("field_tech", tokens["role"].asText())
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer ${tokens["access_token"].asText()}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sub").value(d.techId.toString()))
            .andExpect(jsonPath("$.device_id").value(d.deviceId))
            .andExpect(jsonPath("$.region_ids[0]").value(region.toString()))
        assertNotNull(owner.queryForObject("SELECT last_seen_at FROM device WHERE id = ?::uuid", java.sql.Timestamp::class.java, d.deviceId))
    }

    @Test
    fun `enrolment code is single use, hashed, expiring and attempt limited`() {
        val (techId, emp) = newTech()
        val resp = json(issueCode(superToken(), techId))
        val code = resp["code"].asText()
        assertTrue(Regex("[A-Z0-9]{5}-[A-Z0-9]{5}").matches(code))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM tech_enrollment_code WHERE code_hash = ?", Int::class.java, code.toByteArray()))
        // wrong code, wrong employee
        assertEquals(401, enroll("AAAAA-BBBBB", emp, newEcKeyPair()).response.status)
        assertEquals(401, enroll(code, "NOPE", newEcKeyPair()).response.status)
        // bad key does not burn the code
        val bad = mvc.perform(postJson("/v1/devices/enroll", mapOf("employee_code" to emp, "enrollment_code" to code, "public_key" to "AAAA"))).andReturn()
        assertEquals(400, bad.response.status)
        assertEquals("invalid_public_key", json(bad)["code"].asText())
        // lower-case / no hyphen is accepted, then it is spent
        val first = json(enroll(code.lowercase().replace("-", ""), emp, newEcKeyPair()))["device_id"].asText()
        // the answer never arrived: the same code again within ten minutes, and only the newer key counts; once somebody has signed in, never again
        val kp = newEcKeyPair(); val second = enroll(code, emp, kp); assertEquals(201, second.response.status)
        assertNotNull(owner.queryForObject("SELECT revoked_at FROM device WHERE id = ?::uuid", java.sql.Timestamp::class.java, first))
        assertEquals(200, techLogin(emp, json(second)["device_id"].asText(), kp).response.status)
        assertEquals(401, enroll(code, emp, newEcKeyPair()).response.status)
        // nobody signed in, but it is long ago
        val old = json(issueCode(superToken(), techId))["code"].asText(); assertEquals(201, enroll(old, emp, newEcKeyPair()).response.status)
        owner.update("UPDATE tech_enrollment_code SET used_at = used_at - interval '11 minutes' WHERE tech_id = ? AND used_at IS NOT NULL", techId)
        assertEquals(401, enroll(old, emp, newEcKeyPair()).response.status)
        // expiry
        val code2 = json(issueCode(superToken(), techId))["code"].asText()
        owner.update("UPDATE tech_enrollment_code SET expires_at = now() - interval '1 minute' WHERE tech_id = ? AND used_at IS NULL", techId)
        assertEquals(401, enroll(code2, emp, newEcKeyPair()).response.status)
        // five wrong guesses burn a fresh code, even for the right value afterwards
        val code3 = json(issueCode(superToken(), techId))["code"].asText()
        repeat(5) { assertEquals(401, enroll("ZZZZZ-ZZZZZ", emp, newEcKeyPair()).response.status) }
        assertEquals(401, enroll(code3, emp, newEcKeyPair()).response.status)
    }

    @Test
    fun `non p256 and malformed keys are refused`() {
        val (techId, emp) = newTech()
        val code = json(issueCode(superToken(), techId))["code"].asText()
        val p384 = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        for (key in listOf(b64(p384.public.encoded), b64(rsa.public.encoded), "not base64 !!")) {
            val r = mvc.perform(postJson("/v1/devices/enroll", mapOf("employee_code" to emp, "enrollment_code" to code, "public_key" to key))).andReturn()
            assertEquals(400, r.response.status)
            assertEquals("invalid_public_key", json(r)["code"].asText())
        }
        assertEquals(201, enroll(code, emp, newEcKeyPair()).response.status)
    }

    @Test
    fun `same key cannot be enrolled twice`() {
        val (techId, emp) = newTech()
        val kp = newEcKeyPair()
        assertEquals(201, enroll(json(issueCode(superToken(), techId))["code"].asText(), emp, kp).response.status)
        val r = enroll(json(issueCode(superToken(), techId))["code"].asText(), emp, kp)
        assertEquals(409, r.response.status)
    }

    @Test
    fun `login rejects wrong key, replayed challenge, tampered binding and unknown tech`() {
        val d = enrolled()
        assertEquals(401, techLogin(d.emp, d.deviceId, newEcKeyPair()).response.status)           // not the enrolled key
        assertEquals(401, techLogin(d.emp, d.deviceId, d.kp, tamper = true).response.status)      // signed for another employee code
        assertEquals(401, techLogin(d.emp, UUID.randomUUID().toString(), d.kp).response.status)   // unknown device
        // replay of a used challenge
        val ch = json(mvc.perform(postJson("/v1/auth/tech/challenge", mapOf("employee_code" to d.emp))).andReturn())
        val body = mapOf("employee_code" to d.emp, "device_id" to d.deviceId, "challenge_id" to ch["challenge_id"].asText(),
            "signature" to sign(d.kp, TechLoginChallenge.signingBytes(ch["challenge_id"].asText(), ch["nonce"].asText(), d.deviceId, d.emp)))
        assertEquals(200, mvc.perform(postJson("/v1/auth/tech/login", body)).andReturn().response.status)
        assertEquals(401, mvc.perform(postJson("/v1/auth/tech/login", body)).andReturn().response.status)
        // unknown employee code gets a challenge too (no enumeration) but can never log in
        val ghost = mvc.perform(postJson("/v1/auth/tech/challenge", mapOf("employee_code" to "GHOST"))).andReturn()
        assertEquals(200, ghost.response.status)
        // expired challenge
        val ch2 = json(mvc.perform(postJson("/v1/auth/tech/challenge", mapOf("employee_code" to d.emp))).andReturn())
        owner.update("UPDATE device_login_challenge SET expires_at = now() - interval '1 second' WHERE id = ?::uuid", ch2["challenge_id"].asText())
        val late = mapOf("employee_code" to d.emp, "device_id" to d.deviceId, "challenge_id" to ch2["challenge_id"].asText(),
            "signature" to sign(d.kp, TechLoginChallenge.signingBytes(ch2["challenge_id"].asText(), ch2["nonce"].asText(), d.deviceId, d.emp)))
        assertEquals(401, mvc.perform(postJson("/v1/auth/tech/login", late)).andReturn().response.status)
    }

    @Test
    fun `revoking a device kills its access token, refresh token and future logins`() {
        val d = enrolled()
        val tokens = json(techLogin(d.emp, d.deviceId, d.kp))
        val access = tokens["access_token"].asText()
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer $access")).andExpect(status().isOk)

        val rev = mvc.perform(postJson("/v1/admin/devices/${d.deviceId}/revoke", emptyMap<String, String>(), superToken())).andExpect(status().isOk)
            .andExpect(jsonPath("$.device_id").value(d.deviceId)).andReturn()
        assertEquals(1, json(rev)["tokens_revoked"].asInt())
        assertNotNull(owner.queryForObject("SELECT revoked_at FROM device WHERE id = ?::uuid", java.sql.Timestamp::class.java, d.deviceId))

        // the still-valid (unexpired) access token no longer works
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer $access")).andExpect(status().isUnauthorized)
        mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to tokens["refresh_token"].asText()))).andExpect(status().isUnauthorized)
        val login = techLogin(d.emp, d.deviceId, d.kp)
        assertEquals(403, login.response.status)
        assertEquals("device_revoked", json(login)["code"].asText())
        // revoking again is idempotent; DELETE is an alias
        mvc.perform(delete("/v1/admin/devices/${d.deviceId}/revoke").header("Authorization", "Bearer ${superToken()}")).andExpect(status().isOk)
        mvc.perform(postJson("/v1/admin/devices/${UUID.randomUUID()}/revoke", emptyMap<String, String>(), superToken())).andExpect(status().isNotFound)
        // a revoked key can be replaced by enrolling a new device
        val code = json(issueCode(superToken(), d.techId))["code"].asText()
        assertEquals(201, enroll(code, d.emp, d.kp).response.status)
    }

    @Test
    fun `district coordinators only manage techs and devices inside their region`() {
        val hyd = AdminDemo.HYD
        val inside = enrolled(hyd)
        val outside = enrolled(AdminDemo.WGL)
        val token = hydCoordinator
        assertEquals(201, issueCode(token, inside.techId).response.status)
        assertEquals(404, issueCode(token, outside.techId).response.status)
        mvc.perform(postJson("/v1/admin/devices/${outside.deviceId}/revoke", emptyMap<String, String>(), token)).andExpect(status().isNotFound)
        assertNull(owner.queryForObject("SELECT revoked_at FROM device WHERE id = ?::uuid", java.sql.Timestamp::class.java, outside.deviceId))
        mvc.perform(postJson("/v1/admin/devices/${inside.deviceId}/revoke", emptyMap<String, String>(), token)).andExpect(status().isOk)
    }

    @Test
    fun `field tech token cannot call admin endpoints`() {
        val d = enrolled()
        val access = json(techLogin(d.emp, d.deviceId, d.kp))["access_token"].asText()
        mvc.perform(postJson("/v1/admin/techs/${d.techId}/enrollment-code", emptyMap<String, String>(), access)).andExpect(status().isForbidden)
        mvc.perform(postJson("/v1/admin/devices/${d.deviceId}/revoke", emptyMap<String, String>(), access)).andExpect(status().isForbidden)
    }

    @Test
    fun `inactive tech cannot enrol or log in`() {
        val d = enrolled()
        owner.update("UPDATE field_tech SET status = 'exited' WHERE id = ?", d.techId)
        assertEquals(401, techLogin(d.emp, d.deviceId, d.kp).response.status)
        assertEquals(404, issueCode(superToken(), d.techId).response.status)
    }
}

/** Ids of the regions the dev profile seeds (same derivation as DevAdminSeeder). */
object AdminDemo {
    val HYD: UUID = DevAdminSeeder.demoId("district:Hyderabad")
    val WGL: UUID = DevAdminSeeder.demoId("district:Warangal")
    val STATE: UUID = DevAdminSeeder.demoId("state:Telangana")
}
