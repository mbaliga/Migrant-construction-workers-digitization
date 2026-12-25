package org.bocw.platform.identity

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.Impersonator
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RequestIdFilter
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EmulationStartRequest(
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED) val techId: UUID? = null,
    @field:Schema(description = "Why the admin needs to see the tech's view (10-500 characters). Stored and audited.", example = "Tech reports an empty worker list since Monday")
    val reason: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class EmulationSessionView(
    val id: String, val adminId: String, val adminRole: String, val techId: String, val techEmployeeCode: String?,
    val regionIds: List<String>, val reason: String, val scope: String,
    val startedAt: Instant, val expiresAt: Instant, val endedAt: Instant?, val endedReason: String?, val active: Boolean,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "A read-only access token for the tech's view. There is deliberately NO refresh token: when it expires, start a new session.")
data class EmulationStartResponse(
    val session: EmulationSessionView,
    val accessToken: String,
    val expiresIn: Long,
    val tokenType: String = "Bearer",
    val role: String = Role.FIELD_TECH.wire,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EmulationPage(val items: List<EmulationSessionView>, val limit: Int, val offset: Int, val hasMore: Boolean)

/**
 * Admin "view as field tech". A session is bound to one admin and one tech in the admin's regions and carries a reason. Its token
 * has `sub` = tech, `role` = field_tech, `act` = the admin, `emu_sid`, `scope` = read, no `device_id` (so nothing can be signed),
 * `region_ids` = tech regions ∩ admin regions, `perms` = tech perms ∩ admin perms, and lives at most 10 minutes without refresh.
 * Every request with it is re-checked against `emulation_session` (ended = dead at once) and limited to GET/HEAD on an allow-list.
 * Audit rows written during the session name the REAL admin with `detail.as_tech` and `detail.emulation_session`.
 */
@Service
class EmulationService(
    jdbc: JdbcTemplate,
    private val rls: RlsTransactions,
    private val regions: RegionService,
    private val jwt: JwtService,
    private val audit: AuditService,
    private val clock: Clock,
    props: AppProperties,
) {
    private val named = NamedParameterJdbcTemplate(jdbc)
    private val ttl: Duration = Duration.ofMinutes(props.emulation.tokenTtlMinutes.coerceIn(1, JwtService.MAX_EMULATION_TTL.toMinutes()))

    private fun admin(): AuthenticatedPrincipal = CurrentActor.requirePerm(Perms.EMULATE_TECH).also {
        if (it.role !in RolePermissions.ADMIN_ROLES || it.isEmulation) throw ForbiddenException("Role not permitted")
    }

    fun start(req: EmulationStartRequest): EmulationStartResponse {
        val admin = admin()
        val techId = req.techId ?: throw invalid("tech_id", "tech_id.required")
        val reason = req.reason?.trim().orEmpty()
        if (reason.length !in 10..500) throw invalid("reason", "reason.too_short")
        // Postgres keeps microseconds (and rounds): truncate so the stored expiry is exactly now + ttl, never a few ns more
        val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val sessionId = UUID.fromString(Uuid7.generate())
        val session = rls.runAs(admin) {
            class Tech(val region: UUID?, val status: String)
            // RLS already hides techs outside the admin's regions; the explicit check keeps the rule visible here
            val tech = named.query("SELECT assigned_region_id, status FROM field_tech WHERE id = :id AND deleted_at IS NULL", mapOf("id" to techId)) { rs, _ ->
                Tech(rs.getObject(1, UUID::class.java), rs.getString(2))
            }.firstOrNull()?.takeIf { it.region != null && (admin.role == Role.SUPER_ADMIN || it.region in admin.regionIds) }
                ?: throw NotFoundException("Field tech not found", "tech_not_found")
            if (tech.status != "active") throw ConflictException("Only active field techs can be viewed", "tech_not_active")
            val techRegions = regions.expand(listOf(tech.region!!))
            val visible = if (admin.role == Role.SUPER_ADMIN) techRegions else techRegions.filter { it in admin.regionIds }
            if (visible.isEmpty()) throw NotFoundException("Field tech not found", "tech_not_found")
            // one open session per admin: close an expired one, supersede a live one (its token dies with it)
            named.update(
                """UPDATE emulation_session SET ended_at = :now, ended_reason = CASE WHEN expires_at <= :now THEN 'expired' ELSE 'superseded' END, version = version + 1
                    WHERE admin_id = :admin AND ended_at IS NULL""",
                mapOf("now" to Timestamp.from(now), "admin" to admin.subject),
            )
            named.update(
                """INSERT INTO emulation_session (id, admin_id, admin_role, tech_id, region_id, region_ids, reason, scope, started_at, expires_at, request_id, created_by)
                   VALUES (:id, :admin, :role, :tech, :region, CAST(:regions AS uuid[]), :reason, 'read', :now, :exp, :rid, :admin)""",
                MapSqlParameterSource().addValue("id", sessionId).addValue("admin", admin.subject).addValue("role", admin.role.wire).addValue("tech", techId)
                    .addValue("region", tech.region).addValue("regions", visible.joinToString(",", "{", "}")).addValue("reason", reason)
                    .addValue("now", Timestamp.from(now)).addValue("exp", Timestamp.from(now.plus(ttl))).addValue("rid", RequestIdFilter.current()),
            )
            view(sessionId)!!
        }
        val principal = AuthenticatedPrincipal(
            subject = techId,
            role = Role.FIELD_TECH,
            regionIds = session.regionIds.map(UUID::fromString),
            perms = RolePermissions.effective(Role.FIELD_TECH).intersect(admin.perms),
            deviceId = null,
            impersonator = Impersonator(admin.subject, admin.role),
            emulationSessionId = sessionId,
        )
        val token = jwt.issueEmulation(principal, minOf(ttl, Duration.between(now, session.expiresAt)))
        audit.record("emulation.start", "emulation_session", sessionId, reason, mapOf("tech_id" to techId.toString(), "expires_at" to session.expiresAt.toString()))
        return EmulationStartResponse(session, token.token, Duration.between(clock.instant(), token.expiresAt).seconds.coerceAtLeast(0))
    }

    /** Ends a session: its token stops working on the next request. Only the admin who started it (or a super admin). Idempotent. */
    fun end(id: UUID): EmulationSessionView {
        val admin = admin()
        val ended = rls.runAs(admin) {
            val s = view(id) ?: throw NotFoundException("Emulation session not found", "emulation_session_not_found")
            if (s.adminId != admin.subject.toString() && admin.role != Role.SUPER_ADMIN) throw ForbiddenException("Only the admin who started the session can end it", "not_session_owner")
            named.update(
                "UPDATE emulation_session SET ended_at = :now, ended_reason = 'admin_ended', version = version + 1 WHERE id = :id AND ended_at IS NULL",
                mapOf("now" to Timestamp.from(clock.instant()), "id" to id),
            )
            view(id)!!
        }
        audit.record("emulation.end", "emulation_session", id, detail = mapOf("tech_id" to ended.techId))
        return ended
    }

    /** Session history: the caller's own sessions plus every session about a tech in their regions (super admin: all). */
    fun list(techId: UUID?, open: Boolean?, limit: Int, offset: Int): EmulationPage {
        admin()
        val rows = rls.runAsCurrent {
            named.query(
                """$SELECT WHERE (CAST(:tech AS uuid) IS NULL OR s.tech_id = :tech)
                     AND (CAST(:open AS boolean) IS NULL OR (CAST(:open AS boolean) = (s.ended_at IS NULL AND s.expires_at > :now)))
                   ORDER BY s.started_at DESC, s.id LIMIT :limit OFFSET :offset""",
                MapSqlParameterSource().addValue("tech", techId).addValue("open", open).addValue("now", Timestamp.from(clock.instant()))
                    .addValue("limit", limit + 1).addValue("offset", offset),
            ) { rs, _ -> row(rs) }
        }
        audit.record("emulation.list", "emulation_session", null, detail = mapOf("count" to minOf(rows.size, limit).toString()))
        return EmulationPage(rows.take(limit), limit, offset, rows.size > limit)
    }

    /** Must run inside an RLS transaction. */
    private fun view(id: UUID): EmulationSessionView? =
        named.query("$SELECT WHERE s.id = :id", mapOf("id" to id)) { rs, _ -> row(rs) }.firstOrNull()

    private fun row(rs: ResultSet): EmulationSessionView {
        val expires = rs.getTimestamp("expires_at").toInstant()
        val endedAt = rs.getTimestamp("ended_at")?.toInstant()
        return EmulationSessionView(
            rs.getObject("id", UUID::class.java).toString(), rs.getObject("admin_id", UUID::class.java).toString(), rs.getString("admin_role"),
            rs.getObject("tech_id", UUID::class.java).toString(), rs.getString("employee_code"),
            (rs.getArray("region_ids").array as Array<*>).map { it.toString() }, rs.getString("reason"), rs.getString("scope"),
            rs.getTimestamp("started_at").toInstant(), expires, endedAt, rs.getString("ended_reason"),
            active = endedAt == null && clock.instant().isBefore(expires),
        )
    }

    private fun invalid(field: String, code: String) = ApiException(
        HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to field, "code" to code))),
    )

    companion object {
        private const val SELECT = """SELECT s.id, s.admin_id, s.admin_role, s.tech_id, t.employee_code, s.region_ids, s.reason, s.scope,
                                             s.started_at, s.expires_at, s.ended_at, s.ended_reason
                                        FROM emulation_session s LEFT JOIN field_tech t ON t.id = s.tech_id"""
    }
}

