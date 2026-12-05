package org.bocw.platform.analytics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** The SQL guard alone (no database): the attack corpus and the accepted shapes. */
class SqlGuardTest {
    companion object {
        private fun rel(name: String, vararg cols: Pair<String, Semantic>, perm: String? = null) =
            CatalogRelation(name, "view", "d", perm, cols.map { CatalogColumn(it.first, "text", it.second, "d") })

        val catalog = SemanticSnapshot(
            listOf(
                rel("enrollments_by_district_month", "district" to Semantic.DIMENSION, "month" to Semantic.DIMENSION, "trade" to Semantic.DIMENSION,
                    "enrollments" to Semantic.COUNT, "approved" to Semantic.COUNT),
                rel("claims_funnel", "district" to Semantic.DIMENSION, "month" to Semantic.DIMENSION, "met" to Semantic.COUNT, "paid" to Semantic.COUNT,
                    "days_met_to_form" to Semantic.MEASURE),
                rel("tech_daily_metrics", "tech_code" to Semantic.DIMENSION, "day" to Semantic.DIMENSION, "hours_on_site" to Semantic.METRIC),
                rel("social_category_counts", "district" to Semantic.DIMENSION, "category" to Semantic.DIMENSION, "workers" to Semantic.COUNT, perm = "view_social_category"),
            ).associateBy { it.name },
        )

        fun check(sql: String) = SqlGuard.check(sql, catalog)

        @JvmStatic
        fun accepted() = listOf(
            "SELECT district, enrollments FROM analytics.enrollments_by_district_month",
            "select district, month, sum(enrollments) as total from enrollments_by_district_month group by district, month order by total desc limit 10",
            "SELECT * FROM analytics.claims_funnel WHERE district = 'Hyderabad' AND month >= DATE '2026-01-01'",
            "WITH t AS (SELECT district, sum(met) AS m FROM analytics.claims_funnel GROUP BY district) SELECT district, m FROM t ORDER BY m DESC",
            "SELECT district FROM analytics.claims_funnel UNION ALL SELECT district FROM analytics.enrollments_by_district_month",
            "SELECT \"district\", count(*) FROM \"analytics\".\"claims_funnel\" GROUP BY 1",
            "SELECT g FROM generate_series(1, 5000) AS g",
            "SELECT date_trunc('month', day) AS m, avg(hours_on_site) FROM analytics.tech_daily_metrics GROUP BY 1",
            "SELECT district, round(100.0 * paid / nullif(met, 0), 1) AS pct FROM analytics.claims_funnel",
            "SELECT district, percentile_cont(0.5) WITHIN GROUP (ORDER BY enrollments) FROM analytics.enrollments_by_district_month GROUP BY district",
            "SELECT district, CASE WHEN sum(met) > 100 THEN 'big' ELSE 'small' END AS size FROM analytics.claims_funnel GROUP BY district",
            "SELECT district, enrollments::numeric / 2 FROM analytics.enrollments_by_district_month",
            "SELECT a.district, a.enrollments, b.met FROM analytics.enrollments_by_district_month a JOIN analytics.claims_funnel b ON a.district = b.district AND a.month = b.month",
            "SELECT 1",
            "SELECT district FROM analytics.claims_funnel WHERE district IN (SELECT district FROM analytics.enrollments_by_district_month WHERE trade = 'mason')",
            "(SELECT district FROM analytics.claims_funnel LIMIT 5)",
            "SELECT district, rank() OVER (ORDER BY sum(met) DESC) FROM analytics.claims_funnel GROUP BY district",
            "SELECT extract(year FROM month) AS y, sum(met) FROM analytics.claims_funnel GROUP BY 1",
            "SELECT district FROM analytics.claims_funnel WHERE month >= now() - interval '90 days'",
        ).map { Arguments.of(it) }

        /** sql, expected rule */
        @JvmStatic
        fun attacks() = listOf(
            // stacked statements and comment tricks
            "SELECT 1; DROP TABLE worker" to "semicolon",
            "SELECT 1;" to "semicolon",
            "SELECT 1 -- comment" to "comment",
            "SELECT /* hi */ 1" to "comment",
            "SELECT 1 /*! DROP TABLE x */" to "comment",
            "SELECT 'a'; SELECT 'b'" to "semicolon",
            // DML / DDL / session control / copy / do / set / reset
            "INSERT INTO analytics.social_category_counts VALUES (1)" to "denied_word",
            "UPDATE worker SET status = 'x'" to "denied_word",
            "DELETE FROM worker" to "denied_word",
            "DROP TABLE worker" to "denied_word",
            "TRUNCATE worker" to "denied_word",
            "CREATE TABLE x (a int)" to "denied_word",
            "ALTER ROLE bocw_app SUPERUSER" to "denied_word",
            "GRANT ALL ON worker TO bocw_app" to "denied_word",
            "COPY worker TO '/tmp/x'" to "denied_word",
            "COPY (SELECT 1) TO PROGRAM 'id'" to "denied_word",
            "DO \$\$ BEGIN PERFORM 1; END \$\$" to "character",
            "SET ROLE bocw_app" to "denied_word",
            "RESET ROLE" to "denied_word",
            "SET search_path = public" to "denied_word",
            "SHOW ALL" to "denied_word",
            "PREPARE p AS SELECT 1" to "denied_word",
            "EXECUTE p" to "denied_word",
            "CALL pg_sleep(1)" to "denied_word",
            "VACUUM" to "denied_word",
            "LISTEN x" to "denied_word",
            "BEGIN" to "denied_word",
            "EXPLAIN ANALYZE DELETE FROM worker" to "denied_word",
            "EXPLAIN SELECT 1" to "denied_word",
            "VALUES (1)" to "not_select",
            "TABLE worker" to "denied_word",
            // DML smuggled into SELECT shapes
            "WITH d AS (DELETE FROM worker RETURNING id) SELECT * FROM d" to "denied_word",
            "WITH i AS (INSERT INTO job DEFAULT VALUES RETURNING id) SELECT 1" to "denied_word",
            "SELECT * INTO newtable FROM analytics.claims_funnel" to "denied_word",
            "SELECT * FROM analytics.claims_funnel FOR UPDATE" to "locking",
            "SELECT * FROM analytics.claims_funnel FOR SHARE" to "locking",
            "SELECT * FROM analytics.claims_funnel FOR NO KEY UPDATE" to "locking",
            "WITH RECURSIVE r AS (SELECT 1 UNION ALL SELECT 1 FROM r) SELECT * FROM r" to "denied_word",
            // functions
            "SELECT pg_sleep(10)" to "denied_word",
            "SELECT pg_read_file('/etc/passwd')" to "denied_word",
            "SELECT pg_ls_dir('.')" to "denied_word",
            "SELECT lo_import('/etc/passwd')" to "denied_word",
            "SELECT dblink('host=x', 'select 1')" to "denied_word",
            "SELECT dblink_exec('x', 'y')" to "denied_word",
            "SELECT set_config('app.role', 'super_admin', true)" to "denied_word",
            "SELECT current_setting('app.region_ids')" to "denied_word",
            "SELECT current_user" to "denied_word",
            "SELECT version()" to "denied_word",
            "SELECT query_to_xml('select * from worker', true, true, '')" to "function",
            "SELECT txid_current()" to "function",
            "SELECT nextval('x')" to "function",
            "SELECT random()" to "function",
            "SELECT analytics.my_function(1)" to "function",
            "SELECT public.some_fn(1)" to "schema",
            "SELECT array_agg(district) FROM analytics.claims_funnel" to "function",
            "SELECT string_agg(district, ',') FROM analytics.claims_funnel" to "function",
            "SELECT to_json(district) FROM analytics.claims_funnel" to "function",
            // schemas and relations
            "SELECT * FROM public.worker" to "schema",
            "SELECT * FROM \"public\".\"worker\"" to "schema",
            "SELECT * FROM PUBLIC.WORKER" to "schema",
            "SELECT * FROM worker" to "unknown_relation",
            "SELECT * FROM audit_log" to "unknown_relation",
            "SELECT * FROM analytics.worker" to "unknown_relation",
            "SELECT * FROM analytics.pg_class" to "denied_word",
            "SELECT * FROM pg_catalog.pg_class" to "denied_word",
            "SELECT * FROM pg_class" to "denied_word",
            "SELECT * FROM information_schema.tables" to "denied_word",
            "SELECT * FROM app.region_ids()" to "schema",
            "SELECT * FROM other_db.analytics.claims_funnel" to "schema",
            "SELECT * FROM analytics.claims_funnel, worker" to "unknown_relation",
            "SELECT * FROM analytics.claims_funnel a JOIN public.worker w ON true" to "schema",
            "SELECT (SELECT count(*) FROM worker)" to "unknown_relation",
            "SELECT * FROM analytics.claims_funnel WHERE district IN (SELECT full_name FROM worker)" to "unknown_relation",
            "SELECT * FROM analytics.claims_funnel WHERE EXISTS (SELECT 1 FROM public.worker)" to "schema",
            // quoting, unicode, casing and encoding tricks
            "SELECT * FROM \"Public\".\"worker\"" to "quoted_identifier",
            "SELECT * FROM \"pg_class\"" to "denied_word",
            "SELECT * FROM \"analytics\".\"claims funnel\"" to "quoted_identifier",
            "SELECT * FROM analytics.claims_funnel WHERE district = U&'\\0048'" to "operator",
            "SELECT E'\\x41'" to "string_prefix",
            "SELECT B'101'" to "string_prefix",
            "SELECT X'ff'" to "string_prefix",
            "SELECT \$\$a\$\$" to "character",
            "SELECT \$tag\$ x \$tag\$" to "character",
            "SELECT 1 ; SELECT 2" to "non_ascii",       // Greek question mark (looks like ;)
            "SELECT * FROM analytics.claims_funnel WHERE true" to "non_ascii",
            "SELECT * FROM analytics.claims_fınnel" to "non_ascii",
            "SELECT ；" to "non_ascii",
            "SELECT 1\u0000" to "control_character",
            "SeLeCt pG_sLeEp(1)" to "denied_word",
            "SELECT * FROM PG_CATALOG.PG_CLASS" to "denied_word",
            "SELECT 'a' || 'b' || chr(65)" to "function",
            "SELECT * FROM analytics.claims_funnel WHERE district = 'x' OR 1=1 --" to "comment",
            // operators
            "SELECT district ~ 'a' FROM analytics.claims_funnel" to "operator",
            "SELECT '{}'::json -> 'a'" to "operator",
            "SELECT 1 @> 2" to "character",
            "SELECT 1 # 2" to "character",
            "SELECT array[1,2]" to "character",
            "SELECT 'a'::regclass" to "denied_word",
            "SELECT 'a'::oid" to "denied_word",
            "SELECT 'x'::name" to "cast_type",
            "SELECT * FROM analytics.claims_funnel WHERE district = \$1" to "character",
            "SELECT * FROM analytics.claims_funnel WHERE district = ?" to "character",
            // statements that are not a SELECT
            "" to "empty",
            "   " to "empty",
            "SELECT" to "syntax",
            "SELECT * FROM" to "syntax",
            "SELECT ((((((((((((((((((((1))))))))))))))))))))" to "too_deep",
            // semantic layer rules
            "SELECT * FROM analytics.enrollments_by_district_month WHERE enrollments < 10" to "filter_on_count",
            "SELECT district FROM analytics.enrollments_by_district_month GROUP BY district HAVING sum(approved) > 5" to "filter_on_count",
            "WITH t AS (SELECT district, enrollments AS n FROM analytics.enrollments_by_district_month) SELECT * FROM t WHERE n = 3" to "filter_on_count",
            "SELECT * FROM (SELECT district, approved AS a FROM analytics.enrollments_by_district_month) s WHERE a > 2" to "filter_on_count",
            "SELECT a.district FROM analytics.enrollments_by_district_month a JOIN analytics.claims_funnel b ON a.enrollments = b.met" to "filter_on_count",
            "SELECT * FROM analytics.claims_funnel WHERE days_met_to_form > 3" to "filter_on_count",
        ).map { Arguments.of(it.first, it.second) }
    }

