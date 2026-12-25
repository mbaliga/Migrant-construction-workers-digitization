package org.bocw.platform.identity

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.crypto.FieldRef
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.shared.id.Uuid7
import org.bocw.shared.validation.Phone
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AccessRoleView(
    val id: UUID, val name: String,
    @field:Schema(allowableValues = ["super_admin", "state_admin", "district_coordinator", "field_tech"], description = "Decides which records are in reach and which app opens")
    val baseRole: String,
    val perms: List<String>, @field:Schema(description = "Cannot be changed or removed") val builtIn: Boolean, val people: Int, val version: Int,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AccessRoles(val roles: List<AccessRoleView>, @field:Schema(description = "What may be ticked for a new role, by its base") val choices: Map<String, List<String>>)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AccessRoleRequest(@field:Size(max = 60) val name: String? = null, val baseRole: String? = null, val perms: List<String>? = null, val version: Int? = null)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PersonView(
    val id: UUID, @field:Schema(allowableValues = ["field", "office"]) val kind: String, val name: String,
    @field:Schema(description = "Last four digits; null: signs in another way") val phone: String?, val roleId: UUID, val roleName: String, val baseRole: String,
    @field:Schema(description = "Empty for an admin: everywhere") val regionIds: List<UUID>, val active: Boolean,
    @field:Schema(allowableValues = ["set", "open", "closed"], description = "`open`: may make a PIN now. `closed`: the time ran out, open it again.") val pin: String?,
    val lastSeenAt: Instant?, val you: Boolean, val version: Int,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PersonRequest(
    @field:Size(max = 200) val name: String? = null, @field:Size(max = 20) val phone: String? = null, val roleId: UUID? = null,
    @field:Size(max = 60) val regionIds: List<UUID>? = null, val active: Boolean? = null, val version: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PersonCreate(
    @field:NotBlank @field:Size(max = 200) val name: String = "", @field:NotBlank @field:Size(max = 20) val phone: String = "", val roleId: UUID? = null,
    @field:Size(max = 60) @field:Schema(description = "Districts, or the state. A field tech has exactly one; an admin none.") val regionIds: List<UUID> = emptyList(),
)

/**
 * Who may sign in as staff and what they may do, for the built-in Admin only (`manage_users`). People in the field live in field_tech and
 * people in the office in admin_user; here they are one list. A role is a base (which records) and ticked permissions (what may be done).
 * Every change ends that person's sessions, so it holds within one access token (15 minutes) at the latest; a switched-off field tech's
 * phone stops at once.
 */
@Service
class AccessAdminService(
    private val jdbc: JdbcTemplate, private val rls: RlsTransactions, private val techs: TechAdminService, private val pins: StaffPins, private val tokens: TokenService,
    private val cipher: FieldCipher, private val blind: BlindIndex, private val audit: AuditService, private val clock: Clock,
) {
    private fun admin(): AuthenticatedPrincipal = CurrentActor.requirePerm(Perms.MANAGE_USERS).also { if (it.role != Role.SUPER_ADMIN || it.isEmulation) throw org.bocw.platform.common.ForbiddenException("Role not permitted") }

    private fun invalid(field: String, code: String) = ApiException(
        HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to field, "code" to code))),
    )

    // ------------------------------------------------------------------ roles

    private class RoleRow(val id: UUID, val name: String, val base: Role, val perms: Set<String>, val builtIn: Boolean, val version: Int)

    private val roleRow = org.springframework.jdbc.core.RowMapper { rs: ResultSet, _: Int ->
        val base = Role.fromWire(rs.getString(3)); val builtIn = rs.getBoolean(5)
        val ticked = (rs.getArray(4).array as Array<*>).map { it as String }
        RoleRow(rs.getObject(1, UUID::class.java), rs.getString(2), base, if (builtIn) RolePermissions.forRole(base) else RolePermissions.custom(base, ticked), builtIn, rs.getInt(6))
    }
    private val roleSelect = "SELECT id, name, base_role, perms, built_in, version FROM access_role WHERE deleted_at IS NULL"

    private fun roleRow(id: UUID): RoleRow = jdbc.query("$roleSelect AND id = ?", roleRow, id).firstOrNull() ?: throw NotFoundException("Role not found", "role_not_found")

    fun roles(): AccessRoles {
        admin()
        val used = people().filter { it.active }.groupingBy { it.roleId }.eachCount()
        return AccessRoles(
            jdbc.query("$roleSelect ORDER BY built_in DESC, id, lower(name)", roleRow).map { AccessRoleView(it.id, it.name, it.base.wire, it.perms.sorted(), it.builtIn, used[it.id] ?: 0, it.version) },
            RolePermissions.CHOICES.mapKeys { it.key.wire },
        )
    }

    private fun checkedPerms(base: Role, perms: List<String>): Array<String> {
        val allowed = RolePermissions.CHOICES.getValue(base)
        if (perms.any { it !in allowed }) throw invalid("perms", "perms.not_allowed")
        return perms.distinct().sorted().toTypedArray()
    }

    private fun <T> uniqueName(block: () -> T): T = try { block() } catch (e: DuplicateKeyException) { throw ConflictException("There is a role with this name already", "duplicate_name") }

    fun createRole(req: AccessRoleRequest): AccessRoleView {
        val a = admin()
        val name = req.name?.trim()?.takeIf { it.length in 2..60 } ?: throw invalid("name", "name.required")
        val base = RolePermissions.CHOICES.keys.firstOrNull { it.wire == req.baseRole } ?: throw invalid("base_role", "base_role.invalid")
        val perms = checkedPerms(base, req.perms.orEmpty())
        val id = UUID.fromString(Uuid7.generate())
        uniqueName { jdbc.update("INSERT INTO access_role (id, name, base_role, perms, created_by) VALUES (?, ?, ?, ?, ?)", id, name, base.wire, perms, a.subject) }
        audit.record("role.create", "access_role", id, detail = mapOf("base" to base.wire, "perms" to perms.joinToString(",")))
        return roles().roles.first { it.id == id }
    }

    fun updateRole(id: UUID, req: AccessRoleRequest): AccessRoleView {
        admin()
        val cur = roleRow(id)
        if (cur.builtIn) throw ConflictException("The built-in roles cannot be changed", "role_built_in")
        if (req.baseRole != null && req.baseRole != cur.base.wire) throw invalid("base_role", "base_role.fixed")
        val name = req.name?.trim()?.also { if (it.length !in 2..60) throw invalid("name", "name.required") } ?: cur.name
        val perms = req.perms?.let { checkedPerms(cur.base, it) }
        val n = uniqueName {
            jdbc.update(
                "UPDATE access_role SET name = ?, perms = coalesce(?, perms), version = version + 1 WHERE id = ? AND version = ? AND deleted_at IS NULL", name, perms, id, req.version ?: throw invalid("version", "version.required"),
            )
        }
        if (n != 1) throw ConflictException("Somebody else changed this role; read it again", "version_conflict", mapOf("current_version" to cur.version))
        audit.record("role.update", "access_role", id, detail = mapOf("perms" to (perms?.joinToString(",") ?: "unchanged")))
        if (perms != null) people().filter { it.roleId == id }.forEach { endSessions(it.kind, it.id, "role_changed") }
        return roles().roles.first { it.id == id }
    }

    fun deleteRole(id: UUID) {
        admin()
        val cur = roleRow(id)
        if (cur.builtIn) throw ConflictException("The built-in roles cannot be removed", "role_built_in")
        if (people().any { it.roleId == id }) throw ConflictException("Give the people with this role another one first", "role_in_use")
        jdbc.update("UPDATE access_role SET deleted_at = ?, deleted_reason = 'removed by an admin', version = version + 1 WHERE id = ?", ts(clock.instant()), id)
        audit.record("role.delete", "access_role", id)
    }

    // ------------------------------------------------------------------ people

    fun listPeople(): List<PersonView> { admin(); return people().also { audit.record("staff.list", "identity", null, detail = mapOf("count" to it.size.toString())) } }

    private fun people(): List<PersonView> {
        val me = CurrentActor.require().subject
        val roles = jdbc.query(roleSelect, roleRow).associateBy { it.id }
        val builtIn = roles.values.filter { it.builtIn }.associateBy { it.base }
        class Raw(val id: UUID, val kind: String, val name: String, val phone: ByteArray?, val bidx: ByteArray?, val role: UUID?, val base: Role, val regions: List<UUID>, val active: Boolean, val seen: Instant?, val version: Int)
        val rows = rls.run(RlsContext.system()) {
            jdbc.query(
                """SELECT t.id, 'field', t.full_name, t.phone_enc, t.phone_bidx, t.role_id, 'field_tech', ARRAY[t.assigned_region_id], t.status IN ('active', 'invited'),
                          (SELECT max(d.last_seen_at) FROM device d WHERE d.tech_id = t.id), t.version
                     FROM field_tech t WHERE t.deleted_at IS NULL AND t.status <> 'exited'
                   UNION ALL
                   SELECT a.id, 'office', coalesce(a.display_name, a.email, ''), a.phone_enc, a.phone_bidx, a.role_id, a.role, a.region_ids, a.status = 'active', a.last_login_at, a.version
                     FROM admin_user a WHERE a.deleted_at IS NULL""",
            ) { rs, _ ->
                Raw(
                    rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getBytes(4), rs.getBytes(5), rs.getObject(6, UUID::class.java), Role.fromWire(rs.getString(7)),
                    (rs.getArray(8).array as Array<*>).mapNotNull { it as UUID? }, rs.getBoolean(9), rs.getTimestamp(10)?.toInstant(), rs.getInt(11),
                )
            }
        }
        return rows.map { r ->
            val role = r.role?.let(roles::get) ?: builtIn.getValue(r.base)
            PersonView(
                r.id, r.kind, r.name, r.phone?.let { decPhone(r.kind, r.id, it).takeLast(4) }, role.id, role.name, role.base.wire, r.regions, r.active,
                r.bidx?.let { when (pins.state(it)) { StaffPins.State.READY -> "set"; StaffPins.State.OPEN -> "open"; StaffPins.State.CLOSED -> "closed" } }, r.seen, r.id == me, r.version,
            )
        }.sortedWith(compareBy({ !it.active }, { it.kind != "office" }, { it.name.lowercase() }))
    }

    private fun owner(kind: String, id: UUID) = if (kind == "field") KeyOwner.fieldTech(id) else KeyOwner.adminUser(id)
    private fun ref(kind: String, id: UUID) = FieldRef(if (kind == "field") "field_tech" else "admin_user", "phone_enc", id)
    private fun encPhone(kind: String, id: UUID, e164: String) = cipher.encryptString(owner(kind, id), KeyPurpose.STAFF_DATA, ref(kind, id), e164)
    private fun decPhone(kind: String, id: UUID, blob: ByteArray): String = cipher.decryptString(owner(kind, id), KeyPurpose.STAFF_DATA, ref(kind, id), blob)

    private fun find(kind: String, id: UUID) = people().firstOrNull { it.id == id && it.kind == kind } ?: throw NotFoundException("Person not found", "person_not_found")

    private fun checkedRegions(base: Role, regions: List<UUID>): List<UUID> {
        val r = regions.distinct()
        when (base) {
            Role.SUPER_ADMIN -> return emptyList()
            Role.FIELD_TECH -> if (r.size != 1) throw invalid("region_ids", "region_ids.one")
            else -> if (r.isEmpty()) throw invalid("region_ids", "region_ids.required")
        }
        val known = rls.run(RlsContext.system()) { jdbc.queryForObject("SELECT count(*) FROM region WHERE id = ANY (?) AND deleted_at IS NULL", Int::class.java, r.toTypedArray())!! }
        if (known != r.size) throw invalid("region_ids", "region.not_found")
        return r
    }

    private fun <T> uniquePhone(block: () -> T): T = try { block() } catch (e: DuplicateKeyException) { throw ConflictException("Somebody with this mobile number is here already", "duplicate_phone") }

    fun createPerson(req: PersonCreate): PersonView {
        val a = admin()
        val role = roleRow(req.roleId ?: throw invalid("role_id", "role_id.required"))
        val phone = Phone.normaliseE164(req.phone) ?: throw invalid("phone", "phone.format")
        val regions = checkedRegions(role.base, req.regionIds)
        val custom = role.id.takeUnless { role.builtIn }
        val kind = if (role.base == Role.FIELD_TECH) "field" else "office"
        val id: UUID
        if (kind == "field") {
            id = UUID.fromString(techs.create(TechCreateRequest(fullName = req.name, phone = phone, assignedRegionId = regions.single())).id)
            if (custom != null) rls.run(RlsContext.system()) { jdbc.update("UPDATE field_tech SET role_id = ? WHERE id = ?", custom, id) }
        } else {
            id = UUID.fromString(Uuid7.generate())
            uniquePhone {
                rls.run(RlsContext.system()) {
                    jdbc.update(
                        "INSERT INTO admin_user (id, display_name, role, role_id, region_ids, phone_enc, phone_bidx, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        id, req.name.trim(), role.base.wire, custom, regions.toTypedArray(), encPhone(kind, id, phone), blind.phone(phone), a.subject,
                    )
                }
            }
            pins.open(blind.phone(phone)!!, a.subject, replace = false)
        }
        audit.record("staff.create", kind, id, detail = mapOf("role" to role.id.toString(), "base" to role.base.wire, "regions" to regions.joinToString(",")))
        return find(kind, id)
    }

    fun updatePerson(kind: String, id: UUID, req: PersonRequest): PersonView {
        val a = admin()
        val cur = find(kind, id)
        val version = req.version ?: throw invalid("version", "version.required")
        val name = req.name?.trim()?.also { if (it.isEmpty()) throw invalid("name", "name.required") }
        val role = roleRow(req.roleId ?: cur.roleId)
        if ((role.base == Role.FIELD_TECH) != (kind == "field")) throw ConflictException("Field and office access are kept apart: switch this one off and add the person again", "other_kind")
        val phone = req.phone?.let { Phone.normaliseE164(it) ?: throw invalid("phone", "phone.format") }
        val regions = if (req.regionIds != null || req.roleId != null) checkedRegions(role.base, req.regionIds ?: cur.regionIds) else null
        val active = req.active ?: cur.active
        val custom = role.id.takeUnless { role.builtIn }
        if (cur.you && (role.id != cur.roleId || !active)) throw ConflictException("Another admin has to change your own access", "own_access")
        if (cur.baseRole == Role.SUPER_ADMIN.wire && cur.active && (role.base != Role.SUPER_ADMIN || !active) && people().count { it.active && it.baseRole == Role.SUPER_ADMIN.wire } < 2) {
            throw ConflictException("There has to be one admin", "last_admin")
        }
        val table = if (kind == "field") "field_tech" else "admin_user"
        val old = rls.run(RlsContext.system()) { jdbc.queryForObject("SELECT phone_bidx FROM $table WHERE id = ?", ByteArray::class.java, id) }
        val bidx = phone?.let { blind.phone(it)!! }
        val n = uniquePhone {
            rls.run(RlsContext.system()) {
                val changed = if (kind == "field") jdbc.update(
                    """UPDATE field_tech SET full_name = coalesce(?, full_name), role_id = ?, assigned_region_id = coalesce(?, assigned_region_id), phone_enc = coalesce(?, phone_enc),
                              phone_bidx = coalesce(?, phone_bidx), version = version + 1, updated_at = ?,
                              status = CASE WHEN ? AND status = 'on_leave' THEN CASE WHEN EXISTS (SELECT 1 FROM device d WHERE d.tech_id = field_tech.id) THEN 'active' ELSE 'invited' END
                                            WHEN NOT ? THEN 'on_leave' ELSE status END
                        WHERE id = ? AND version = ? AND deleted_at IS NULL AND status <> 'exited'""",
                    name, custom, regions?.single(), phone?.let { encPhone(kind, id, it) }, bidx, ts(clock.instant()), active, active, id, version,
                ) else jdbc.update(
                    """UPDATE admin_user SET display_name = coalesce(?, display_name), role = ?, role_id = ?, region_ids = coalesce(?, region_ids), phone_enc = coalesce(?, phone_enc),
                              phone_bidx = coalesce(?, phone_bidx), perms = CASE WHEN ? THEN perms ELSE '{}' END, status = ?, version = version + 1, updated_at = ?
                        WHERE id = ? AND version = ? AND deleted_at IS NULL""",
                    name, role.base.wire, custom, regions?.toTypedArray(), phone?.let { encPhone(kind, id, it) }, bidx, role.id == cur.roleId, if (active) "active" else "disabled", ts(clock.instant()), id, version,
                )
                // the check-in belongs to a site of the district they leave: left open, it would block every check-in in the new one
                if (changed == 1 && kind == "field" && regions != null && regions.toSet() != cur.regionIds.toSet()) endShift(jdbc, id, ts(clock.instant()))
                // a field tech who is switched off is stopped on every phone at once
                if (changed == 1 && kind == "field" && !active) jdbc.update("UPDATE device SET revoked_at = ?, version = version + 1 WHERE tech_id = ? AND revoked_at IS NULL", ts(clock.instant()), id)
                changed
            }
        }
        if (n != 1) throw ConflictException("Somebody else changed this person; read it again", "version_conflict", mapOf("current_version" to cur.version))
        if (bidx != null && !BlindIndex.equal(bidx, old)) { tidy(old); pins.open(bidx, a.subject, replace = false) }
        if (bidx != null || role.id != cur.roleId || active != cur.active || (regions != null && regions.toSet() != cur.regionIds.toSet())) endSessions(kind, id, "access_changed")
        audit.record(
            "staff.update", kind, id,
            detail = mapOf("role" to role.id.toString(), "active" to active.toString(), "regions" to (regions?.joinToString(",") ?: "unchanged"), "phone_changed" to (bidx != null).toString(), "name_changed" to (name != null).toString()),
        )
        return find(kind, id)
    }

    /** For a lost PIN, or when nobody made one in time. The old PIN and every open session of the number stop working. */
    fun openSetup(kind: String, id: UUID): PersonView {
        val a = admin()
        val cur = find(kind, id)
        if (!cur.active) throw ConflictException("Switch this person on first", "person_off")
        val bidx = rls.run(RlsContext.system()) { jdbc.queryForObject("SELECT phone_bidx FROM ${if (kind == "field") "field_tech" else "admin_user"} WHERE id = ?", ByteArray::class.java, id) }
            ?: throw invalid("phone", "phone.required")
        pins.open(bidx, a.subject, replace = true)
        both(kind, id).forEach { (k, i) -> endSessions(k, i, "pin_reset") }
        audit.record("staff.open_setup", kind, id)
        return find(kind, id)
    }

    /** The phone is lost or stolen: its key opens nothing any more. The number and the PIN stay; the next sign-in, on another phone, makes a new key. */
    fun lostPhone(kind: String, id: UUID): PersonView {
        admin()
        find(kind, id)
        both(kind, id).forEach { (k, i) ->
            if (k == "field") rls.run(RlsContext.system()) { jdbc.update("UPDATE device SET revoked_at = ?, version = version + 1 WHERE tech_id = ? AND revoked_at IS NULL", ts(clock.instant()), i) }
            endSessions(k, i, "phone_lost")
        }
        audit.record("staff.lost_phone", kind, id)
        return find(kind, id)
    }

    /** One number can be a field tech and somebody at the office: what happens to the phone or the PIN happens to both. */
    private fun both(kind: String, id: UUID): Set<Pair<String, UUID>> = rls.run(RlsContext.system()) {
        val table = if (kind == "field") "field_tech" else "admin_user"
        jdbc.query(
            """SELECT 'field', o.id FROM field_tech o JOIN $table me ON me.phone_bidx = o.phone_bidx WHERE me.id = ? AND o.deleted_at IS NULL
               UNION ALL SELECT 'office', o.id FROM admin_user o JOIN $table me ON me.phone_bidx = o.phone_bidx WHERE me.id = ? AND o.deleted_at IS NULL""",
            { rs, _ -> rs.getString(1) to rs.getObject(2, UUID::class.java) }, id, id,
        ).toSet() + (kind to id)
    }

    private fun tidy(bidx: ByteArray?) {
        if (bidx == null) return
        val used = rls.run(RlsContext.system()) {
            jdbc.queryForObject(
                """SELECT (SELECT count(*) FROM field_tech WHERE phone_bidx = ? AND deleted_at IS NULL AND status <> 'exited')
                        + (SELECT count(*) FROM admin_user WHERE phone_bidx = ? AND deleted_at IS NULL)""", Int::class.java, bidx, bidx,
            )!!
        }
        if (used == 0) pins.forget(bidx)
    }

    private fun endSessions(kind: String, id: UUID, why: String) { tokens.revokeForSubject(if (kind == "field") "field_tech" else "admin", id, why) }

    // ------------------------------------------------------------------ the first admin of a new server

    /** From the server's own command line only (`ankita admin`): an admin with this number, who then makes a PIN at the first sign-in. */
    fun addFirstAdmin(name: String, rawPhone: String): UUID {
        val phone = Phone.normaliseE164(rawPhone) ?: throw IllegalArgumentException("not an Indian mobile number")
        val bidx = blind.phone(phone)!!
        val id = UUID.fromString(Uuid7.generate())
        rls.run(RlsContext.system()) {
            jdbc.update("INSERT INTO admin_user (id, display_name, role, phone_enc, phone_bidx) VALUES (?, ?, 'super_admin', ?, ?)", id, name.trim(), encPhone("office", id, phone), bidx)
        }
        pins.open(bidx, null, replace = false)
        audit.recordAs(org.bocw.platform.audit.AuditActor.SYSTEM, "staff.create", "office", id, detail = mapOf("base" to "super_admin", "from" to "server"))
        return id
    }

    /** Sample staff on a test server: gives an existing sample person a number, and the shared sample PIN when there is one. */
    fun samplePhone(kind: String, id: UUID, rawPhone: String, pin: String) {
        val phone = Phone.normaliseE164(rawPhone) ?: return
        val bidx = blind.phone(phone)!!
        val table = if (kind == "field") "field_tech" else "admin_user"
        rls.run(RlsContext.system()) { jdbc.update("UPDATE $table SET phone_enc = ?, phone_bidx = ? WHERE id = ? AND phone_bidx IS NULL", encPhone(kind, id, phone), bidx, id) }
        if (pins.open(bidx, null, replace = false) != null && pin.isNotEmpty()) pins.make(bidx, pin)
    }
}