@RestController
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Emulation", description = "Admins view the app as a field tech: read-only, short-lived, audited under the admin's own identity.")
class EmulationController(private val emulation: EmulationService) {

    @PostMapping("/v1/admin/emulation")
    @PreAuthorize("hasAuthority('PERM_emulate_tech')")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Start viewing as a field tech",
        description = "Needs `emulate_tech` (super_admin, state_admin, district_coordinator). The tech must be active and assigned inside the caller's regions " +
            "(404 `tech_not_found` otherwise; 409 `tech_not_active`). `reason` 10-500 characters (422 `reason.too_short`). Returns an access token of at most 10 minutes " +
            "and NO refresh token: `sub` = tech, `role` = field_tech, `act` = {sub, role} of the admin, `emu_sid`, `scope` = read, no `device_id`, " +
            "`region_ids` = those of the tech that the admin has too. With it only GET/HEAD on the tech app's read endpoints work; anything else is 403 `emulation_read_only`. " +
            "Responses carry `X-Emulation-Session`. Starting a new session ends the admin's previous one. Audit `emulation.start`; every audited read during the " +
            "session names the admin with `as_tech` and `emulation_session`.",
    )
    fun start(@RequestBody body: EmulationStartRequest): EmulationStartResponse = emulation.start(body)

    @PostMapping("/v1/admin/emulation/{id}/end")
    @PreAuthorize("hasAuthority('PERM_emulate_tech')")
    @Operation(
        summary = "End a view-as-tech session",
        description = "Call with the ADMIN token. The session's token stops working immediately (checked on every request, not cached). " +
            "Only the admin who started it or a super admin (403 `not_session_owner`). Idempotent. Audit `emulation.end`.",
    )
    fun end(@PathVariable id: UUID): EmulationSessionView = emulation.end(id)

    @GetMapping("/v1/admin/emulation")
    @PreAuthorize("hasAuthority('PERM_emulate_tech')")
    @Operation(
        summary = "View-as-tech session history",
        description = "The caller's sessions plus sessions about techs in their regions (super admin: all). Filters `tech_id`, `open` (true | false). " +
            "`limit` 1-200, `offset`, `has_more`. Audit `emulation.list`.",
    )
    fun list(
        @RequestParam("tech_id", required = false) techId: UUID?,
        @RequestParam("open", required = false) open: Boolean?,
        @RequestParam("limit", defaultValue = "50") limit: Int,
        @RequestParam("offset", defaultValue = "0") offset: Int,
    ): EmulationPage = emulation.list(techId, open, limit.coerceIn(1, 200), offset.coerceAtLeast(0))
}
