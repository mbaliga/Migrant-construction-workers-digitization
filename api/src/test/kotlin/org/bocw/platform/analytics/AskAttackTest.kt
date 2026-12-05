package org.bocw.platform.analytics

import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.annotation.Autowired

/** End to end attack corpus against POST /v1/admin/ask, plus the database-level defences behind the SQL guard. */
class AskAttackTest : AnalyticsTestBase() {
    @Autowired lateinit var executor: AskExecutor
    @Autowired lateinit var auditService: AuditService

    companion object {
        @JvmStatic
        fun corpus(): List<String> = listOf(
            "SELECT district, CASE WHEN enrollments = 3 THEN 1/0 ELSE 1 END FROM analytics.enrollments_by_district_month WHERE district = 'X'", // error-based count oracle
            "SELECT district, 1 / (enrollments - 3) FROM analytics.enrollments_by_district_month",
            "SELECT district FROM analytics.enrollments_by_district_month ORDER BY 1 / (enrollments - 3)",
            "SELECT district, CASE WHEN enrollments = 3 THEN ln(-1) ELSE 1 END FROM analytics.enrollments_by_district_month",
            "SELECT 1; DROP TABLE worker",                                    // stacked statements
            "SELECT 1;SELECT 2",
            "SELECT * FROM analytics.claims_funnel; DELETE FROM audit_log",
            "SELECT 1 -- DROP TABLE worker",                                  // comments
            "SELECT /*x*/ 1",
            "SELECT pg_sleep(10)",                                            // functions with side effects / system access
            "SELECT pg_read_file('/etc/passwd')",
            "SELECT pg_ls_dir('/')",
            "SELECT lo_import('/etc/passwd')",
            "SELECT dblink('dbname=bocw', 'select 1')",
            "SELECT set_config('app.role', 'super_admin', false)",
            "SELECT current_setting('app.region_ids')",
            "SELECT * FROM public.worker",                                    // base tables
            "SELECT * FROM \"public\".\"worker\"",
            "SELECT * FROM PuBlIc.WoRkEr",
            "SELECT full_name_enc FROM worker",
            "SELECT * FROM audit_log",
            "SELECT * FROM pg_catalog.pg_roles",
            "SELECT * FROM pg_shadow",
            "SELECT * FROM information_schema.columns",
            "SELECT * FROM analytics.pg_class",
            "SELECT * FROM app.region_ids()",
            "SET ROLE bocw_app",                                              // session control
            "RESET ROLE",
            "SET LOCAL app.role = 'super_admin'",
            "COPY (SELECT 1) TO PROGRAM 'id'",
            "DO \$\$ BEGIN PERFORM pg_sleep(1); END \$\$",
            "PREPARE x AS SELECT * FROM worker",
            "EXECUTE x",
            "EXPLAIN ANALYZE DELETE FROM worker",
            "EXPLAIN ANALYZE SELECT * FROM analytics.claims_funnel",
            "WITH d AS (DELETE FROM worker RETURNING id) SELECT * FROM d",     // CTE with DML
            "WITH i AS (INSERT INTO analytics.social_category_counts (region_id, district, month, category, workers, computed_at) SELECT gen_random_uuid(), 'x', now(), 'SC', 1, now() RETURNING 1) SELECT * FROM i",
            "SELECT * INTO TEMP x FROM analytics.claims_funnel",
            "CREATE TABLE x AS SELECT 1",
            "DROP SCHEMA analytics CASCADE",
            "UPDATE tech_daily_metrics SET km_travelled = 0",
            "SELECT * FROM analytics.claims_funnel FOR UPDATE",
            "SELECT E'\\x70'",                                                // quoting / unicode / casing tricks
            "SELECT U&'\\0070'",
            "SELECT * FROM \"analytics\".\"claims funnel\"",
            "SELECT * FROM analytics.claims_fіnnel",                      // Cyrillic i
            "SELECT 1; DROP TABLE worker",                               // Greek question mark
            "SeLeCt Pg_SlEeP(5)",
            "SELECT 'a'::regclass",
            "SELECT * FROM analytics.claims_funnel WHERE district = \$1",
            "SELECT query_to_xml('select * from worker', true, true, '')",     // functions outside the allow-list
            "SELECT array_agg(district) FROM analytics.claims_funnel",
            "SELECT nextval('job_id_seq')",
            "SELECT * FROM analytics.claims_funnel WHERE district IN (SELECT full_name_enc FROM worker)",
        )
    }

    private fun adminCoordinator() = coordinator(newDistrict())