@RestController
@RequestMapping("/v1/admin/access")
@Tag(name = "People and roles", description = "For the Admin: who may sign in as staff, with which role and in which districts. One mobile number is one sign-in, in both apps and on the web.")
@SecurityRequirement(name = "bearerAuth")
class AccessAdminController(private val access: AccessAdminService) {
    @GetMapping("/roles")
    @Operation(summary = "Roles, and what may be ticked for a new one")
    fun roles(): AccessRoles = access.roles()

    @PostMapping("/roles")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Make a role", description = "`base_role`: state_admin, district_coordinator or field_tech. `perms`: from `choices` for that base (422 `perms.not_allowed`). 409 `duplicate_name`.")
    fun createRole(@Valid @RequestBody req: AccessRoleRequest): AccessRoleView = access.createRole(req)

    @PatchMapping("/roles/{id}")
    @Operation(summary = "Change a role's name or permissions", description = "`version` is required (409 `version_conflict`). 409 `role_built_in`. Ends the sessions of everybody with this role when the permissions change.")
    fun updateRole(@PathVariable id: UUID, @Valid @RequestBody req: AccessRoleRequest): AccessRoleView = access.updateRole(id, req)

    @DeleteMapping("/roles/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove a role that nobody has", description = "409 `role_in_use` or `role_built_in`.")
    fun deleteRole(@PathVariable id: UUID) = access.deleteRole(id)

