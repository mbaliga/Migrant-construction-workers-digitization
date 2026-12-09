package org.bocw.platform.identity

import com.fasterxml.jackson.databind.JsonNode
import java.util.Base64
import java.util.UUID
import org.bocw.platform.capture.BundleService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Impersonator
import org.bocw.platform.common.Role
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/** Plan §6.2: admin "view as field tech" — read-only, short, region limited, killable, audited under the real admin. */
class EmulationTest : IdentityTestBase() {
    @Autowired lateinit var bundles: BundleService

    private val hydAdmin = DevAdminSeeder.demoId("admin:hyd@demo.bocw.example")
    private val hyd get() = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")
    private val wgl get() = adminToken("wgl@demo.bocw.example", "dev-wgl-1234")
    private val state get() = adminToken("state@demo.bocw.example", "dev-state-1234")

    @AfterEach
    fun clear() {
        SecurityContextHolder.clearContext()
        RequestContextHolder.resetRequestAttributes()
    }

    private fun start(token: String, techId: UUID, reason: String = "tech reports an empty worker list"): MvcResult =
        mvc.perform(postJson("/v1/admin/emulation", mapOf("tech_id" to techId.toString(), "reason" to reason), token)).andReturn()

    private fun call(method: String, path: String, token: String, body: Any? = null): MvcResult = mvc.perform(
        MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method), path).header("Authorization", "Bearer $token")
            .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body ?: emptyMap<String, Any>())),
    ).andReturn()

    private fun claims(token: String): JsonNode = mapper.readTree(Base64.getUrlDecoder().decode(token.split(".")[1]))

    private fun activeTech(region: UUID = AdminDemo.HYD): UUID = newTech(region = region).first

    @Test
    fun `region, permission and input checks`() {
        val tech = activeTech()
        assertEquals("tech_not_found", json(start(wgl, tech)).get("code").asText(), "out of region is a 404")
        assertEquals(404, start(wgl, tech).response.status)
        assertEquals(404, start(hyd, UUID.randomUUID()).response.status)
        val short = start(hyd, tech, reason = "because")
        assertEquals(422, short.response.status); assertEquals("reason.too_short", json(short)["errors"][0]["code"].asText())
        assertEquals("tech_not_active", json(start(hyd, newTech(region = AdminDemo.HYD, status = "on_leave").first))["code"].asText())
        // a worker or tech token cannot start one
        val techToken = start(hyd, tech).let { json(it)["access_token"].asText() }
        assertEquals(403, start(techToken, activeTech()).response.status)
        // state admin covers the district; super admin everywhere
        assertEquals(201, start(state, tech).response.status)
        assertEquals(201, start(superToken(), activeTech(AdminDemo.WGL)).response.status)
    }

    @Test
    fun `token shape, read access, writes refused, audit names the real admin`() {
        val tech = activeTech()
        val worker = newWorker(region = AdminDemo.HYD)
        val r = start(hyd, tech)
        assertEquals(201, r.response.status, r.response.contentAsString)
        val body = json(r)
        assertTrue(body.path("refresh_token").isMissingNode, "no refresh token")
        val token = body["access_token"].asText()
        val sid = body["session"]["id"].asText()
        val c = claims(token)
        assertEquals(tech.toString(), c["sub"].asText())
        assertEquals("field_tech", c["role"].asText())
        assertEquals(hydAdmin.toString(), c["act"]["sub"].asText()); assertEquals("district_coordinator", c["act"]["role"].asText())
        assertEquals(sid, c["emu_sid"].asText()); assertEquals("read", c["scope"].asText())
        assertTrue(c.path("device_id").isMissingNode, "no device binding")
        assertTrue(c["exp"].asLong() - c["iat"].asLong() <= 600, "at most 10 minutes")
        assertEquals(listOf(AdminDemo.HYD.toString()), c["region_ids"].map { it.asText() })
        assertTrue(body["expires_in"].asLong() in 1..600)

        // reads on the allow-list work and carry the banner header
        val me = call("GET", "/v1/auth/me", token)
        assertEquals(200, me.response.status); assertEquals(sid, me.response.getHeader("X-Emulation-Session"))
        assertEquals(200, call("GET", "/v1/sync", token).response.status)
        assertEquals(200, call("GET", "/v1/workers/$worker", token).response.status)
        // everything else is refused, including reads outside the allow-list
        for ((method, path) in listOf("POST" to "/v1/bundles", "POST" to "/v1/shifts/check-in", "POST" to "/v1/sync/push", "PATCH" to "/v1/workers/$worker",
            "POST" to "/v1/workers", "POST" to "/v1/auth/logout", "GET" to "/v1/admin/techs", "GET" to "/v1/workers/$worker/social-category")) {
            val denied = call(method, path, token)
            assertEquals(403, denied.response.status, "$method $path")
            assertEquals("emulation_read_only", json(denied)["code"].asText(), "$method $path")
            assertEquals(sid, denied.response.getHeader("X-Emulation-Session"))
        }

        // every audit row of the session names the admin, with both ids
        val rows = owner.queryForList("SELECT action, actor_type, actor_id, actor_role, detail->>'as_tech' AS as_tech FROM audit_log WHERE detail->>'emulation_session' = ?", sid)
        assertTrue(rows.any { it["action"] == "worker.read" }, "reads are audited")
        assertEquals(8, rows.count { it["action"] == "emulation.denied_write" })
        rows.forEach {
            assertEquals("admin", it["actor_type"]); assertEquals(hydAdmin, it["actor_id"]); assertEquals("district_coordinator", it["actor_role"])
            assertEquals(tech.toString(), it["as_tech"])
        }
        val startRow = owner.queryForMap("SELECT actor_type, actor_id, reason FROM audit_log WHERE action = 'emulation.start' AND entity_id = ?::uuid", sid)
        assertEquals("admin", startRow["actor_type"]); assertEquals(hydAdmin, startRow["actor_id"]); assertEquals("tech reports an empty worker list", startRow["reason"])
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM audit_log WHERE actor_type = 'field_tech' AND actor_id = ?", Int::class.java, tech))
    }

    @Test
    fun `bundle and shift writes are impossible even behind the filter`() {
        val tech = activeTech()
        val sid = UUID.randomUUID()
        val p = AuthenticatedPrincipal(tech, Role.FIELD_TECH, listOf(AdminDemo.HYD), setOf("view_pii"), null, Impersonator(hydAdmin, Role.DISTRICT_COORDINATOR), sid)
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(p, null, emptyList())
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest("POST", "/v1/bundles")))
        val e = assertThrows(ApiException::class.java) { bundles.create("{}") }
        assertEquals("emulation_read_only", e.code)
        // and the guard's allow-list never admits a write method
        val guard = EmulationGuardFilter(org.mockito.Mockito.mock(org.bocw.platform.audit.AuditService::class.java), mapper)
        assertFalse(guard.isAllowed("POST", "/v1/bundles")); assertFalse(guard.isAllowed("POST", "/v1/shifts/check-in")); assertFalse(guard.isAllowed("PUT", "/v1/workers/x"))
        assertTrue(guard.isAllowed("GET", "/v1/bundles/abc"))
    }

    @Test
    fun `ending the session kills the token before exp, the token cannot refresh, history is region scoped`() {
        val tech = activeTech()
        val body = json(start(hyd, tech))
        val token = body["access_token"].asText(); val sid = body["session"]["id"].asText()
        assertEquals(200, call("GET", "/v1/auth/me", token).response.status)   // now in the verify cache

        // cannot be used as a refresh token, and refresh is not a read
        val asRefresh = mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to token))).andReturn()
        assertTrue(asRefresh.response.status in 400..401 || asRefresh.response.status == 422, "an access token is not a refresh token: ${asRefresh.response.status}")
        assertFalse(asRefresh.response.contentAsString.contains("access_token"))
        assertEquals(403, call("POST", "/v1/auth/refresh", token, mapOf("refresh_token" to token)).response.status)

        // history: hyd and the state admin see it, wgl does not; only the owner (or super admin) can end it
        assertTrue(json(mvc.perform(get("/v1/admin/emulation?tech_id=$tech").header("Authorization", "Bearer $hyd")).andReturn())["items"].any { it["id"].asText() == sid && it["active"].asBoolean() })
        assertTrue(json(mvc.perform(get("/v1/admin/emulation?tech_id=$tech").header("Authorization", "Bearer $state")).andReturn())["items"].any { it["id"].asText() == sid })
        assertTrue(json(mvc.perform(get("/v1/admin/emulation?tech_id=$tech").header("Authorization", "Bearer $wgl")).andReturn())["items"].none { it["id"].asText() == sid })
        assertEquals("not_session_owner", json(mvc.perform(postJson("/v1/admin/emulation/$sid/end", emptyMap<String, Any>(), state)).andReturn())["code"].asText())
        assertEquals(404, mvc.perform(postJson("/v1/admin/emulation/$sid/end", emptyMap<String, Any>(), wgl)).andReturn().response.status)

        val ended = mvc.perform(postJson("/v1/admin/emulation/$sid/end", emptyMap<String, Any>(), hyd)).andReturn()
        assertEquals(200, ended.response.status)
        assertEquals("admin_ended", json(ended)["ended_reason"].asText()); assertFalse(json(ended)["active"].asBoolean())
        assertEquals(401, call("GET", "/v1/auth/me", token).response.status, "dead at once, despite the token cache and an unexpired exp")
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'emulation.end' AND entity_id = ?::uuid", Int::class.java, sid))
        assertEquals(200, mvc.perform(postJson("/v1/admin/emulation/$sid/end", emptyMap<String, Any>(), hyd)).andReturn().response.status, "idempotent")

        // a new session supersedes the admin's previous one
        val a = json(start(hyd, tech)); val b = json(start(hyd, tech))
        assertEquals(401, call("GET", "/v1/auth/me", a["access_token"].asText()).response.status)
        assertEquals(200, call("GET", "/v1/auth/me", b["access_token"].asText()).response.status)
        assertEquals("superseded", owner.queryForObject("SELECT ended_reason FROM emulation_session WHERE id = ?::uuid", String::class.java, a["session"]["id"].asText()))
        // exiting the tech kills the session as well
        owner.update("UPDATE field_tech SET status = 'exited' WHERE id = ?", tech)
        assertEquals(401, call("GET", "/v1/auth/me", b["access_token"].asText()).response.status)
        assertNull(owner.queryForObject("SELECT ended_at FROM emulation_session WHERE id = ?::uuid", java.sql.Timestamp::class.java, b["session"]["id"].asText()))
        assertNotNull(sid)
    }
}
