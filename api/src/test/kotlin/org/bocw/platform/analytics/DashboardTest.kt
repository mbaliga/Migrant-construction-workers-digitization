package org.bocw.platform.analytics

import com.fasterxml.jackson.databind.JsonNode
import org.bocw.platform.common.Role
import org.bocw.platform.todayInIndia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DashboardTest : AnalyticsTestBase() {
    private fun tile(body: JsonNode, id: String): JsonNode = body["tiles"].first { it["id"].asText() == id }
    private fun dashAudits(name: String): Int =
        owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'dashboard.read' AND detail->>'dashboard' = ?", Int::class.java, name)!!

    @Test
    fun `overview is region scoped, suppresses small groups and leaves out category totals without the permission`() {
        val big = newDistrict(); val small = newDistrict()
        seedEnrollments(big, 12); seedEnrollments(small, 3)
        val before = dashAudits("overview")

        val a = get("/v1/admin/dashboard/overview", coordinator(big)).expect(200).body()
        assertEquals("overview", a["name"].asText())
        val byDistrict = tile(a, "enrollments_by_district")["rows"]
        assertEquals(listOf(big.name), byDistrict.map { it[0].asText() }, "a coordinator sees only their district")
        assertEquals(12, byDistrict[0][1].asInt())
        assertEquals(listOf("category_totals"), a["omitted_tiles"].map { it.asText() })
        assertFalse(a["tiles"].any { it["id"].asText() == "category_totals" })
        assertTrue(a["tiles"].map { it["id"].asText() }.containsAll(listOf("funnel", "renewals_due", "claims_stuck")))

        val b = get("/v1/admin/dashboard/overview", coordinator(small)).expect(200).body()
        val row = tile(b, "enrollments_by_district")["rows"][0]
        assertEquals(small.name, row[0].asText()); assertEquals("<10", row[1].asText(), "3 enrollments: suppressed")
        assertTrue(tile(b, "enrollments_by_district")["suppressed_groups"].asInt() >= 1)

        // a state admin holds view_social_category: nothing is omitted
        val s = get("/v1/admin/dashboard/overview", adminToken(Role.STATE_ADMIN)).expect(200).body()
        assertEquals(0, s["omitted_tiles"].size()); tile(s, "category_totals")
        assertEquals(before + 3, dashAudits("overview"), "one audit row per call")
    }

    @Test
    fun `field-team and renewals dashboards answer and unknown names are 404`() {
        val d = newDistrict(); seedEnrollments(d, 11, validUntil = todayInIndia().plusDays(40))
        val ft = get("/v1/admin/dashboard/field-team", coordinator(d)).expect(200).body()
        assertEquals(listOf("techs_last_7_days", "team_by_day"), ft["tiles"].map { it["id"].asText() })
        val r = get("/v1/admin/dashboard/renewals", coordinator(d), "reason" to "weekly renewal review").expect(200).body()
        assertEquals(listOf("renewals_by_bucket", "renewals_by_district"), r["tiles"].map { it["id"].asText() })
        assertEquals(setOf(d.name), tile(r, "renewals_by_district")["rows"].map { it[0].asText() }.toSet())
        assertEquals(1, owner.queryForObject(
            "SELECT count(*) FROM audit_log WHERE action = 'dashboard.read' AND detail->>'dashboard' = 'renewals' AND reason = 'weekly renewal review'", Int::class.java)!!)
        assertEquals("dashboard_not_found", get("/v1/admin/dashboard/secret", coordinator(d)).expect(404).body()["code"].asText())
        get("/v1/admin/dashboard/overview", newTechIn().token).expect(403)
    }

    @Test
    fun `activity counts the team's work per day inside the asked days and the caller's district only`() {
        val d = newDistrict(); val other = newDistrict(); val today = todayInIndia()
        val ws = seedEnrollments(d, 3); seedEnrollments(other, 5)
        // one worker registered 5 days ago, with a claim filed 4 days ago and paid 3 days ago
        val noon = { day: java.time.LocalDate -> java.sql.Timestamp.from(day.atTime(12, 0).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant()) }
        owner.update("UPDATE worker SET created_at = ? WHERE id = ?", noon(today.minusDays(5)), ws[0])
        val scheme = owner.queryForObject("SELECT id FROM scheme WHERE code = 'MATERNITY'", java.util.UUID::class.java)
        owner.update(
            """INSERT INTO claim (id, worker_id, scheme_id, claimant_type, claimant_id, filed_on, status, amount_inr, board_ref_no, status_changed_at)
               VALUES (?, ?, ?, 'worker', ?, ?, 'paid', 1000, 'REF-1', ?)""",
            java.util.UUID.randomUUID(), ws[0], scheme, ws[0], today.minusDays(4), noon(today.minusDays(3)),
        )
        fun days(vararg q: Pair<String, String>): Map<String, List<Int>> =
            tile(get("/v1/admin/dashboard/activity", coordinator(d), *q).expect(200).body(), "team_output_by_day")["rows"].associate { r -> r[0].asText() to r.drop(1).map { it.asInt() } }

        val all = days()
        assertEquals(listOf(2, 3, 0, 0), all[today.toString()], "small numbers of staff work are shown, other districts are not counted")
        assertEquals(listOf(1, 0, 0, 0), all[today.minusDays(5).toString()])
        assertEquals(listOf(0, 0, 1, 0), all[today.minusDays(4).toString()])
        assertEquals(listOf(0, 0, 0, 1), all[today.minusDays(3).toString()])
        assertEquals(setOf(today.minusDays(4).toString(), today.minusDays(3).toString()), days("from" to today.minusDays(4).toString(), "to" to today.minusDays(1).toString()).keys)
        for ((from, to) in listOf(today to today.minusDays(1), today.minusDays(900) to today)) {
            assertEquals("validation_failed", get("/v1/admin/dashboard/activity", coordinator(d), "from" to from.toString(), "to" to to.toString()).expect(422).body()["code"].asText())
        }
    }

    @Test
    fun `workers lists home states, hides small groups and totals the funnel`() {
        val d = newDistrict()
        val ws = seedEnrollments(d, 16)
        ws.take(12).forEach { owner.update("UPDATE worker SET is_migrant = true, origin_state = 'Odisha' WHERE id = ?", it) }
        ws.drop(12).forEach { owner.update("UPDATE worker SET is_migrant = true, origin_state = 'Bihar' WHERE id = ?", it) }
        val body = get("/v1/admin/dashboard/workers", coordinator(d)).expect(200).body()
        assertEquals(listOf("origin_states", "funnel_total", "claims_stuck_total"), body["tiles"].map { it["id"].asText() })
        assertEquals("16", tile(body, "funnel_total")["rows"][0][0].asText())
        val rows = tile(body, "origin_states")["rows"].associate { it[0].asText() to it[1].asText() }
        assertEquals(mapOf("Bihar" to "<10", "Odisha" to "12"), rows)
    }
}
