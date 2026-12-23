package org.bocw.platform.analytics

import java.util.UUID
import org.bocw.platform.common.Role
import org.bocw.platform.todayInIndia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class AnalyticsViewsTest : AnalyticsTestBase() {
    @Autowired lateinit var props: AnalyticsProperties

    private val enrollmentsSql = "SELECT district, trade, enrollments, approved FROM analytics.enrollments_by_district_month WHERE district = '%s' ORDER BY trade"

    // ================================================================== catalog

    @Test
    fun `the catalog documents every relation and column and hides the restricted table from coordinators`() {
        val d = newDistrict()
        val body = get("/v1/admin/analytics/catalog", coordinator(d)).expect(200).body()
        val relations = body["relations"].associateBy { it["name"].asText() }
        assertEquals(
            setOf("enrollments_by_district_month", "claims_funnel", "tech_daily_metrics", "renewals_due", "claims_stuck_30d", "graph_edges_agg", "team_output_by_day", "origin_states"), relations.keys,
            "district coordinators do not see social_category_counts",
        )
        for (r in relations.values) {
            assertTrue(r["description"].asText().length > 40, "relation ${r["name"]} is documented")
            for (c in r["columns"]) {
                assertTrue(c["description"].asText().length > 8, "${r["name"]}.${c["name"]} is documented")
                assertTrue(c["semantic"].asText() in setOf("dimension", "count", "measure", "metric"), "${r["name"]}.${c["name"]} has a semantic tag: ${c["semantic"]}")
                assertFalse(c["description"].asText().startsWith("["), "tags are stripped from descriptions")
            }
        }
        val funnel = relations.getValue("claims_funnel")["columns"].associateBy { it["name"].asText() }
        assertEquals("count", funnel.getValue("met")["semantic"].asText())
        assertEquals("measure", funnel.getValue("days_met_to_form")["semantic"].asText())
        assertEquals("dimension", funnel.getValue("district")["semantic"].asText())
        assertTrue(body["rules"].size() >= 5)
        // state_admin and super_admin may use the social category table
        val state = get("/v1/admin/analytics/catalog", adminToken(Role.STATE_ADMIN)).expect(200).body()["relations"].map { it["name"].asText() }
        assertTrue("social_category_counts" in state)
        val social = get("/v1/admin/analytics/catalog", superToken()).expect(200).body()["relations"].first { it["name"].asText() == "social_category_counts" }
        assertEquals("view_social_category", social["required_permission"].asText())
    }

    @Test
    fun `no analytics column can identify a person`() {
        val cols = owner.queryForList(
            """SELECT c.relname || '.' || a.attname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace JOIN pg_attribute a ON a.attrelid = c.oid
                WHERE n.nspname = 'analytics' AND a.attnum > 0 AND NOT a.attisdropped AND c.relkind IN ('v', 'r')""", String::class.java,
        )
        assertTrue(cols.size > 40)
        val forbidden = Regex("(name|phone|mobile|aadhaar|address|dob|birth|worker_id|email|ration|voter|ifsc|account|note|notes)")
        cols.forEach { assertFalse(forbidden.containsMatchIn(it.substringAfter('.').replace("district", "")) , "suspicious column $it") }
    }

    // ================================================================== region scoping through the views

    @Test
    fun `a district coordinator sees only their district through every view and super admin sees all`() {
        val a = newDistrict(); val b = newDistrict()
        seedEnrollments(a, 12, status = "approved"); seedEnrollments(b, 11, status = "approved")
        val tokenA = coordinator(a)
        val resA = ask(tokenA, "SELECT district, sum(enrollments) AS total FROM analytics.enrollments_by_district_month GROUP BY district").expect(200)
        val districtsA = rows(resA).map { it[0].asText() }
        assertEquals(listOf(a.name), districtsA, "only the coordinator's district")
        assertEquals(12, rows(resA)[0][1].asInt())
        val resB = ask(coordinator(b), "SELECT district, sum(enrollments) AS total FROM analytics.enrollments_by_district_month GROUP BY district").expect(200)
        assertEquals(listOf(b.name), rows(resB).map { it[0].asText() })
        val all = rows(ask(superToken(), "SELECT district FROM analytics.enrollments_by_district_month GROUP BY district").expect(200)).map { it[0].asText() }.toSet()
        assertTrue(a.name in all && b.name in all)
        // a coordinator of an empty district sees nothing, a coordinator with no regions sees nothing
        assertEquals(0, ask(coordinator(newDistrict()), "SELECT * FROM analytics.enrollments_by_district_month").expect(200).body()["row_count"].asInt())
        assertEquals(0, ask(adminToken(Role.DISTRICT_COORDINATOR), "SELECT * FROM analytics.claims_funnel").expect(200).body()["row_count"].asInt())
        // the same holds for the other views
        seedEnrollments(a, 3, validUntil = todayInIndia().plusDays(20)); seedEnrollments(b, 3, validUntil = todayInIndia().plusDays(20))
        for (view in listOf("claims_funnel", "renewals_due", "claims_stuck_30d")) {
            val ds = rows(ask(tokenA, "SELECT district FROM analytics.$view GROUP BY district").expect(200)).map { it[0].asText() }
            assertTrue(ds.all { it == a.name }, "$view leaks other districts: $ds")
        }
        assertEquals(listOf(a.name), rows(ask(tokenA, "SELECT district FROM analytics.renewals_due GROUP BY district").expect(200)).map { it[0].asText() })
    }

    @Test
    fun `the views really are region aware at the database level for bocw_app contexts`() {
        val a = newDistrict(); val b = newDistrict()
        seedEnrollments(a, 2); seedEnrollments(b, 2)
        withRls("district_coordinator", listOf(a.region)) { c ->
            c.prepareStatement("SELECT DISTINCT district FROM analytics.enrollments_by_district_month").use { ps ->
                ps.executeQuery().use { rs ->
                    val seen = generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                    assertTrue(a.name in seen && b.name !in seen, "bocw_app sees ${seen.size} districts through the view, only its own")
                }
            }
        }
        withRls("worker", emptyList(), UUID.randomUUID()) { c ->
            c.prepareStatement("SELECT count(*) FROM analytics.enrollments_by_district_month").use { ps -> ps.executeQuery().use { rs -> rs.next(); assertEquals(0, rs.getInt(1), "workers see no analytics") } }
        }
    }

    // ================================================================== suppression

    @Test
    fun `a group of 9 is shown as less than 10 and a group of 10 shows its count`() {
        val d = newDistrict()
        seedEnrollments(d, 9, trade = "mason"); seedEnrollments(d, 10, trade = "painter")
        val r = ask(coordinator(d), enrollmentsSql.format(d.name)).expect(200)
        val byTrade = rows(r).associateBy { it[1].asText() }
        assertEquals("<10", byTrade.getValue("mason")[2].asText(), "9 workers: suppressed")
        assertEquals("<10", byTrade.getValue("mason")[3].asText(), "the status counts of the suppressed group are masked too")
        assertEquals(10, byTrade.getValue("painter")[2].asInt(), "10 workers: shown")
        assertEquals(10, byTrade.getValue("painter")[3].asInt())
        assertEquals(1, r.body()["suppressed_groups"].asInt())
        assertEquals(2, r.body()["row_count"].asInt())
        assertEquals(listOf("dimension", "dimension", "count", "count"), r.body()["columns"].map { it["semantic"].asText() })
        assertTrue(r.body()["caveats"].any { it.asText().contains("<10") })
        // the text never contains the real number
        assertFalse(r.text().contains("\"mason\",9"))
    }

    @Test
    fun `an aggregate over a small group is suppressed through aliases and expressions`() {
        val d = newDistrict()
        seedEnrollments(d, 7, trade = "mason")
        val tok = coordinator(d)
        for (sql in listOf(
            "SELECT sum(enrollments) AS total FROM analytics.enrollments_by_district_month WHERE district = '${d.name}'",
            "SELECT sum(enrollments) FROM analytics.enrollments_by_district_month WHERE district = '${d.name}'",
            "WITH t AS (SELECT district, sum(approved) AS n FROM analytics.enrollments_by_district_month GROUP BY district) SELECT district, n AS people FROM t",
            "SELECT district, max(enrollments) FROM analytics.enrollments_by_district_month GROUP BY district",
        )) {
            val r = ask(tok, sql).expect(200)
            assertEquals(1, r.body()["suppressed_groups"].asInt(), sql)
            val row = rows(r)[0]
            assertEquals("<10", row.last().asText(), sql)
        }
        // arithmetic on a count hides it from the "<10" rule (7 * 2 = 14), so it counts as a measure: refused alone, masked next to its count
        assertEquals("count_column_required", ask(tok, "SELECT district, enrollments * 2 AS doubled FROM analytics.enrollments_by_district_month").expect(422).body()["rule"].asText())
        val ratio = ask(tok, "SELECT district, sum(enrollments) AS n, round(100.0 * sum(approved) / nullif(sum(enrollments), 0), 1) AS pct FROM analytics.enrollments_by_district_month GROUP BY district").expect(200)
        assertEquals(listOf(listOf("<10", "suppressed")), rows(ratio).map { listOf(it[1].asText(), it[2].asText()) })
        val both = rows(ask(tok, "SELECT district, enrollments, enrollments * 2 AS doubled FROM analytics.enrollments_by_district_month").expect(200))[0]
        assertEquals(listOf("<10", "suppressed"), listOf(both[1].asText(), both[2].asText()))
        // a total of 14 over two groups is shown
        seedEnrollments(d, 7, trade = "painter")
        val r = ask(tok, "SELECT sum(enrollments) AS total FROM analytics.enrollments_by_district_month WHERE district = '${d.name}'").expect(200)
        assertEquals(14, rows(r)[0][0].asInt())
        assertEquals(0, r.body()["suppressed_groups"].asInt())
    }

    @Test
    fun `measures of a suppressed group are masked and measures need a count column`() {
        val d = newDistrict()
        seedEnrollments(d, 4)
        val tok = coordinator(d)
        val r = ask(tok, "SELECT district, met, days_met_to_form, days_form_to_approved FROM analytics.claims_funnel").expect(200)
        val row = rows(r)[0]
        assertEquals("<10", row[1].asText()); assertEquals("suppressed", row[2].asText()); assertEquals("suppressed", row[3].asText())
        // the funnel counts are all there for a big group
        val big = newDistrict(); seedEnrollments(big, 12)
        val rb = ask(coordinator(big), "SELECT met, form_filled, submitted, approved, claimed, paid, days_met_to_form FROM analytics.claims_funnel").expect(200)
        val b = rows(rb)[0]
        assertEquals(listOf(12, 12, 12, 12), b.take(4).map { it.asInt() })
        assertEquals(listOf("<10", "<10", "suppressed"), b.drop(4).map { it.asText() }, "stages with fewer than 10 workers (here 0) are suppressed and so are the medians of the row")
        // measures without a count are refused
        val bad = ask(tok, "SELECT district, days_met_to_form FROM analytics.claims_funnel").expect(422).body()
        assertEquals("sql_rejected", bad["code"].asText()); assertEquals("count_column_required", bad["rule"].asText())
        // staff metrics are not suppressed and need no count
        ask(tok, "SELECT tech_code, hours_on_site FROM analytics.tech_daily_metrics").expect(200)
    }

    @Test
    fun `filtering on counts or measures is refused because it would reveal small groups`() {
        val tok = coordinator(newDistrict())
        for (sql in listOf(
            "SELECT district FROM analytics.enrollments_by_district_month WHERE enrollments = 3",
            "SELECT district FROM analytics.enrollments_by_district_month GROUP BY district HAVING sum(enrollments) < 10",
            "WITH t AS (SELECT district, enrollments AS n FROM analytics.enrollments_by_district_month) SELECT district FROM t WHERE n < 10",
        )) {
            val r = ask(tok, sql).expect(422).body()
            assertEquals("filter_on_count", r["rule"].asText(), sql)
        }
        // ordering by a count is fine
        ask(tok, "SELECT district, enrollments FROM analytics.enrollments_by_district_month ORDER BY enrollments DESC LIMIT 5").expect(200)
    }

    // ================================================================== view contents

    @Test
    fun `the funnel counts stages and renewals and stuck claims are bucketed`() {
        val d = newDistrict()
        val ws = seedEnrollments(d, 12, status = "approved", validUntil = todayInIndia().plusDays(25)) +
            seedEnrollments(d, 10, status = "approved", validUntil = todayInIndia().plusDays(45)) +
            seedEnrollments(d, 11, status = "approved", validUntil = todayInIndia().plusDays(80)) +
            seedEnrollments(d, 10, status = "approved", validUntil = todayInIndia().plusDays(300))
        val scheme = owner.queryForObject("SELECT id FROM scheme ORDER BY code LIMIT 1", UUID::class.java)!!
        // 11 open claims filed 40 days ago, 1 paid
        ws.take(12).forEachIndexed { i, w ->
            owner.update(
                "INSERT INTO claim (id, worker_id, scheme_id, claimant_type, status, filed_on, status_changed_at) VALUES (?, ?, ?, 'worker', ?, ?, now())",
                UUID.randomUUID(), w, scheme, if (i == 0) "paid" else "filed", todayInIndia().minusDays(40),
            )
        }
        val tok = coordinator(d)
        val f = rows(ask(tok, "SELECT met, form_filled, submitted, approved, claimed, paid FROM analytics.claims_funnel").expect(200))[0]
        assertEquals(listOf(43, 43, 43, 43, 12), f.take(5).map { it.asInt() })
        assertEquals("<10", f[5].asText(), "1 paid is a small cell")
        val ren = rows(ask(tok, "SELECT bucket, workers FROM analytics.renewals_due ORDER BY bucket").expect(200)).associate { it[0].asText() to it[1].asInt() }
        assertEquals(mapOf("due_30" to 12, "due_60" to 10, "due_90" to 11), ren, "buckets are disjoint; the 300-day group is not due")
        val stuck = rows(ask(tok, "SELECT scheme_code, stuck_claims, avg_days_open, max_days_open FROM analytics.claims_stuck_30d").expect(200))
        assertEquals(1, stuck.size)
        assertEquals(11, stuck[0][1].asInt()); assertEquals(40.0, stuck[0][2].asDouble(), 0.01); assertEquals(40, stuck[0][3].asInt())
    }

    @Test
    fun `erased workers are not counted`() {
        val d = newDistrict()
        val ws = seedEnrollments(d, 10)
        assertEquals(10, rows(ask(coordinator(d), "SELECT sum(enrollments) FROM analytics.enrollments_by_district_month").expect(200))[0][0].asInt())
        owner.update("UPDATE worker SET deleted_at = now(), deleted_reason = 'erased' WHERE id = ?", ws[0])
        assertEquals("<10", rows(ask(coordinator(d), "SELECT sum(enrollments) FROM analytics.enrollments_by_district_month").expect(200))[0][0].asText())
    }

    // ================================================================== exports

    @Test
    fun `the enrollments export is de-identified suppressed region scoped and audited`() {
        val d = newDistrict(); val other = newDistrict()
        seedEnrollments(d, 9, trade = "mason"); seedEnrollments(d, 10, trade = "painter"); seedEnrollments(other, 12)
        val state = adminToken(Role.STATE_ADMIN, d.region)       // state admin of this district's region only
        val before = owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'export'", Int::class.java)!!
        val r = get("/v1/admin/exports/enrollments.csv", state, "district" to d.name, "reason" to "monthly report").expect(200)
        assertTrue(r.response.contentType!!.startsWith("text/csv"))
        assertTrue(r.response.getHeader("Content-Disposition")!!.contains("enrollments.csv"))
        val lines = r.text().trim().split("\r\n")
        assertEquals("district,month,trade,enrollments,captured,submitted,approved,rejected,lapsed", lines[0])
        assertEquals(3, lines.size)
        val painter = lines.first { ",painter," in it }.split(",")
        assertEquals("10", painter[3]); assertEquals("10", painter[6])
        assertTrue(lines.first { ",mason," in it }.split(",").let { it[3] == "<10" && it[6] == "<10" })
        assertFalse(r.text().contains(other.name), "other regions are not exported")
        val audit = owner.queryForList("SELECT reason, detail::text FROM audit_log WHERE action = 'export' ORDER BY id DESC LIMIT 1")[0]
        assertEquals("monthly report", audit["reason"])
        assertTrue(audit["detail"].toString().contains("\"row_count\": \"2\"") || audit["detail"].toString().contains("\"row_count\":\"2\""), audit["detail"].toString())
        assertEquals(before + 1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'export'", Int::class.java))
        // a district coordinator lacks export_data; the denied attempt is audited too
        get("/v1/admin/exports/enrollments.csv", coordinator(d)).expect(403)
        assertEquals(before + 2, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'export'", Int::class.java))
        // validation
        get("/v1/admin/exports/enrollments.csv", state, "from" to "yesterday").expect(400)
        get("/v1/admin/exports/enrollments.csv", state, "district" to "x'; DROP TABLE worker; --").expect(400)
        get("/v1/admin/exports/enrollments.csv", null).expect(401)
    }

    @Test
    fun `csv cells are escaped against spreadsheet formula injection`() {
        assertEquals("'=1+1", ExportService.csvCell("=1+1"))
        assertEquals("\"a,b\"", ExportService.csvCell("a,b"))
        assertEquals("12", ExportService.csvCell(12))
        assertEquals("-5", ExportService.csvCell(-5))
    }

    @Test
    fun `the limits are the documented ones`() {
        assertEquals(5000, props.statementTimeoutMs); assertEquals(1000, props.maxRows); assertEquals(10, props.minCell)
        assertNotEquals(0, props.exportMaxRows)
    }
}
