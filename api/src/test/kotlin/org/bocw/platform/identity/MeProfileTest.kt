package org.bocw.platform.identity

import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.fieldops.sync.SyncTestBase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.context.request.RequestContextHolder

class MeProfileTest : SyncTestBase() {
    @AfterEach
    fun clear() {
        SecurityContextHolder.clearContext()
        RequestContextHolder.resetRequestAttributes()
    }

    private fun caps(token: String) = get("/v1/me/profile", token).expect(200).body()["capabilities"].map { it.asText() }.toSet()

    @Test
    fun `profile per role - ui mode, non personal display name, regions and capabilities`() {
        val sup = get("/v1/me/profile", superToken()).expect(200).body()
        assertEquals("admin", sup["ui_mode"].asText()); assertEquals("super_admin", sup["role"].asText()); assertTrue(sup["all_regions"].asBoolean())
        val supCaps = sup["capabilities"].map { it.asText() }.toSet()
        assertTrue(supCaps.containsAll(setOf("emulate_tech", "override_worker", "review_conflicts", "view_dashboard", "run_analytics", "view_audit", "view_social_category")))
        assertFalse("capture" in supCaps)
        assertTrue(sup["emulation"] == null || sup["emulation"].isNull)

        val hyd = get("/v1/me/profile", hydToken()).expect(200).body()
        assertEquals("district_coordinator", hyd["role"].asText()); assertFalse(hyd["all_regions"].asBoolean())
        assertTrue(hyd["regions"].any { it["id"].asText() == AdminDemo.HYD.toString() && it["district"].asText() == "Hyderabad" })
        val hydCaps = hyd["capabilities"].map { it.asText() }.toSet()
        assertTrue("emulate_tech" in hydCaps && "view_dashboard" in hydCaps)
        assertFalse("override_worker" in hydCaps, "coordinators need an explicit grant"); assertFalse("view_social_category" in hydCaps)
        assertTrue("override_worker" in caps(stateToken()))

        val tech = newTechIn()
        val t = get("/v1/me/profile", tech.token).expect(200).body()
        assertEquals("field_tech", t["ui_mode"].asText()); assertEquals(tech.fx.employeeCode, t["display_name"].asText())
        assertEquals(tech.fx.deviceId.toString(), t["device_id"].asText())
        assertTrue(t["capabilities"].map { it.asText() }.containsAll(listOf("capture", "check_in", "sync", "enroll_worker", "view_workers")))

        val wid = newWorker()
        val w = jwt.issue(AuthenticatedPrincipal(wid, Role.WORKER, emptyList(), RolePermissions.effective(Role.WORKER))).token
        val wp = get("/v1/me/profile", w).expect(200).body()
        assertEquals("worker", wp["ui_mode"].asText()); assertTrue(wp["display_name"] == null || wp["display_name"].isNull, "never a worker's name")
        assertEquals(setOf("my_claims", "my_record", "my_schemes"), wp["capabilities"].map { it.asText() }.filter { it.startsWith("my_") }.toSet())
        assertFalse(wp.toString().contains("Test Worker"))
        get("/v1/me/tech-summary", w).expect(403)
        assertEquals("field_tech_only", get("/v1/me/tech-summary", superToken()).expect(403).body()["code"].asText())
    }

    @Test
    fun `region picker - every region for a super admin, own regions for others, admins only`() {
        val all = get("/v1/me/regions", superToken()).expect(200).body().map { it["id"].asText() }.toSet()
        assertTrue(all.containsAll(setOf(AdminDemo.HYD.toString(), AdminDemo.WGL.toString())))
        val hyd = get("/v1/me/regions", hydToken()).expect(200).body()
        assertTrue(hyd.any { it["id"].asText() == AdminDemo.HYD.toString() && it["district"].asText() == "Hyderabad" })
        assertFalse(hyd.any { it["id"].asText() == AdminDemo.WGL.toString() })
        assertEquals("admin_only", get("/v1/me/regions", newTechIn().token).expect(403).body()["code"].asText())
    }

    @Test
    fun `under emulation the profile is the tech's, read only, with the banner`() {
        val (techId, code) = newTech(region = AdminDemo.HYD)
        val start = post("/v1/admin/emulation", hydToken(), mapOf("tech_id" to techId.toString(), "reason" to "tech reports an empty worker list")).expect(201).body()
        val token = start["access_token"].asText()
        val p = get("/v1/me/profile", token).expect(200).body()
        assertEquals("field_tech", p["ui_mode"].asText()); assertEquals(code, p["display_name"].asText())
        val c = p["capabilities"].map { it.asText() }.toSet()
        assertTrue("read_only" in c); assertFalse("capture" in c); assertFalse("check_in" in c); assertFalse("emulate_tech" in c)
        assertEquals(start["session"]["id"].asText(), p["emulation"]["session_id"].asText())
        assertEquals(code, p["emulation"]["tech_employee_code"].asText()); assertEquals("district_coordinator", p["emulation"]["admin_role"].asText())
        assertFalse(p["emulation"]["expires_at"].isNull)
        get("/v1/me/tech-summary", token).expect(200)
    }

    @Test
    fun `tech summary counts the tech's own week and is audited`() {
        val tech = newTechIn()
        checkIn(tech.fx, payload(tech.fx, clock.now)).let { check(it.response.status in 200..201) { "check-in ${it.response.status}" } }
        val id = worker(tech); worker(tech)
        val v = version(tech, id)
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Server first")).expect(200)
        val stale = mapOf("op_id" to newOpId(), "entity" to "worker", "entity_id" to id.toString(), "base_version" to v, "patch" to mapOf("employer_name" to "Offline"))
        assertEquals("conflict", post("/v1/sync/push", tech.token, mapOf("operations" to listOf(stale))).expect(200).body()["results"][0]["status"].asText())

        val s = get("/v1/me/tech-summary", tech.token).expect(200).body()
        assertEquals(tech.fx.techId.toString(), s["tech_id"].asText()); assertEquals(tech.fx.employeeCode, s["employee_code"].asText())
        assertEquals(1, s["shifts_this_week"].asInt()); assertTrue(s["on_shift_now"].asBoolean())
        assertEquals(2, s["workers_registered_this_week"].asInt())
        assertEquals(0, s["enrollments_total"].asInt()); assertNull(s["correction_rate_pct"]?.takeIf { !it.isNull })
        assertEquals(1, s["open_conflicts"].asInt())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'tech_summary.read' AND actor_id = ?", Int::class.java, tech.fx.techId))
        // another tech's summary is their own
        val other = get("/v1/me/tech-summary", newTechIn().token).expect(200).body()
        assertEquals(0, other["workers_registered_this_week"].asInt()); assertEquals(0, other["open_conflicts"].asInt())
        assertFalse(UUID.fromString(other["tech_id"].asText()) == tech.fx.techId)
    }
}
