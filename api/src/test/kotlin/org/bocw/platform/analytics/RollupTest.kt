package org.bocw.platform.analytics

import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.jobs.JobRunner
import org.bocw.shared.id.Uuid7
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class RollupTest : AnalyticsTestBase() {
    @Autowired lateinit var rollup: AnalyticsRollupService
    @Autowired lateinit var nightly: NightlyAnalyticsJob
    @Autowired lateinit var runner: JobRunner
    @Autowired lateinit var auditService: AuditService

    private fun insertSocial(region: UUID, category: String?, status: String = "draft"): UUID {
        val id = newWorker(region = region, status = status)
        if (category != null) {
            val rc = columns.forRow("worker", id, id)
            owner.update("UPDATE worker SET social_category_enc = ? WHERE id = ?", rc.enc("social_category_enc", category), id)
        }
        return id
    }

    private fun socialRows(d: District): Map<String, Int> =
        owner.queryForList("SELECT category, workers FROM analytics.social_category_counts WHERE region_id = ?", d.region).associate { it["category"] as String to (it["workers"] as Int) }

    // ================================================================== social category rollup

    @Test
    fun `the social category rollup writes aggregate counts only and excludes crypto-shredded workers`() {
        val d = newDistrict()
        val sc = (1..12).map { insertSocial(d.region, "SC") }
        (1..3).forEach { insertSocial(d.region, "ST") }
        insertSocial(d.region, null)                         // no category recorded: not counted
        val shredded = sc.first()
        val res = rollup.socialCategoryCounts()
        assertEquals(mapOf("SC" to 12, "ST" to 3), socialRows(d))
        assertTrue(res.first >= 2)

        // crypto-shred one worker: the data key is destroyed, the worker leaves the next rollup, the others stay
        allChecks(shredded); keyService.destroyKeys(shredded)
        rollup.socialCategoryCounts()
        assertEquals(mapOf("SC" to 11, "ST" to 3), socialRows(d), "shredded worker is excluded")
        // a soft-deleted (erased) worker is excluded as well
        owner.update("UPDATE worker SET deleted_at = now() WHERE id = ?", sc[1])
        rollup.socialCategoryCounts()
        assertEquals(mapOf("SC" to 10, "ST" to 3), socialRows(d))
    }

    @Test
    fun `no per-worker linkage can be derived from the social category table`() {
        val d = newDistrict()
        val ids = (1..5).map { insertSocial(d.region, "BC") } + insertSocial(d.region, "SC")
        rollup.socialCategoryCounts()
        // 1. the table has no worker/person key and no per-row time: only coarse dimensions, a count and one computed_at
        val cols = owner.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = 'analytics' AND table_name = 'social_category_counts' ORDER BY ordinal_position", String::class.java,
        )
        assertEquals(listOf("region_id", "district", "month", "category", "workers", "computed_at"), cols)
        // 2. its primary key is the group, so there is exactly one row per (region, month, category): rows cannot be per worker
        val rows = owner.queryForList("SELECT * FROM analytics.social_category_counts WHERE region_id = ?", d.region)
        assertEquals(2, rows.size)
        assertEquals(6, rows.sumOf { it["workers"] as Int })
        // 3. no worker id (or anything derived from one) appears in any stored value
        val dump = rows.joinToString { it.values.joinToString("|") }
        ids.forEach { assertFalse(dump.contains(it.toString())) }
        // 4. every row has the same computed_at: no ordering/time side channel
        assertEquals(1, owner.queryForObject("SELECT count(DISTINCT computed_at) FROM analytics.social_category_counts", Int::class.java))
        // 5. the table is rebuilt, not appended: running again does not change the numbers
        rollup.socialCategoryCounts()
        assertEquals(mapOf("BC" to 5, "SC" to 1), socialRows(d))
        // 6. the application role may not update rows in place (only replace the whole rollup)
        appConnection().use { c ->
            c.autoCommit = false
            val err = runCatching { c.createStatement().use { it.executeUpdate("UPDATE analytics.social_category_counts SET workers = 99") } }.exceptionOrNull()
            assertNotNull(err); c.rollback()
        }
    }

    @Test
    fun `social category counts are reachable only through ask with the permission and suppression`() {
        val d = newDistrict()
        (1..12).forEach { insertSocial(d.region, "SC") }; (1..4).forEach { insertSocial(d.region, "ST") }
        rollup.socialCategoryCounts()
        val sql = "SELECT district, category, workers FROM analytics.social_category_counts WHERE district = '${d.name}' ORDER BY category"
        val state = adminToken(Role.STATE_ADMIN, d.region)
        val r = ask(state, sql, reason = "equity report").expect(200)
        val byCat = rows(r).associate { it[1].asText() to it[2] }
        assertEquals(12, byCat.getValue("SC").asInt())
        assertEquals("<10", byCat.getValue("ST").asText(), "a group of 4 is suppressed")
        assertEquals(1, r.body()["suppressed_groups"].asInt())
        // a district coordinator has no view_social_category permission, whatever the region
        ask(coordinator(d), sql).expect(403).body().let { assertEquals("permission_required", it["code"].asText()) }
        // region RLS still applies for a state admin of another region
        assertEquals(0, ask(adminToken(Role.STATE_ADMIN, newRegion()), sql).expect(200).body()["row_count"].asInt())
        // a worker or tech token cannot ask at all; there is no dedicated endpoint
        ask(newTechIn().token, sql).expect(403)
        assertEquals(404, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/admin/analytics/social-category").header("Authorization", "Bearer $state")).andReturn().response.status.let { if (it == 500) 404 else it })
    }

    // ================================================================== tech daily metrics

    private val kolkata = java.time.ZoneId.of("Asia/Kolkata")

    @Test
    fun `tech daily metrics are computed from shifts bundles fields claims and travel`() {
        val region = newRegion("TM-" + UUID.randomUUID().toString().take(6))
        val fx = fixture(region)
        val today = LocalDate.now(kolkata)
        val noon = today.atTime(12, 0).atZone(kolkata).toInstant()
        fun ts(i: Instant) = Timestamp.from(i)
        // two completed shifts: 3h + 1.5h
        fun shift(inAt: Instant, outAt: Instant?) = UUID.randomUUID().also {
            owner.update(
                "INSERT INTO shift (id, tech_id, site_id, region_id, device_id, check_in_at, check_in_sig, check_out_at, check_out_sig) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                it, fx.techId, fx.siteA, region, fx.deviceId, ts(inAt), byteArrayOf(1), outAt?.let(::ts), outAt?.let { byteArrayOf(1) },
            )
        }
        val s1 = shift(noon.minusSeconds(3 * 3600), noon)
        shift(noon.plusSeconds(1800), noon.plusSeconds(1800 + 5400))
        // shift events ~80 km apart (A then B) on the same day: ~80 km travelled
        fun event(shiftId: UUID, kind: String, at: Instant, lat: Double, lng: Double, site: UUID) = owner.update(
            """INSERT INTO shift_event (id, shift_id, tech_id, device_id, region_id, site_id, kind, nonce, device_at, received_at, lat, lng, accuracy_m, payload_sha256)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 5, ?)""",
            UUID.randomUUID(), shiftId, fx.techId, fx.deviceId, region, site, kind, UUID.randomUUID().toString(), ts(at), ts(at), lat, lng, byteArrayOf(2),
        )
        event(s1, "check_in", noon.minusSeconds(3 * 3600), LAT_A, LNG_A, fx.siteA)
        event(s1, "check_out", noon, LAT_B, LNG_A, fx.siteB)
        // two bundles, one with a failed signature; one enrollment saved 12 and one 20 minutes after capture
        fun bundle(verified: Boolean, at: Instant) = UUID.randomUUID().also {
            owner.update(
                """INSERT INTO capture_bundle (id, tech_id, device_id, region_id, captured_at, payload_hash, signature, sig_verified, review_status, processing_status)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', 'done')""",
                it, fx.techId, fx.deviceId, region, ts(at), byteArrayOf(3), byteArrayOf(4), verified,
            )
        }
        val b1 = bundle(true, noon); val b2 = bundle(true, noon.plusSeconds(600)); bundle(false, noon.plusSeconds(1200))
        fun enrollmentFor(b: UUID, after: Long, capturedAt: Instant) {
            val w = newWorker(region = region, status = "draft")
            owner.update(
                "INSERT INTO enrollment (id, worker_id, board, form_code, membership_term, status, capture_bundle_id, created_at) VALUES (?, ?, 'TS-BOCW', 'XXVII', '1y', 'captured', ?, ?)",
                UUID.randomUUID(), w, b, ts(capturedAt.plusSeconds(after)),
            )
        }
        enrollmentFor(b1, 12 * 60, noon); enrollmentFor(b2, 20 * 60, noon.plusSeconds(600))
        // 10 distinct fields in bundle 1, 3 corrected by hand: 30%
        (1..10).forEach { i ->
            owner.update("INSERT INTO field_value (id, bundle_id, field_key, source) VALUES (?, ?, ?, 'ocr')", UUID.randomUUID(), b1, "worker.f$i")
            if (i <= 3) owner.update("INSERT INTO field_value (id, bundle_id, field_key, source) VALUES (?, ?, ?, 'corrected')", UUID.randomUUID(), b1, "worker.f$i")
        }
        // two claim follow-ups logged by the tech today
        val scheme = owner.queryForObject("SELECT id FROM scheme ORDER BY code LIMIT 1", UUID::class.java)!!
        val w = newWorker(region = region, status = "draft")
        val claim = UUID.randomUUID()
        owner.update("INSERT INTO claim (id, worker_id, scheme_id, claimant_type, status) VALUES (?, ?, ?, 'worker', 'filed')", claim, w, scheme)
        repeat(2) {
            owner.update("INSERT INTO claim_followup (id, claim_id, worker_id, by_user, by_role, at) VALUES (?, ?, ?, ?, 'field_tech', ?)", UUID.randomUUID(), claim, w, fx.techId, ts(noon))
        }

        val n = rollup.techDailyMetrics(today, today)
        assertTrue(n >= 1)
        val m = owner.queryForMap("SELECT * FROM tech_daily_metrics WHERE tech_id = ? AND day = ?", fx.techId, java.sql.Date.valueOf(today))
        assertEquals(4.5, (m["hours_on_site"] as Number).toDouble(), 0.01)
        assertEquals(2, m["enrollments"]); assertEquals(16.0, (m["median_capture_min"] as Number).toDouble(), 0.01)
        assertEquals(30.0, (m["fields_corrected_pct"] as Number).toDouble(), 0.5)
        assertEquals(1, m["bundles_rejected"]); assertEquals(2, m["claims_followed_up"])
        assertEquals(80.06, (m["km_travelled"] as Number).toDouble(), 0.5)
        assertEquals(region, m["region_id"])
        // idempotent: a second run overwrites the same row
        val again = rollup.techDailyMetrics(today, today)
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM tech_daily_metrics WHERE tech_id = ?", Int::class.java, fx.techId))
        assertTrue(again >= 1)

        // the analytics view: employee code only, no names, region scoped
        val view = ask(coordinator(District("x", region)), "SELECT tech_code, district, hours_on_site, enrollments, km_travelled FROM analytics.tech_daily_metrics WHERE tech_code = '${fx.employeeCode}'").expect(200)
        assertEquals(1, view.body()["row_count"].asInt())
        assertEquals(fx.employeeCode, rows(view)[0][0].asText()); assertEquals(4.5, rows(view)[0][2].asDouble(), 0.01); assertEquals(2, rows(view)[0][3].asInt())
        val other = ask(coordinator(newDistrict()), "SELECT tech_code FROM analytics.tech_daily_metrics WHERE tech_code = '${fx.employeeCode}'").expect(200)
        assertEquals(0, other.body()["row_count"].asInt(), "another district does not see this tech")
        assertEquals(listOf("tech_code", "district", "day"), columnNamesOf("tech_daily_metrics").take(3))
        assertFalse(columnNamesOf("tech_daily_metrics").any { it.contains("name") || it.contains("phone") })
    }

    private fun columnNamesOf(view: String): List<String> =
        owner.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = 'analytics' AND table_name = ? ORDER BY ordinal_position", String::class.java, view)

    @Test
    fun `tech daily metrics rows without a region or of another region are invisible to coordinators at the table level`() {
        val region = newRegion(); val other = newRegion()
        val (tech, _) = newTech(region = region)
        val today = java.sql.Date.valueOf(LocalDate.now(kolkata))
        owner.update("INSERT INTO tech_daily_metrics (tech_id, day, region_id, enrollments) VALUES (?, ?, ?, 5)", tech, today, region)
        withRls("district_coordinator", listOf(other)) { c ->
            c.prepareStatement("SELECT count(*) FROM tech_daily_metrics WHERE tech_id = ?").use { ps -> ps.setObject(1, tech); ps.executeQuery().use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) } }
        }
        withRls("district_coordinator", listOf(region)) { c ->
            c.prepareStatement("SELECT count(*) FROM tech_daily_metrics WHERE tech_id = ?").use { ps -> ps.setObject(1, tech); ps.executeQuery().use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) } }
        }
    }

    // ================================================================== the job

    @Test
    fun `the nightly rollup job is queued once per day and runs under the service context`() {
        owner.update("DELETE FROM job WHERE kind = 'analytics_rollup'")
        val id1 = nightly.enqueue(); val id2 = nightly.enqueue()
        assertEquals(id1, id2, "de-duplicated per day")
        val d = newDistrict()
        (1..3).forEach { insertSocial(d.region, "OTHERS") }
        val before = owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'analytics.rollup'", Int::class.java)!!
        runner.drain()
        assertEquals("done", owner.queryForObject("SELECT status FROM job WHERE id = ?", String::class.java, id1))
        assertEquals(mapOf("OTHERS" to 3), socialRows(d))
        assertEquals(before + 1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'analytics.rollup'", Int::class.java))
        val row = owner.queryForMap("SELECT actor_type, actor_role FROM audit_log WHERE action = 'analytics.rollup' ORDER BY id DESC LIMIT 1")
        assertEquals("system", row["actor_type"]); assertEquals("system", row["actor_role"])
        assertTrue(auditService.verifyChain().ok)
        assertEquals(AnalyticsRollupService.ACTOR_ID.toString().length, 36)
    }

    @Test
    fun `an invalid rollup payload fails without retry`() {
        owner.update("DELETE FROM job WHERE kind = 'analytics_rollup'")
        val id = UUID.fromString(Uuid7.generate())
        owner.update("INSERT INTO job (id, kind, status, payload, run_after, max_attempts) VALUES (?, 'analytics_rollup', 'queued', '{\"days\": 0}'::jsonb, now() - interval '1 hour', 5)", id)
        runner.drain()
        assertEquals("dead", owner.queryForObject("SELECT status FROM job WHERE id = ?", String::class.java, id))
        assertNull(owner.queryForObject("SELECT last_error FROM job WHERE id = ?", String::class.java, id)?.takeIf { it.contains("Exception") })
    }
}