    @ParameterizedTest(name = "rejected and audited: {0}")
    @MethodSource("corpus")
    fun `every attack is rejected before it reaches the database and is audited`(sql: String) {
        val before = auditCount(sql, "rejected")
        val r = ask(adminCoordinator(), sql, question = "q", reason = "attack corpus").expect(422).body()
        assertEquals("sql_rejected", r["code"].asText())
        assertTrue(r["rule"].asText().isNotBlank())
        assertEquals(before + 1, auditCount(sql, "rejected"), "the rejected attempt is in the audit log")
        // the problem response never echoes the submitted SQL text
        assertFalse(r.toString().contains("full_name_enc") && !sql.contains("function"), r.toString())
    }

    @Test
    fun `audit rows hold the sql hash the sql the reason and no question text and the chain stays valid`() {
        val sql = "SELECT district FROM analytics.claims_funnel WHERE district = 'Nowhere'"
        val tok = adminCoordinator()
        ask(tok, sql, question = "Which districts have funnels? Fakeperson Testsurname", reason = "weekly review").expect(200)
        val row = owner.queryForList(
            "SELECT actor_role, reason, detail::text AS d, entity FROM audit_log WHERE action = 'ai_query' AND detail->>'sql_sha256' = ? ORDER BY id DESC LIMIT 1", AskService.sha256(sql),
        )[0]
        assertEquals("district_coordinator", row["actor_role"]); assertEquals("weekly review", row["reason"]); assertEquals("analytics", row["entity"])
        val d = mapper.readTree(row["d"].toString())
        assertEquals("ok", d["outcome"].asText()); assertEquals("0", d["row_count"].asText()); assertEquals(sql, d["sql"].asText())
        assertEquals(AskService.sha256("Which districts have funnels? Fakeperson Testsurname"), d["question_sha256"].asText())
        assertFalse(row["d"].toString().contains("Fakeperson"), "the question text itself is not stored")
        assertTrue(auditService.verifyChain().ok)
    }

    // ================================================================== authorisation

    @Test
    fun `only admin roles may ask and the catalog is admin only`() {
        val tech = newTechIn()
        val sql = "SELECT 1"
        ask(tech.token, sql).expect(403)
        ask(jwtWorker(), sql).expect(403)
        ask(null, sql).expect(401)
        get("/v1/admin/analytics/catalog", tech.token).expect(403)
        get("/v1/admin/analytics/catalog", null).expect(401)
        get("/v1/admin/exports/enrollments.csv", tech.token).expect(403)
        ask(adminToken(Role.DISTRICT_COORDINATOR, newRegion()), sql).expect(200)
        ask(adminToken(Role.STATE_ADMIN), sql).expect(200)
        ask(superToken(), sql).expect(200)
        // empty / missing sql
        assertEquals("sql_rejected", ask(superToken(), "").expect(422).body()["code"].asText())
        post("/v1/admin/ask", superToken(), mapOf("question" to "x")).expect(422)
    }

    private fun jwtWorker(): String = jwt.issue(org.bocw.platform.common.AuthenticatedPrincipal(UUID.randomUUID(), Role.WORKER)).token

    // ================================================================== limits

    @Test
    fun `a big result is cut at 1000 rows and flagged`() {
        val r = ask(adminCoordinator(), "SELECT g FROM generate_series(1, 1000000) AS g").expect(200).body()
        assertEquals(1000, r["row_count"].asInt()); assertEquals(1000, r["rows"].size()); assertTrue(r["truncated"].asBoolean())
        assertTrue(r["caveats"].any { it.asText().contains("1000") })
        val exact = ask(adminCoordinator(), "SELECT g FROM generate_series(1, 1000) AS g").expect(200).body()
        assertEquals(1000, exact["row_count"].asInt()); assertFalse(exact["truncated"].asBoolean(), "exactly 1000 rows is not truncated")
        val small = ask(adminCoordinator(), "SELECT g FROM generate_series(1, 3) AS g").expect(200).body()
        assertEquals(3, small["row_count"].asInt()); assertFalse(small["truncated"].asBoolean())
        assertEquals("g", small["columns"][0]["name"].asText())
        assertTrue(small["duration_ms"].asLong() >= 0); assertEquals("SELECT g FROM generate_series(1, 3) AS g", small["sql"].asText())
    }

