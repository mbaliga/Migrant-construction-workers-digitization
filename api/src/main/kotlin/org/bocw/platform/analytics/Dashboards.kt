package org.bocw.platform.analytics

import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.Role
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class DashboardTile(
    val id: String,
    val title: String,
    val columns: List<ResultColumn>,
    val rows: List<List<Any?>>,
    @field:JsonProperty("suppressed_groups") val suppressedGroups: Int,
    val truncated: Boolean,
)

data class DashboardResponse(
    val name: String,
    val tiles: List<DashboardTile>,
    @field:Schema(description = "Tiles left out because the caller lacks the permission they need (e.g. category totals need view_social_category)")
    @field:JsonProperty("omitted_tiles") val omittedTiles: List<String>,
    val caveats: List<String>,
    @field:JsonProperty("generated_at") val generatedAt: Instant,
)

/**
 * Canned admin dashboards (screen A1, field team, renewals): fixed SQL over the `analytics` views, run through EXACTLY the same pipeline as
 * `POST /v1/admin/ask` (SqlGuard, read-only restricted role, the caller's region RLS, small-cell suppression below 10) so a dashboard can never
 * show more than an ad-hoc question could. One `dashboard.read` audit row per call.
 */
@Service
class DashboardService(
    private val catalog: SemanticCatalog,
    private val executor: AskExecutor,
    private val audit: AuditService,
    private val props: AnalyticsProperties,
    private val clock: Clock,
) {
    private class Tile(val id: String, val title: String, val sql: String)

    private fun tiles(name: String, today: LocalDate, from: LocalDate, to: LocalDate): List<Tile> = when (name) {
        "overview" -> listOf(
            Tile("enrollments_by_district", "Enrollments by district and status",
                "SELECT district, sum(enrollments) AS enrollments, sum(captured) AS captured, sum(submitted) AS submitted, sum(approved) AS approved, " +
                    "sum(rejected) AS rejected, sum(lapsed) AS lapsed FROM enrollments_by_district_month GROUP BY district ORDER BY district"),
            Tile("funnel", "Welfare funnel: met to paid",
                "SELECT district, sum(met) AS met, sum(form_filled) AS form_filled, sum(submitted) AS submitted, sum(approved) AS approved, " +
                    "sum(claimed) AS claimed, sum(paid) AS paid FROM claims_funnel GROUP BY district ORDER BY district"),
            Tile("renewals_due", "Renewals due in 30 / 60 / 90 days", "SELECT bucket, sum(workers) AS workers FROM renewals_due GROUP BY bucket ORDER BY bucket"),
            Tile("claims_stuck", "Claims open for more than 30 days",
                "SELECT district, sum(stuck_claims) AS stuck_claims FROM claims_stuck_30d GROUP BY district ORDER BY district"),
            Tile("category_totals", "Registered workers by social category",
                "SELECT category, sum(workers) AS workers FROM social_category_counts GROUP BY category ORDER BY category"),
        )
        "field-team" -> {
            val from = today.minusDays(6)
            listOf(
                Tile("techs_last_7_days", "Field techs, last 7 days",
                    "SELECT tech_code, district, sum(hours_on_site) AS hours_on_site, sum(enrollments) AS enrollments, avg(fields_corrected_pct) AS fields_corrected_pct, " +
                        "sum(bundles_rejected) AS bundles_rejected, sum(claims_followed_up) AS claims_followed_up, sum(km_travelled) AS km_travelled " +
                        "FROM tech_daily_metrics WHERE day >= DATE '$from' GROUP BY tech_code, district ORDER BY tech_code"),
                Tile("team_by_day", "Team totals per day, last 7 days",
                    "SELECT day, sum(hours_on_site) AS hours_on_site, sum(enrollments) AS enrollments, sum(bundles_rejected) AS bundles_rejected " +
                        "FROM tech_daily_metrics WHERE day >= DATE '$from' GROUP BY day ORDER BY day"),
            )
        }
        "renewals" -> listOf(
            Tile("renewals_by_bucket", "Renewals due, all districts", "SELECT bucket, sum(workers) AS workers FROM renewals_due GROUP BY bucket ORDER BY bucket"),
            Tile("renewals_by_district", "Renewals due by district", "SELECT district, bucket, workers FROM renewals_due ORDER BY district, bucket"),
        )
        // the web dashboard: one row per day, so the page can draw a trend and compare a period with the one before it
        "activity" -> listOf(
            Tile("team_output_by_day", "What the team got done, per day",
                "SELECT day, sum(registered) AS registered, sum(forms) AS forms, sum(claims_filed) AS claims_filed, sum(claims_paid) AS claims_paid " +
                    "FROM team_output_by_day WHERE day >= DATE '$from' AND day <= DATE '$to' GROUP BY day ORDER BY day"),
            Tile("field_time_by_day", "Hours on site and follow-ups, per day",
                "SELECT day, sum(hours_on_site) AS hours_on_site, sum(claims_followed_up) AS claims_followed_up " +
                    "FROM tech_daily_metrics WHERE day >= DATE '$from' AND day <= DATE '$to' GROUP BY day ORDER BY day"),
        )
        // whole-area totals: summing the per-district tiles of `overview` would drop every district below the small-group limit
        "workers" -> listOf(
            Tile("origin_states", "Home states of registered workers",
                "SELECT origin_state, sum(workers) AS workers FROM origin_states GROUP BY origin_state ORDER BY origin_state"),
            Tile("funnel_total", "Welfare funnel: met to paid, all districts",
                "SELECT sum(met) AS met, sum(form_filled) AS form_filled, sum(submitted) AS submitted, sum(approved) AS approved, sum(claimed) AS claimed, sum(paid) AS paid FROM claims_funnel"),
            Tile("claims_stuck_total", "Claims open for more than 30 days, by scheme",
                "SELECT scheme_code, sum(stuck_claims) AS stuck_claims FROM claims_stuck_30d GROUP BY scheme_code ORDER BY scheme_code"),
        )
        else -> throw NotFoundException("Unknown dashboard", "dashboard_not_found")
    }

    /** [from]..[to], both included; default: the last 30 days. Longer than [MAX_DAYS] would not fit in one answer. */
    private fun range(from: LocalDate?, to: LocalDate?, today: LocalDate): Pair<LocalDate, LocalDate> {
        val end = to ?: today
        val start = from ?: end.minusDays(29)
        if (start > end || start < end.minusDays(MAX_DAYS - 1)) {
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to "from", "code" to "from.range"))))
        }
        return start to end
    }

    fun get(name: String, reason: String?, from: LocalDate? = null, to: LocalDate? = null): DashboardResponse {
        val actor = CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val today = LocalDate.ofInstant(clock.instant(), IST)
        val (start, end) = range(from, to, today)
        val tiles = tiles(name, today, start, end)
        val snapshot = catalog.snapshot()
        val out = mutableListOf<DashboardTile>()
        val omitted = mutableListOf<String>()
        var outcome = "error"
        try {
            for (t in tiles) {
                val guarded = SqlGuard.check(t.sql, snapshot, props.maxSqlLength)
                if (guarded.relations.mapNotNull { snapshot.relations[it]?.requiredPermission }.any { it !in actor.perms }) { omitted += t.id; continue }
                val raw = executor.execute(t.sql, RlsContext.of(actor), props.maxRows)
                val result = ResultSuppression.apply(raw, guarded.labelSemantics, props.minCell)
                out += DashboardTile(t.id, t.title, result.columns, result.rows, result.suppressedGroups, raw.truncated)
            }
            outcome = "ok"
        } finally {
            audit.record(
                "dashboard.read", "analytics", null, reason?.trim()?.takeIf { it.isNotEmpty() }?.take(500),
                mapOf(
                    "dashboard" to name, "outcome" to outcome, "role" to actor.role.wire, "tiles" to out.joinToString(",") { it.id },
                    "omitted" to omitted.joinToString(","), "suppressed_groups" to out.sumOf { it.suppressedGroups }.toString(),
                ),
            )
        }
        val caveats = buildList {
            add("Groups with fewer than ${props.minCell} are shown as \"<${props.minCell}\".")
            if (actor.role != Role.SUPER_ADMIN) add("Only data from your region(s) is included.")
            if (name == "field-team" || name == "activity" || "category_totals" in out.map { it.id }) add("Field-team metrics and category totals are rebuilt nightly: today's figures may be incomplete.")
            if (Perms.VIEW_SOCIAL_CATEGORY !in actor.perms && name == "overview") add("Category totals need the view_social_category permission.")
        }
        return DashboardResponse(name, out, omitted, caveats, clock.instant())
    }

    companion object {
        val NAMES = listOf("overview", "field-team", "renewals", "activity", "workers")
        const val MAX_DAYS = 800L
        private val IST: ZoneId = ZoneId.of("Asia/Kolkata")
    }
}

