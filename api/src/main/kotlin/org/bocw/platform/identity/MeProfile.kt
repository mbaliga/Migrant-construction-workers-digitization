package org.bocw.platform.identity

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.sql.Timestamp
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class RegionView(val id: UUID, val district: String?, val state: String?)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EmulationBanner(val sessionId: UUID, val techEmployeeCode: String?, val expiresAt: Instant?, val adminRole: String)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class MeProfile(
    @field:Schema(allowableValues = ["admin", "field_tech", "worker"], description = "Which room set the app shows. An admin viewing as a tech gets `field_tech` (read-only).")
    val uiMode: String,
    val role: String,
    val subject: UUID,
    @field:Schema(description = "Never personal data for staff: a tech's employee code, an admin's configured display name; null for workers (read your record instead)")
    val displayName: String?,
    val regionIds: List<UUID>,
    @field:Schema(description = "The caller's regions (states and districts) with names; empty for a super admin (all regions)")
    val regions: List<RegionView>,
    @field:Schema(description = "True for a super admin: every region") val allRegions: Boolean,
    @field:Schema(description = "What the app may offer, derived from the role and permissions (see docs/api-overview.md)") val capabilities: List<String>,
    val perms: List<String>,
    val deviceId: UUID?,
    @field:Schema(description = "Set while an admin views the app as a tech: show the banner and count down to `expires_at`") val emulation: EmulationBanner?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "A field tech's own week (Monday to today, India time): counts and totals only, no personal data.")
data class TechSummary(
    val techId: UUID,
    val employeeCode: String?,
    val weekStart: LocalDate,
    val shiftsThisWeek: Int,
    @field:Schema(description = "Hours between check-in and check-out of completed shifts started this week") val hoursOnSiteThisWeek: Double,
    val onShiftNow: Boolean,
    @field:Schema(description = "Workers the tech registered this week") val workersRegisteredThisWeek: Int,
    @field:Schema(description = "Enrollments (Form XXVII) the tech captured this week") val enrollmentsThisWeek: Int,
    val enrollmentsTotal: Int,
    @field:Schema(description = "Percent of captured form fields corrected by hand this week (null: nothing captured)") val correctionRatePct: Double?,
    @field:Schema(description = "Check-ins this week with an integrity flag (clock skew, impossible travel, mock location, outside the geofence)") val flaggedCheckIns: Int,
    @field:Schema(description = "Workers in the tech's region(s) whose registration renewal falls due in the next 30 days") val renewalsDue30d: Int,
    @field:Schema(description = "The tech's offline edits waiting for an admin in conflict review") val openConflicts: Int,
)

