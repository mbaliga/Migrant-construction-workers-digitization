package org.bocw.platform.identity

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** Test-only endpoint: a plain @Transactional query, no explicit RLS call. Whatever it sees is what the JWT's context allows. */
@RestController
class RlsProbeController(private val jdbc: JdbcTemplate) {
    @GetMapping("/test-probe/worker-regions")
    @Transactional(readOnly = true)
    fun regions(@RequestParam ids: List<UUID>): List<String> =
        jdbc.queryForList("SELECT DISTINCT region_id::text FROM worker WHERE region_id = ANY (?)", String::class.java, ids.toTypedArray())
}

@TestConfiguration
class FakeOidcConfig {
    @Bean
    @Primary
    fun fakeOidc(): OidcTokenVerifier = object : OidcTokenVerifier {
        override fun verify(idToken: String, nonce: String?): OidcIdentity =
            if (idToken.startsWith("valid:")) OidcIdentity(subject = "sub-" + idToken.removePrefix("valid:"), email = "state@demo.bocw.example", emailVerified = true)
            else throw InvalidTokenException("bad")
    }
}

class AdminAuthAndRlsTest : IdentityTestBase() {

    @Test
    fun `dev admin login issues role region and perm claims`() {
        val token = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer $token"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.role").value("district_coordinator"))
            .andExpect(jsonPath("$.region_ids[0]").value(AdminDemo.HYD.toString()))
            .andExpect(jsonPath("$.perms[?(@ == 'view_social_category')]").doesNotExist())
        val s = adminToken("state@demo.bocw.example", "dev-state-1234")
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer $s"))
            .andExpect(jsonPath("$.role").value("state_admin"))
            .andExpect(jsonPath("$.perms[?(@ == 'view_social_category')]").exists())
            .andExpect(jsonPath("$.region_ids[?(@ == '${AdminDemo.WGL}')]").exists())   // expanded to districts
        mvc.perform(postJson("/v1/auth/admin/login", mapOf("username" to "hyd@demo.bocw.example", "password" to "nope"))).andExpect(status().isUnauthorized)
        mvc.perform(postJson("/v1/auth/admin/login", mapOf("username" to "ghost@demo.bocw.example", "password" to "nope"))).andExpect(status().isUnauthorized)
    }

    @Test
    fun `view_social_category is only granted to super admin, state admin and worker`() {
        for (role in org.bocw.platform.common.Role.entries) {
            val granted = RolePermissions.effective(role, listOf("view_social_category")).contains("view_social_category")
            assertEquals(role in setOf(org.bocw.platform.common.Role.SUPER_ADMIN, org.bocw.platform.common.Role.STATE_ADMIN, org.bocw.platform.common.Role.WORKER), granted, role.wire)
        }
    }

    @Test
    fun `disabled admin cannot refresh`() {
        val r = json(mvc.perform(postJson("/v1/auth/admin/login", mapOf("username" to "wgl@demo.bocw.example", "password" to "dev-wgl-1234"))).andReturn())
        owner.update("UPDATE admin_user SET status = 'disabled' WHERE lower(email) = 'wgl@demo.bocw.example'")
        try {
            mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to r["refresh_token"].asText()))).andExpect(status().isUnauthorized)
        } finally {
            owner.update("UPDATE admin_user SET status = 'active' WHERE lower(email) = 'wgl@demo.bocw.example'")
        }
    }

    @Test
    fun `oidc endpoint is a 501 stub by default`() {
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "whatever"))).andExpect(status().isNotImplemented).andExpect(jsonPath("$.code").value("oidc_not_configured"))
    }

    @Test
    fun `rls context from the jwt scopes a plain transactional query`() {
        val wHyd = newWorker(region = AdminDemo.HYD)
        val wWgl = newWorker(region = AdminDemo.WGL)
        val both = "${AdminDemo.HYD},${AdminDemo.WGL}"
        fun seen(token: String): Set<String> = json(mvc.perform(get("/test-probe/worker-regions?ids=$both").header("Authorization", "Bearer $token")).andExpect(status().isOk).andReturn())
            .map { it.asText() }.toSet()
        assertEquals(setOf(AdminDemo.HYD.toString()), seen(adminToken("hyd@demo.bocw.example", "dev-hyd-1234")))
        assertEquals(setOf(AdminDemo.WGL.toString()), seen(adminToken("wgl@demo.bocw.example", "dev-wgl-1234")))
        assertEquals(setOf(AdminDemo.HYD.toString(), AdminDemo.WGL.toString()), seen(adminToken("state@demo.bocw.example", "dev-state-1234")))
        assertEquals(setOf(AdminDemo.HYD.toString(), AdminDemo.WGL.toString()), seen(superToken()))
        // a worker sees neither region's rows beyond their own (own worker lives in HYD here)
        val phone = randomPhone(); newWorker(phone, AdminDemo.HYD)
        assertEquals(setOf(AdminDemo.HYD.toString()), seen(workerLogin(phone)["access_token"].asText()))
        // a field tech is scoped to their assigned region
        val (techId, emp) = newTech(region = AdminDemo.WGL)
        val kp = newEcKeyPair()
        val code = json(mvc.perform(postJson("/v1/admin/techs/$techId/enrollment-code", emptyMap<String, String>(), superToken())).andReturn())["code"].asText()
        val dev = json(mvc.perform(postJson("/v1/devices/enroll", mapOf("employee_code" to emp, "enrollment_code" to code, "public_key" to b64(kp.public.encoded)))).andReturn())["device_id"].asText()
        val ch = json(mvc.perform(postJson("/v1/auth/tech/challenge", mapOf("employee_code" to emp))).andReturn())
        val login = json(mvc.perform(postJson("/v1/auth/tech/login", mapOf("employee_code" to emp, "device_id" to dev, "challenge_id" to ch["challenge_id"].asText(),
            "signature" to sign(kp, org.bocw.platform.fieldops.identity.TechLoginChallenge.signingBytes(ch["challenge_id"].asText(), ch["nonce"].asText(), dev, emp))))).andReturn())
        assertEquals(setOf(AdminDemo.WGL.toString()), seen(login["access_token"].asText()))
        // no token at all: rejected before reaching the database
        mvc.perform(get("/test-probe/worker-regions?ids=$both")).andExpect(status().isUnauthorized)
        assertTrue(wHyd != wWgl)
    }
}

