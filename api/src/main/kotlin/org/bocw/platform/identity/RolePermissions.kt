package org.bocw.platform.identity

import org.bocw.platform.common.Perms
import org.bocw.platform.common.Role

/**
 * THE single place where roles map to permissions (JWT claim `perms`). Everything that grants or checks a permission
 * goes through here; `view_social_category` is deliberately limited to super_admin and state_admin (plus the worker
 * for their own record, which RLS enforces by row).
 */
object RolePermissions {
    private val SOCIAL_CATEGORY_ROLES = setOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.WORKER)

    private val BY_ROLE: Map<Role, Set<String>> = mapOf(
        Role.SUPER_ADMIN to setOf(
            Perms.VIEW_SOCIAL_CATEGORY, Perms.VIEW_AADHAAR_REF, Perms.VIEW_PII, Perms.MANAGE_TECHS, Perms.MANAGE_DEVICES,
            Perms.VIEW_AUDIT, Perms.RUN_ANALYTICS, Perms.EXPORT_DATA, Perms.EMULATE_TECH, Perms.OVERRIDE_WORKER, Perms.WORK_CASES, Perms.HIDE_WORKER, Perms.MANAGE_USERS,
        ),
        Role.STATE_ADMIN to setOf(
            Perms.VIEW_SOCIAL_CATEGORY, Perms.VIEW_PII, Perms.MANAGE_TECHS, Perms.MANAGE_DEVICES, Perms.RUN_ANALYTICS, Perms.EXPORT_DATA,
            Perms.EMULATE_TECH, Perms.OVERRIDE_WORKER, Perms.WORK_CASES, Perms.HIDE_WORKER,
        ),
        Role.DISTRICT_COORDINATOR to setOf(Perms.VIEW_PII, Perms.MANAGE_TECHS, Perms.MANAGE_DEVICES, Perms.EMULATE_TECH, Perms.WORK_CASES),
        Role.FIELD_TECH to setOf(Perms.VIEW_PII, Perms.WORK_CASES, Perms.HIDE_WORKER, Perms.CONFIRM_ERASE),
        Role.WORKER to setOf(Perms.VIEW_PII, Perms.VIEW_SOCIAL_CATEGORY),   // own record only (RLS)
        Role.SYSTEM to emptySet(),
    )

    fun forRole(role: Role): Set<String> = BY_ROLE.getValue(role)

    /** Role defaults plus per-user extras (admin_user.perms), never widening `view_social_category` beyond its roles. */
    fun effective(role: Role, extra: Collection<String> = emptyList()): Set<String> {
        val all = forRole(role) + extra
        return if (role in SOCIAL_CATEGORY_ROLES) all else all - Perms.VIEW_SOCIAL_CATEGORY
    }

    /**
     * What an admin may tick for a role of their own, by its base. Everything here is checked by the server on each call; what is left out
     * (people and roles, the last check before a deletion) stays with the built-in Admin.
     */
    val CHOICES: Map<Role, List<String>> = run {
        val office = listOf(
            Perms.VIEW_PII, Perms.WORK_CASES, Perms.OVERRIDE_WORKER, Perms.HIDE_WORKER, Perms.MANAGE_TECHS, Perms.EMULATE_TECH, Perms.EXPORT_DATA,
        )
        mapOf(
            Role.STATE_ADMIN to office + Perms.VIEW_SOCIAL_CATEGORY,
            Role.DISTRICT_COORDINATOR to office,
            Role.FIELD_TECH to listOf(Perms.WORK_CASES, Perms.HIDE_WORKER, Perms.CONFIRM_ERASE),
        )
    }

    /** The permissions of a role an admin made: what was ticked and may be ticked, plus what the base cannot do without. */
    fun custom(base: Role, ticked: Collection<String>): Set<String> {
        val c = ticked.filter { it in CHOICES[base].orEmpty() }.toMutableSet()
        if (base == Role.FIELD_TECH) c += Perms.VIEW_PII                       // they have the worker in front of them
        if (base == Role.STATE_ADMIN) c += Perms.RUN_ANALYTICS
        if (Perms.MANAGE_TECHS in c) c += Perms.MANAGE_DEVICES
        return c
    }

    val ADMIN_ROLES = setOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
}
