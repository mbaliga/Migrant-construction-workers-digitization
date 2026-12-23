package org.bocw.platform.identity

import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.crypto.BlindIndex
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun ts(i: Instant): Timestamp = Timestamp.from(i)

/** Region id expansion: a region plus all its descendants (state admin -> its districts), as RLS expects. */
@Component
class RegionService(private val jdbc: JdbcTemplate) {
    fun expand(ids: Collection<UUID>): List<UUID> {
        if (ids.isEmpty()) return emptyList()
        return jdbc.query(
            """WITH RECURSIVE r(id) AS (
                   SELECT id FROM region WHERE id = ANY (?) AND deleted_at IS NULL
                   UNION
                   SELECT c.id FROM region c JOIN r ON c.parent_id = r.id WHERE c.deleted_at IS NULL)
               SELECT id FROM r ORDER BY id""",
            { rs, _ -> rs.getObject(1, UUID::class.java) },
            ids.toTypedArray(),
        )
    }
}

/**
 * Looks up login subjects. Worker, field_tech, device and admin_user rows are behind RLS, so these lookups run under the `system`
 * context. They are called at login, on refresh and from the JWT filter, never inside a caller's own transaction.
 */
@Component
class SubjectLookup(
    private val jdbc: JdbcTemplate,
    private val rls: RlsTransactions,
    private val blind: BlindIndex,
    private val regions: RegionService,
    private val clock: java.time.Clock,
) {
    /** Workers on a (normalised) phone via phone_bidx: none for unknown or deceased/deleted workers, several when they share it (V85). */
    fun workersByPhone(e164: String): List<UUID> {
        val bidx = blind.phone(e164) ?: return emptyList()
        return rls.run(RlsContext.system()) {
            jdbc.query(
                "SELECT id FROM worker WHERE phone_bidx = ? AND deleted_at IS NULL AND status <> 'deceased'",
                { rs, _ -> rs.getObject(1, UUID::class.java) }, bidx,
            )
        }
    }

    private fun workerActive(id: UUID): Boolean = rls.run(RlsContext.system()) {
        jdbc.queryForObject("SELECT count(*) FROM worker WHERE id = ? AND deleted_at IS NULL AND status <> 'deceased'", Int::class.java, id)!! > 0
    }

    /**
     * Rebuilds the principal for a subject from current DB state (used at login and on every refresh, so region/permission
     * changes, disabled admins, exited techs and revoked devices take effect within one access-token lifetime).
     */
    fun load(kind: String, id: UUID, deviceId: UUID?): AuthenticatedPrincipal? = when (kind) {
        "worker" -> if (workerActive(id)) AuthenticatedPrincipal(id, Role.WORKER, emptyList(), RolePermissions.effective(Role.WORKER)) else null
        "field_tech" -> rls.run(RlsContext.system()) { loadTech(id, deviceId) }
        "admin" -> rls.run(RlsContext.system()) { loadAdmin(id) }
        else -> null
    }

    /** A mobile that an admin has given access: the field record, the office record, or both of one person. */
    class Staff(val techId: UUID?, val adminId: UUID?)

    /** Under its blind index; null for a number without staff access (or whose access is switched off). */
    fun staffOnPhone(bidx: ByteArray): Staff? = rls.run(RlsContext.system()) {
        fun one(sql: String) = jdbc.query(sql, { rs, _ -> rs.getObject(1, UUID::class.java) }, bidx).firstOrNull()
        val tech = one("SELECT id FROM field_tech WHERE phone_bidx = ? AND deleted_at IS NULL AND status IN ('active', 'invited')")
        val admin = one("SELECT id FROM admin_user WHERE phone_bidx = ? AND deleted_at IS NULL AND status = 'active'")
        if (tech == null && admin == null) null else Staff(tech, admin)
    }

    private class Assigned(val base: String, val perms: List<String>)

    /** The role an admin made for this person; null for a built-in one. */
    private fun assigned(roleId: UUID?): Assigned? = roleId?.let {
        jdbc.query("SELECT base_role, perms FROM access_role WHERE id = ? AND NOT built_in", { rs, _ -> Assigned(rs.getString(1), (rs.getArray(2).array as Array<*>).map { p -> p as String }) }, it).firstOrNull()
    }

    private fun loadTech(id: UUID, deviceId: UUID?): AuthenticatedPrincipal? {
        deviceId ?: return null
        val ok = jdbc.queryForObject(
            """SELECT count(*) FROM device d JOIN field_tech t ON t.id = d.tech_id
               WHERE d.id = ? AND d.tech_id = ? AND d.revoked_at IS NULL AND d.deleted_at IS NULL
                 AND t.status = 'active' AND t.deleted_at IS NULL""",
            Int::class.java, deviceId, id,
        )!!
        if (ok == 0) return null
        val (region, roleId) = jdbc.query(
            "SELECT assigned_region_id, role_id FROM field_tech WHERE id = ?", { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }, id,
        ).first()
        val perms = assigned(roleId)?.let { RolePermissions.custom(Role.FIELD_TECH, it.perms) } ?: RolePermissions.effective(Role.FIELD_TECH)
        return AuthenticatedPrincipal(id, Role.FIELD_TECH, regions.expand(listOfNotNull(region)), perms, deviceId)
    }

    private fun loadAdmin(id: UUID): AuthenticatedPrincipal? {
        class Row(val role: String, val regions: List<UUID>, val perms: List<String>, val roleId: UUID?)
        val row = jdbc.query(
            "SELECT role, region_ids, perms, role_id FROM admin_user WHERE id = ? AND status = 'active' AND deleted_at IS NULL",
            { rs, _ ->
                Row(
                    rs.getString(1),
                    (rs.getArray(2).array as Array<*>).map { it as UUID },
                    (rs.getArray(3).array as Array<*>).map { it as String }, rs.getObject(4, UUID::class.java),
                )
            }, id,
        ).firstOrNull() ?: return null
        val role = Role.fromWire(row.role)
        val regionIds = if (role == Role.SUPER_ADMIN) emptyList() else regions.expand(row.regions)
        val perms = assigned(row.roleId)?.let { RolePermissions.custom(role, it.perms) } ?: RolePermissions.effective(role, row.perms)
        return AuthenticatedPrincipal(id, role, regionIds, perms)
    }

    fun deviceActive(deviceId: UUID): Boolean = rls.run(RlsContext.system()) {
        jdbc.queryForObject(
            "SELECT count(*) FROM device WHERE id = ? AND revoked_at IS NULL AND deleted_at IS NULL", Int::class.java, deviceId,
        )!! > 0
    }

    /**
     * True while emulation session [sessionId] of [adminId] over [techId] is open and unexpired, the admin is still active and the
     * tech has not exited. Read from the database on EVERY request (never from the token cache) so ending a session kills its token at once.
     */
    fun emulationActive(sessionId: UUID, adminId: UUID, techId: UUID): Boolean = rls.run(RlsContext.system()) {
        jdbc.queryForObject(
            """SELECT count(*) FROM emulation_session s
                 JOIN admin_user a ON a.id = s.admin_id AND a.status = 'active' AND a.deleted_at IS NULL
                 JOIN field_tech t ON t.id = s.tech_id AND t.status <> 'exited' AND t.deleted_at IS NULL
                WHERE s.id = ? AND s.admin_id = ? AND s.tech_id = ? AND s.ended_at IS NULL AND s.expires_at > ?""",
            Int::class.java, sessionId, adminId, techId, ts(clock.instant()),
        )!! > 0
    }
}