@Import(FakeOidcConfig::class)
class OidcLoginTest : IdentityTestBase() {
    @Test
    fun `verified id token is exchanged for our jwt, invalid one is refused`() {
        val st = start()
        val ok = mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:abc", "nonce" to st.first, "login_binding" to st.second))).andExpect(status().isOk).andReturn()
        val t = json(ok)
        assertEquals("state_admin", t["role"].asText())
        assertEquals("sub-abc", owner.queryForObject("SELECT oidc_subject FROM admin_user WHERE lower(email) = 'state@demo.bocw.example'", String::class.java))
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer ${t["access_token"].asText()}")).andExpect(status().isOk)
        val st2 = start()
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "forged", "nonce" to st2.first, "login_binding" to st2.second))).andExpect(status().isUnauthorized)
        owner.update("UPDATE admin_user SET oidc_subject = NULL WHERE lower(email) = 'state@demo.bocw.example'")
    }

    private fun start(): Pair<String, String> {
        val r = json(mvc.perform(post("/v1/auth/admin/oidc/start")).andExpect(status().isOk).andReturn())
        assertEquals(600, r["expires_in"].asInt())
        return r["nonce"].asText() to r["login_binding"].asText()
    }

    @Test
    fun `the nonce is server-issued, bound and single use, and an id token is accepted once`() {
        // no nonce, or a nonce the server never issued (e.g. read back from a stolen token): refused
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:r1"))).andExpect(status().isUnauthorized)
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:r1", "nonce" to "made-up", "login_binding" to "x"))).andExpect(status().isUnauthorized)
        // the right nonce with someone else's binding: refused (and not consumed by the attempt)
        val a = start()
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:r1", "nonce" to a.first, "login_binding" to "wrong"))).andExpect(status().isUnauthorized)
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:r1", "nonce" to a.first, "login_binding" to a.second))).andExpect(status().isOk)
        // replays: the same nonce again, and the same token with a fresh nonce
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:r2", "nonce" to a.first, "login_binding" to a.second))).andExpect(status().isUnauthorized)
        val b = start()
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:r1", "nonce" to b.first, "login_binding" to b.second))).andExpect(status().isUnauthorized)
        // only hashes are stored
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM oidc_login_nonce WHERE encode(nonce_hash, 'escape') LIKE ?", Int::class.java, "%${b.first}%"))
        // an expired nonce is refused
        val c = start()
        owner.update("UPDATE oidc_login_nonce SET expires_at = now() - interval '1 second'")
        mvc.perform(postJson("/v1/auth/admin/oidc", mapOf("id_token" to "valid:r3", "nonce" to c.first, "login_binding" to c.second))).andExpect(status().isUnauthorized)
        owner.update("UPDATE admin_user SET oidc_subject = NULL WHERE lower(email) = 'state@demo.bocw.example'")
    }}