/** `GET /v1/me/profile` (one app, the login decides the rooms) and `GET /v1/me/tech-summary` (the tech's Today/Me cards). */
@Service
class MeService(
    private val named: NamedParameterJdbcTemplate,
    private val rls: RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
) {
    fun profile(): MeProfile {
        val p = CurrentActor.require()
        val uiMode = when (p.role) {
            Role.FIELD_TECH -> "field_tech"
            Role.WORKER -> "worker"
            else -> "admin"
        }
        val (display, banner) = rls.run(RlsContext.system()) {
            val name = when (p.role) {
                Role.FIELD_TECH -> employeeCode(p.subject)
                Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR ->
                    named.query("SELECT display_name FROM admin_user WHERE id = :id", mapOf("id" to p.subject)) { rs, _ -> rs.getString(1) }.firstOrNull()
                else -> null
            }
            val emu = p.emulationSessionId?.let { sid ->
                named.query("SELECT expires_at FROM emulation_session WHERE id = :id", mapOf("id" to sid)) { rs, _ -> rs.getTimestamp(1).toInstant() }.firstOrNull()
                    .let { EmulationBanner(sid, employeeCode(p.subject), it, p.impersonator?.role?.wire ?: "") }
            }
            name to emu
        }
        val regions = if (p.regionIds.isEmpty()) emptyList() else rls.run(RlsContext.system()) {
            named.query("SELECT id, district, state FROM region WHERE id IN (:ids) ORDER BY state, district NULLS FIRST, id", mapOf("ids" to p.regionIds)) { rs, _ ->
                RegionView(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3))
            }
        }
        return MeProfile(
            uiMode, p.role.wire, p.subject, display, p.regionIds, regions, p.role == Role.SUPER_ADMIN,
            RolePermissions.capabilities(p), p.perms.sorted(), p.deviceId, banner,
        )
    }

    /**
     * Regions an admin can pick when assigning a tech or placing a new worker: every region for a super admin, otherwise the token's
     * (already expanded) regions. Names only, no counts.
     */
    fun regions(): List<RegionView> {
        val p = CurrentActor.require()
        if (p.role !in RolePermissions.ADMIN_ROLES) throw ForbiddenException("Admins only", "admin_only")
        if (p.role != Role.SUPER_ADMIN && p.regionIds.isEmpty()) return emptyList()
        return rls.run(RlsContext.system()) {
            val where = if (p.role == Role.SUPER_ADMIN) "" else " AND id IN (:ids)"
            named.query(
                "SELECT id, district, state FROM region WHERE deleted_at IS NULL$where ORDER BY state, district NULLS FIRST, id",
                MapSqlParameterSource("ids", p.regionIds),
            ) { rs, _ -> RegionView(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3)) }
        }
    }

    private fun employeeCode(techId: UUID): String? =
        named.query("SELECT employee_code FROM field_tech WHERE id = :id", mapOf("id" to techId)) { rs, _ -> rs.getString(1) }.firstOrNull()

    fun techSummary(): TechSummary {
        val p = CurrentActor.require()
        if (p.role != Role.FIELD_TECH) throw ForbiddenException("Only for field techs", "field_tech_only")
        val today = LocalDate.ofInstant(clock.instant(), IST)
        val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val from = Timestamp.from(weekStart.atStartOfDay(IST).toInstant())
        val params = MapSqlParameterSource().addValue("t", p.subject).addValue("from", from)
            .addValue("today", java.sql.Date.valueOf(today)).addValue("in30", java.sql.Date.valueOf(today.plusDays(30)))
        val summary = rls.runAsCurrent {
            fun int(sql: String) = named.queryForObject(sql, params, Int::class.java) ?: 0
            val shifts = int("SELECT count(*) FROM shift WHERE tech_id = :t AND check_in_at >= :from AND deleted_at IS NULL")
            val hours = named.queryForObject(
                """SELECT coalesce(sum(extract(epoch FROM (CASE WHEN check_out_device_at >= check_in_device_at THEN check_out_device_at - check_in_device_at ELSE check_out_at - check_in_at END))), 0) / 3600.0 FROM shift
                    WHERE tech_id = :t AND check_in_at >= :from AND check_out_at IS NOT NULL AND deleted_at IS NULL""", params, Double::class.java,
            ) ?: 0.0
            val onShift = int("SELECT count(*) FROM shift WHERE tech_id = :t AND check_out_at IS NULL AND check_in_at >= :from AND deleted_at IS NULL") > 0
            val registered = int("SELECT count(*) FROM worker WHERE created_by = :t AND created_at >= :from AND deleted_at IS NULL")
            val enrollWeek = int("SELECT count(*) FROM enrollment WHERE created_by = :t AND created_at >= :from AND deleted_at IS NULL")
            val enrollTotal = int("SELECT count(*) FROM enrollment WHERE created_by = :t AND deleted_at IS NULL")
            val fields = named.queryForMap(
                """SELECT count(*) FILTER (WHERE fv.source = 'corrected') AS corrected, count(*) AS total
                     FROM field_value fv JOIN capture_bundle b ON b.id = fv.bundle_id
                    WHERE b.tech_id = :t AND b.captured_at >= :from AND fv.deleted_at IS NULL""", params,
            )
            val total = (fields["total"] as Number).toInt()
            val corrected = (fields["corrected"] as Number).toInt()
            val flagged = int(
                """SELECT count(*) FROM shift WHERE tech_id = :t AND check_in_at >= :from AND deleted_at IS NULL
                     AND (coalesce(cardinality(integrity_flags), 0) > 0 OR in_geofence = false)""",
            )
            val renewals = int(
                """SELECT count(DISTINCT e.worker_id) FROM enrollment e JOIN worker w ON w.id = e.worker_id
                    WHERE e.status = 'approved' AND e.deleted_at IS NULL AND w.deleted_at IS NULL AND ${org.bocw.platform.enrollment.RENEWAL_OPEN} AND e.renewal_due_on BETWEEN :today AND :in30""",
            )
            val conflicts = int("SELECT count(*) FROM conflict_review WHERE tech_id = :t AND status = 'open'")
            TechSummary(
                p.subject, null, weekStart, shifts, Math.round(hours * 100) / 100.0, onShift, registered, enrollWeek, enrollTotal,
                if (total == 0) null else Math.round(corrected * 1000.0 / total) / 10.0, flagged, renewals, conflicts,
            )
        }
        val code = rls.run(RlsContext.system()) { employeeCode(p.subject) }
        audit.record("tech_summary.read", "field_tech", p.subject)
        return summary.copy(employeeCode = code)
    }

    companion object {
        val IST: ZoneId = ZoneId.of("Asia/Kolkata")
    }
}