@RestController
@Tag(name = "Analytics")
@SecurityRequirement(name = "bearerAuth")
class DashboardController(private val dashboards: DashboardService) {
    @GetMapping("/v1/admin/dashboard/{name}")
    @Operation(
        summary = "Canned admin dashboard: overview | field-team | renewals | activity | workers",
        description = "Fixed queries over the de-identified analytics views, run through the same guard, read-only role, region row-level security and small-cell " +
            "suppression as POST /v1/admin/ask: counts below 10 come back as \"<10\". `overview`: enrollments by district and status, funnel met -> paid, renewals " +
            "due 30/60/90, claims stuck over 30 days, and category totals (only with `view_social_category`; otherwise listed in `omitted_tiles`). `field-team`: " +
            "per-tech and per-day metrics of the last 7 days (employee codes, never names). `renewals`: renewals due by bucket and district. `activity`: team totals per day " +
            "from `from` to `to` (both included, India dates, default the last 30 days, at most 800 days; days without work are left out). `workers`: home states, the funnel and stuck claims for the caller's whole area. Admin roles only. " +
            "404 `dashboard_not_found`. One `dashboard.read` audit row per call (optional `reason`).",
    )
    fun get(
        @Parameter(schema = Schema(allowableValues = ["overview", "field-team", "renewals", "activity", "workers"])) @PathVariable name: String,
        @RequestParam("reason", required = false) reason: String?,
        @Parameter(description = "First day, `activity` only") @RequestParam("from", required = false) from: LocalDate?,
        @Parameter(description = "Last day, `activity` only") @RequestParam("to", required = false) to: LocalDate?,
    ): DashboardResponse = dashboards.get(name, reason, from, to)
}