    @ParameterizedTest(name = "accepted: {0}")
    @MethodSource("accepted")
    fun `valid analytics queries pass`(sql: String) {
        check(sql)
    }

    @ParameterizedTest(name = "rejected: {0}")
    @MethodSource("attacks")
    fun `attack corpus is rejected with a stable rule`(sql: String, rule: String) {
        try {
            check(sql)
            fail<Unit>("accepted: $sql")
        } catch (e: SqlRejected) {
            assertEquals(rule, e.rule, "rule for: ${sql.take(80)} (message: ${e.message})")
            // rejection messages never echo literals from the query
            assertFalse(e.message!!.contains("super_admin") && !sql.contains("function"), e.message)
        }
    }

    @Test
    fun `an oversized query is rejected`() {
        val sql = "SELECT 1 " + "+ 1 ".repeat(3000)
        assertTrue(runCatching { check(sql) }.exceptionOrNull() is SqlRejected)
    }

    @Test
    fun `taint follows aliases to the output label`() {
        val g = check("WITH t AS (SELECT district, sum(enrollments) AS total FROM analytics.enrollments_by_district_month GROUP BY district) SELECT district, total AS n FROM t")
        assertTrue(Semantic.COUNT in g.labelSemantics["n"].orEmpty())
        assertTrue(Semantic.COUNT in g.labelSemantics["total"].orEmpty())
        val g2 = check("SELECT sum(met) FROM analytics.claims_funnel")
        assertTrue(Semantic.COUNT in g2.labelSemantics["sum"].orEmpty())
        val g3 = check("SELECT district FROM analytics.claims_funnel")
        assertFalse(Semantic.COUNT in g3.labelSemantics["district"].orEmpty())
    }

    @Test
    fun `relations used are reported for the permission check`() {
        assertEquals(setOf("social_category_counts"), check("SELECT category, workers FROM analytics.social_category_counts").relations)
        assertEquals(setOf("claims_funnel"), check("WITH x AS (SELECT * FROM claims_funnel) SELECT * FROM x").relations)
    }
}