@RestController
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Me", description = "The caller's own profile and summaries: what the app should show after login.")
class MeController(private val me: MeService) {
    @GetMapping("/v1/me/profile")
    @Operation(
        summary = "Who am I and which rooms does the app show",
        description = "`ui_mode` (`admin` | `field_tech` | `worker`) decides the room set; `capabilities` (from the role and permissions, never a raw role check in the app) decides " +
            "which actions to offer: e.g. `emulate_tech`, `invite_tech`, `manage_devices`, `override_worker`, `review_conflicts`, `run_analytics`, `view_dashboard`, `export_data`, " +
            "`view_pii`, `view_social_category`, `view_audit`, `capture`, `check_in`, `sync`, `read_only`. `display_name` is never personal data for staff (a tech's employee code). " +
            "`regions` names the caller's states and districts. While an admin views as a tech, `ui_mode` is `field_tech`, `capabilities` holds `read_only` and `emulation` " +
            "carries `{session_id, tech_employee_code, expires_at}` for the banner.",
    )
    fun profile(): MeProfile = me.profile()

    @GetMapping("/v1/me/regions")
    @Operation(
        summary = "Regions the calling admin can choose from",
        description = "For pickers (assign a tech, place a new worker): every state and district for a super admin, otherwise the admin's own regions with their districts. " +
            "Admins only (403 `admin_only`).",
    )
    fun regions(): List<RegionView> = me.regions()

    @GetMapping("/v1/me/tech-summary")
    @Operation(
        summary = "A field tech's own week: shifts, hours, enrollments, data quality, flags, renewals due nearby",
        description = "Field techs only (403 `field_tech_only`); also readable while an admin views as that tech. Counts only, never personal data. Week = Monday to today, India time. " +
            "`renewals_due30d` counts workers in the tech's region(s) whose renewal falls due within 30 days. Audit `tech_summary.read`.",
    )
    fun techSummary(): TechSummary = me.techSummary()
}

/** Capability names the apps switch on (`GET /v1/me/profile`). Kept next to the role table so both change together. */
fun RolePermissions.capabilities(p: AuthenticatedPrincipal): List<String> {
    val c = sortedSetOf<String>()
    val perms = p.perms
    if (Perms.EMULATE_TECH in perms) c += "emulate_tech"
    if (Perms.MANAGE_TECHS in perms) { c += "manage_techs"; c += "invite_tech" }
    if (Perms.MANAGE_DEVICES in perms) c += "manage_devices"
    if (Perms.OVERRIDE_WORKER in perms) c += "override_worker"
    if (Perms.RUN_ANALYTICS in perms) { c += "run_analytics"; c += "ask_data" }
    if (Perms.EXPORT_DATA in perms) c += "export_data"
    if (Perms.VIEW_PII in perms) c += "view_pii"
    if (Perms.VIEW_SOCIAL_CATEGORY in perms) c += "view_social_category"
    if (Perms.VIEW_AADHAAR_REF in perms) c += "view_aadhaar_ref"
    if (Perms.VIEW_AUDIT in perms) c += "view_audit"
    if (Perms.HIDE_WORKER in perms) c += "hide_worker"
    if (Perms.CONFIRM_ERASE in perms) c += "confirm_erase"
    if (Perms.MANAGE_USERS in perms) { c += "manage_users"; c += "erase_worker" }
    when (p.role) {
        Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR -> {
            c += "view_dashboard"; c += "view_workers"
            if (Perms.WORK_CASES in perms) { c += "review_conflicts"; c += "manage_claims" }
        }
        Role.FIELD_TECH -> {
            c += "view_workers"; c += "sync"
            if (!p.isEmulation && p.deviceId != null) { c += "capture"; c += "check_in"; c += "enroll_worker"; if (Perms.WORK_CASES in perms) c += "manage_claims" }
        }
        Role.WORKER -> { c += "my_schemes"; c += "my_claims"; c += "my_record" }
        Role.SYSTEM -> {}
    }
    if (p.isEmulation) {
        c.retainAll(setOf("view_workers", "sync"))
        c += "read_only"
    }
    return c.toList()
}
