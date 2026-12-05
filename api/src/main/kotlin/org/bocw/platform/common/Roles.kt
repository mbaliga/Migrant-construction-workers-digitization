package org.bocw.platform.common

/** The five API roles (JWT claim `role`) plus `system` for background work (login, jobs, ml-worker ingestion). */
enum class Role(val wire: String) {
    SUPER_ADMIN("super_admin"),
    STATE_ADMIN("state_admin"),
    DISTRICT_COORDINATOR("district_coordinator"),
    FIELD_TECH("field_tech"),
    WORKER("worker"),
    SYSTEM("system");

    companion object {
        fun fromWire(value: String): Role = entries.firstOrNull { it.wire == value }
            ?: throw IllegalArgumentException("unknown role")
    }
}

object Perms {
    const val VIEW_SOCIAL_CATEGORY = "view_social_category"
    const val VIEW_AADHAAR_REF = "view_aadhaar_ref"
    const val VIEW_PII = "view_pii"
    const val MANAGE_TECHS = "manage_techs"
    const val MANAGE_DEVICES = "manage_devices"
    const val VIEW_AUDIT = "view_audit"
    const val RUN_ANALYTICS = "run_analytics"
    const val EXPORT_DATA = "export_data"
}

/** Authenticated caller as placed in the Spring SecurityContext principal by the identity module. */
data class AuthenticatedPrincipal(
    val subject: java.util.UUID,
    val role: Role,
    val regionIds: List<java.util.UUID> = emptyList(),
    val perms: Set<String> = emptySet(),
    val deviceId: java.util.UUID? = null,
)
