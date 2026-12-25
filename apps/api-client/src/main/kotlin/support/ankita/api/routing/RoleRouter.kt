package support.ankita.api.routing

import support.ankita.api.model.MeResponse
import support.ankita.api.model.Profile
import java.time.Duration
import java.time.Instant

/** Which set of rooms the app shows after login. Decided only from `GET /v1/me/profile` (or `/v1/auth/me` as fallback). */
sealed interface RoomSet {
    data object WorkerRooms : RoomSet
    data class TechRooms(val capabilities: Set<String>) : RoomSet
    data class AdminRooms(val capabilities: Set<String>, val role: String) : RoomSet
    /** An admin viewing the app as a tech: tech rooms, read-only, with a banner and countdown. */
    data class EmulatedTechRooms(val techDisplay: String, val expiresAt: Instant) : RoomSet
    /** Signed in, but this app is not for this role (e.g. a worker opened the field app). */
    data class WrongApp(val uiMode: String) : RoomSet
}

enum class AppKind { WORKER, FIELD }

object Capabilities {
    const val EMULATE_TECH = "emulate_tech"
    const val INVITE_TECH = "invite_tech"
    const val OVERRIDE_WORKER = "override_worker"
    const val REVIEW_CONFLICTS = "review_conflicts"
    const val RUN_ANALYTICS = "run_analytics"
    const val MANAGE_DEVICES = "manage_devices"
    const val VIEW_PII = "view_pii"
    const val HIDE_WORKER = "hide_worker"
    const val CONFIRM_ERASE = "confirm_erase"
    const val MANAGE_CLAIMS = "manage_claims"

    /**
     * Fallback while `/v1/me/profile` is not deployed: derive capabilities from the JWT perms and role, mirroring the
     * server's RolePermissions. The server still enforces every call; this only decides which buttons show.
     */
    fun fromPerms(role: String, perms: Collection<String>): Set<String> {
        val c = HashSet<String>()
        if ("manage_techs" in perms) { c += INVITE_TECH; c += EMULATE_TECH }
        if ("manage_devices" in perms) c += MANAGE_DEVICES
        if ("run_analytics" in perms) c += RUN_ANALYTICS
        if ("view_pii" in perms) c += VIEW_PII
        if ("hide_worker" in perms) c += HIDE_WORKER
        if ("confirm_erase" in perms) c += CONFIRM_ERASE
        if ("work_cases" in perms) c += MANAGE_CLAIMS
        if (role == "super_admin" || role == "state_admin") { c += OVERRIDE_WORKER; c += REVIEW_CONFLICTS }
        if (role == "district_coordinator") c += REVIEW_CONFLICTS
        return c
    }
}

object RoleRouter {
    private val ADMIN_ROLES = setOf("super_admin", "state_admin", "district_coordinator")

    fun profileFromMe(me: MeResponse): Profile = Profile(
        uiMode = when (me.role) {
            "worker" -> "worker"
            "field_tech" -> "field_tech"
            in ADMIN_ROLES -> "admin"
            else -> "unknown"
        },
        role = me.role,
        sub = me.sub,
        regionIds = me.regionIds,
        perms = me.perms,
        capabilities = Capabilities.fromPerms(me.role, me.perms).sorted(),
    )

    fun route(app: AppKind, profile: Profile, now: Instant = Instant.now()): RoomSet {
        val caps = profile.capabilities.toSet()
        val emu = profile.emulation
        if (emu != null) {
            val expires = runCatching { Instant.parse(emu.expiresAt) }.getOrNull()
            if (app == AppKind.FIELD && expires != null && expires.isAfter(now)) {
                return RoomSet.EmulatedTechRooms(emu.techDisplay ?: emu.techId ?: "tech", expires)
            }
        }
        return when (app) {
            AppKind.WORKER -> if (profile.uiMode == "worker") RoomSet.WorkerRooms else RoomSet.WrongApp(profile.uiMode)
            AppKind.FIELD -> when (profile.uiMode) {
                "field_tech" -> RoomSet.TechRooms(caps)
                "admin" -> RoomSet.AdminRooms(caps, profile.role)
                else -> RoomSet.WrongApp(profile.uiMode)
            }
        }
    }

    /** Remaining emulation time for the banner countdown, never negative. */
    fun remaining(set: RoomSet.EmulatedTechRooms, now: Instant): Duration =
        Duration.between(now, set.expiresAt).let { if (it.isNegative) Duration.ZERO else it }

    /** "mm:ss" for the banner. */
    fun countdown(d: Duration): String = "%02d:%02d".format(d.toMinutes(), d.seconds % 60)
}
