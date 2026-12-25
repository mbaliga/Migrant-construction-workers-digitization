package org.bocw.platform.analytics

import java.sql.Date
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.crypto.CryptoException
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

data class RollupResult(val techDays: Int, val socialGroups: Int, val socialWorkers: Int, val socialExcluded: Int)

/**
 * The nightly analytics rollups. Both run in the dedicated service context `system` (RLS role `system`, actor id [ACTOR_ID]); the
 * HTTP caller's identity is never used.
 *
 *  - tech_daily_metrics: one upsert statement over shifts, shift events, capture bundles, enrollments, field values and claim follow-ups.
 *  - social_category_counts: decrypts `worker.social_category_enc` under each worker's own `social_category` key IN MEMORY, counts by
 *    (region, month, category) and replaces the table in one transaction. Nothing per worker is ever written; a crypto-shredded worker
 *    (key destroyed) cannot be decrypted and is excluded, as are erased (soft-deleted) workers.
 */
@Service
class AnalyticsRollupService(
    private val named: NamedParameterJdbcTemplate,
    private val jdbc: JdbcTemplate,
    private val tx: RlsTransactions,
    private val columns: EncryptedColumns,
    private val audit: AuditService,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        val ZONE: ZoneId = ZoneId.of("Asia/Kolkata")
        /** Fixed actor id of the rollup service context (not a person; appears as app.actor_id and in audit detail). */
        val ACTOR_ID: UUID = UUID.fromString("00000000-0000-7000-8000-00000000a9a1")
        val SERVICE_CONTEXT = RlsContext(org.bocw.platform.common.Role.SYSTEM, emptyList(), ACTOR_ID, null)
    }

    fun runAll(days: Int, social: Boolean = true): RollupResult {
        val today = LocalDate.now(clock.withZone(ZONE))
        val techDays = techDailyMetrics(today.minusDays((days - 1).toLong().coerceAtLeast(0)), today)
        val s = if (social) socialCategoryCounts() else Triple(0, 0, 0)
        audit.recordAs(AuditActor.SYSTEM, "analytics.rollup", "analytics", null, null, mapOf("tech_days" to techDays.toString(), "social_groups" to s.first.toString(), "days" to days.toString()))
        return RollupResult(techDays, s.first, s.second, s.third)
    }

    /** Recomputes tech_daily_metrics for India dates [from]..[to] (inclusive); idempotent upsert. Returns the number of (tech, day) rows written. */
    fun techDailyMetrics(from: LocalDate, to: LocalDate): Int = tx.run(SERVICE_CONTEXT) {
        named.update(
            """
            WITH r AS (SELECT :from::date AS d0, :to::date AS d1),
            shifts AS (
                SELECT s.tech_id, (s.check_in_at AT TIME ZONE 'Asia/Kolkata')::date AS day,
                       sum(extract(epoch FROM (CASE WHEN s.check_in_device_at IS NOT NULL AND s.check_out_device_at IS NOT NULL THEN s.check_out_device_at - s.check_in_device_at ELSE s.check_out_at - s.check_in_at END)) / 3600.0) AS hours  -- by the phone: events made without signal arrive together
                  FROM shift s, r
                 WHERE s.deleted_at IS NULL AND s.check_out_at IS NOT NULL AND s.check_out_at >= s.check_in_at
                   AND (s.check_in_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN r.d0 AND r.d1
                 GROUP BY 1, 2
            ), bundles AS (
                SELECT b.tech_id, (b.captured_at AT TIME ZONE 'Asia/Kolkata')::date AS day,
                       count(*) FILTER (WHERE b.sig_verified = false OR b.processing_status = 'failed') AS rejected
                  FROM capture_bundle b, r
                 WHERE b.deleted_at IS NULL AND (b.captured_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN r.d0 AND r.d1
                 GROUP BY 1, 2
            ), enr AS (
                SELECT b.tech_id, (b.captured_at AT TIME ZONE 'Asia/Kolkata')::date AS day, count(*) AS enrollments,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM (e.created_at - b.captured_at)) / 60.0) AS median_min
                  FROM enrollment e JOIN capture_bundle b ON b.id = e.capture_bundle_id, r
                 WHERE e.deleted_at IS NULL AND b.deleted_at IS NULL AND e.created_at >= b.captured_at
                   AND (b.captured_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN r.d0 AND r.d1
                 GROUP BY 1, 2
            ), fields AS (
                SELECT b.tech_id, (b.captured_at AT TIME ZONE 'Asia/Kolkata')::date AS day,
                       100.0 * count(DISTINCT (f.bundle_id, f.field_key)) FILTER (WHERE f.source = 'corrected')
                             / nullif(count(DISTINCT (f.bundle_id, f.field_key)), 0) AS corrected_pct
                  FROM field_value f JOIN capture_bundle b ON b.id = f.bundle_id, r
                 WHERE f.deleted_at IS NULL AND b.deleted_at IS NULL AND (b.captured_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN r.d0 AND r.d1
                 GROUP BY 1, 2
            ), followups AS (
                SELECT fu.by_user AS tech_id, (fu.at AT TIME ZONE 'Asia/Kolkata')::date AS day, count(*) AS followed_up
                  FROM claim_followup fu, r
                 WHERE fu.by_role = 'field_tech' AND fu.deleted_at IS NULL AND (fu.at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN r.d0 AND r.d1
                 GROUP BY 1, 2
            ), legs AS (
                SELECT se.tech_id, (se.device_at AT TIME ZONE 'Asia/Kolkata')::date AS day,
                       ST_Distance(ST_SetSRID(ST_MakePoint(se.lng, se.lat), 4326)::geography,
                                   lag(ST_SetSRID(ST_MakePoint(se.lng, se.lat), 4326)::geography)
                                       OVER (PARTITION BY se.tech_id, (se.device_at AT TIME ZONE 'Asia/Kolkata')::date ORDER BY se.device_at, se.id)) AS meters
                  FROM shift_event se, r
                 WHERE (se.device_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN r.d0 AND r.d1
            ), km AS (
                SELECT tech_id, day, sum(meters) / 1000.0 AS km FROM legs WHERE meters IS NOT NULL GROUP BY 1, 2
            ), keys AS (
                SELECT tech_id, day FROM shifts UNION SELECT tech_id, day FROM bundles UNION SELECT tech_id, day FROM enr
                UNION SELECT tech_id, day FROM fields UNION SELECT tech_id, day FROM followups UNION SELECT tech_id, day FROM km
            )
            INSERT INTO tech_daily_metrics (tech_id, day, region_id, hours_on_site, enrollments, median_capture_min, fields_corrected_pct,
                                            bundles_rejected, claims_followed_up, km_travelled)
            SELECT k.tech_id, k.day, ft.assigned_region_id,
                   round(sh.hours::numeric, 2), coalesce(en.enrollments, 0), round(en.median_min::numeric, 1), round(fi.corrected_pct::numeric, 1),
                   coalesce(bu.rejected, 0), coalesce(fu.followed_up, 0), round(km.km::numeric, 2)
              FROM keys k
              JOIN field_tech ft ON ft.id = k.tech_id
              LEFT JOIN shifts sh ON sh.tech_id = k.tech_id AND sh.day = k.day
              LEFT JOIN bundles bu ON bu.tech_id = k.tech_id AND bu.day = k.day
              LEFT JOIN enr en ON en.tech_id = k.tech_id AND en.day = k.day
              LEFT JOIN fields fi ON fi.tech_id = k.tech_id AND fi.day = k.day
              LEFT JOIN followups fu ON fu.tech_id = k.tech_id AND fu.day = k.day
              LEFT JOIN km ON km.tech_id = k.tech_id AND km.day = k.day
            ON CONFLICT (tech_id, day) DO UPDATE SET
                region_id = EXCLUDED.region_id, hours_on_site = EXCLUDED.hours_on_site, enrollments = EXCLUDED.enrollments,
                median_capture_min = EXCLUDED.median_capture_min, fields_corrected_pct = EXCLUDED.fields_corrected_pct,
                bundles_rejected = EXCLUDED.bundles_rejected, claims_followed_up = EXCLUDED.claims_followed_up, km_travelled = EXCLUDED.km_travelled,
                updated_at = now()
            """.trimIndent(),
            MapSqlParameterSource().addValue("from", Date.valueOf(from)).addValue("to", Date.valueOf(to)),
        )
    }

    private data class Group(val regionId: UUID, val district: String, val month: LocalDate, val category: String)

    /** Rebuilds analytics.social_category_counts. Returns (groups written, workers counted, workers excluded). */
    fun socialCategoryCounts(): Triple<Int, Int, Int> = tx.run(SERVICE_CONTEXT) {
        val counts = HashMap<Group, Int>()
        var excluded = 0
        jdbc.query({ c ->
            c.prepareStatement(
                """SELECT w.id, w.region_id, coalesce(r.district, r.state, 'unknown'),
                          date_trunc('month', (w.created_at AT TIME ZONE 'Asia/Kolkata'))::date, w.social_category_enc
                     FROM worker w JOIN region r ON r.id = w.region_id
                    WHERE w.deleted_at IS NULL AND w.social_category_enc IS NOT NULL""",
            ).also { it.fetchSize = 1000 }
        }) { rs ->
            val id = rs.getObject(1, UUID::class.java)
            val category = try {
                columns.forRow("worker", id, id).dec("social_category_enc", rs.getBytes(5))
            } catch (e: CryptoException) {
                null    // crypto-shredded (key destroyed) or unreadable: not counted
            }
            if (category.isNullOrBlank()) excluded++ else {
                val g = Group(rs.getObject(2, UUID::class.java), rs.getString(3), rs.getDate(4).toLocalDate(), category.trim().uppercase())
                counts.merge(g, 1, Int::plus)
            }
        }
        jdbc.update("DELETE FROM analytics.social_category_counts")
        val now = Timestamp.from(clock.instant())
        val rows = counts.entries.sortedWith(compareBy({ it.key.district }, { it.key.month }, { it.key.category }))
        named.batchUpdate(
            "INSERT INTO analytics.social_category_counts (region_id, district, month, category, workers, computed_at) VALUES (:r, :d, :m, :c, :n, :t)",
            rows.map { (g, n) ->
                MapSqlParameterSource().addValue("r", g.regionId).addValue("d", g.district).addValue("m", Date.valueOf(g.month)).addValue("c", g.category)
                    .addValue("n", n).addValue("t", now)
            }.toTypedArray(),
        )
        log.info("social category rollup groups={} workers={} excluded={}", counts.size, counts.values.sum(), excluded)
        Triple(counts.size, counts.values.sum(), excluded)
    }
}