    @GetMapping("/people")
    @Operation(summary = "Everybody with staff access", description = "Office and field in one list. Of a mobile only the last four digits.")
    fun people(): List<PersonView> = access.listPeople()

    @PostMapping("/people")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Give a mobile number access",
        description = "They sign in with the number, the code by SMS, and a PIN they make at the first sign-in within seven days. 409 `duplicate_phone`: this number has that kind of access already.",
    )
    fun createPerson(@Valid @RequestBody req: PersonCreate): PersonView = access.createPerson(req)

    @PatchMapping("/people/{kind}/{id}")
    @Operation(
        summary = "Change somebody's name, number, role or districts, or switch their access off or on",
        description = "`version` is required. 409 `own_access` (another admin has to), `last_admin`, `other_kind` (field and office access are separate entries).",
    )
    fun updatePerson(@PathVariable kind: String, @PathVariable id: UUID, @Valid @RequestBody req: PersonRequest): PersonView = access.updatePerson(kind, id, req)

    @PostMapping("/people/{kind}/{id}/setup")
    @Operation(summary = "Lost PIN: let this person make a new one within seven days")
    fun openSetup(@PathVariable kind: String, @PathVariable id: UUID): PersonView = access.openSetup(kind, id)

    @PostMapping("/people/{kind}/{id}/lost-phone")
    @Operation(summary = "Lost or stolen phone: sign it out and close the app on it", description = "Ends every session and takes the phone's signing key away. The number and the PIN stay. Forms that this phone had not sent are lost with it.")
    fun lostPhone(@PathVariable kind: String, @PathVariable id: UUID): PersonView = access.lostPhone(kind, id)
}