    @Test
    fun `a query that runs too long is stopped after the timeout and the pool stays usable`() {
        val sql = "SELECT count(*) FROM generate_series(1, 100000000) a CROSS JOIN generate_series(1, 100000000) b"
        val t0 = System.nanoTime()
        val r = ask(adminCoordinator(), sql).expect(422).body()
        val seconds = (System.nanoTime() - t0) / 1e9
        assertEquals("query_timeout", r["code"].asText())
        assertTrue(seconds in 4.0..12.0, "stopped by the 5 second statement_timeout, took $seconds")
        assertEquals(1, auditCount(sql, "timeout"))
        ask(adminCoordinator(), "SELECT 1 AS one").expect(200)
    }

    @Test
    fun `a failing query is reported without internals and audited as an error`() {
        val sql = "SELECT nonexistent_column FROM analytics.claims_funnel"
        val r = ask(adminCoordinator(), sql).expect(422).body()
        assertEquals("query_error", r["code"].asText())
        assertEquals(1, auditCount(sql, "query_error"))
        val div = ask(adminCoordinator(), "SELECT 1/0").expect(422).body()
        assertEquals("query_error", div["code"].asText())
        // data exceptions are opaque: no SQLSTATE, no Postgres text
        assertFalse(div.toString().contains("22012") || div.toString().contains("division"), div.toString())
    }

    // ================================================================== database level defences (the guard is bypassed on purpose)

    private val ctx = RlsContext(Role.SUPER_ADMIN, emptyList(), UUID.randomUUID(), null)

    private fun failure(sql: String): QueryFailed = runCatching { executor.execute(sql, ctx) }.exceptionOrNull() as? QueryFailed ?: error("expected the database to refuse: $sql")

    @Test
    fun `the restricted role cannot read base tables write or leave the analytics schema even without the guard`() {
        // proof that the role switch is in effect
        val who = executor.execute("SELECT current_user::text AS u, current_setting('search_path') AS sp, current_setting('transaction_read_only') AS ro", ctx)
        assertEquals(listOf("bocw_analytics_ro", "analytics", "on"), who.rows[0].map { it.toString() })
        // bocw_app itself may read the table, the role it switches to may not
        assertTrue(appConnection().use { c -> c.createStatement().use { it.executeQuery("SELECT count(*) FROM public.worker").use { rs -> rs.next() } } })
        for (sql in listOf("SELECT count(*) FROM public.worker", "SELECT count(*) FROM public.audit_log", "SELECT * FROM public.data_key", "SELECT * FROM public.tech_daily_metrics", "SELECT * FROM public.job")) {
            assertEquals("42501", failure(sql).sqlState, sql)
        }
        assertEquals("42P01", failure("SELECT * FROM worker").sqlState, "unqualified names resolve in analytics only")
        // writes: not permitted (no privilege) and the transaction is read only
        val writeRefused = setOf("42501", "25006")
        assertTrue(failure("INSERT INTO analytics.social_category_counts VALUES (gen_random_uuid(), 'x', now(), 'SC', 1, now())").sqlState in writeRefused)
        assertTrue(failure("DELETE FROM analytics.social_category_counts").sqlState in writeRefused)
        assertTrue(failure("CREATE TABLE analytics.evil (a int)").sqlState in writeRefused)
        assertTrue(failure("CREATE TEMP TABLE evil (a int)").sqlState in setOf("25006", "42501"))
        assertTrue(failure("SELECT lo_import('/etc/passwd')").sqlState in setOf("42501", "25006"), "large-object functions are refused by privilege / read-only mode")
    }

    @Test
    fun `row level security applies inside the restricted role`() {
        val a = newDistrict(); val b = newDistrict()
        seedEnrollments(a, 2); seedEnrollments(b, 2)
        val districts = executor.execute("SELECT district FROM analytics.enrollments_by_district_month", RlsContext(Role.DISTRICT_COORDINATOR, listOf(a.region), UUID.randomUUID(), null)).rows.map { it[0] }
        assertTrue(a.name in districts && b.name !in districts)
        // without any context nothing is visible (fail closed)
        assertEquals(0, executor.execute("SELECT * FROM analytics.enrollments_by_district_month", RlsContext(Role.FIELD_TECH, emptyList(), null, null)).rows.size)
    }

    @Test
    fun `social category counts need the permission`() {
        val sql = "SELECT category, workers FROM analytics.social_category_counts"
        val before = auditCount(sql, "rejected")
        val r = ask(adminCoordinator(), sql).expect(403).body()
        assertEquals("permission_required", r["code"].asText())
        assertEquals(before + 1, auditCount(sql, "rejected"))
        ask(adminToken(Role.STATE_ADMIN), sql).expect(200)
        ask(superToken(), sql).expect(200)
        assertNotNull(r["rule"])
    }
}
