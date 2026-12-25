package support.ankita.api.model

import kotlinx.serialization.Serializable

/**
 * `GET /v1/me/profile` (plan §6.4). Shape follows the backend design note; every field but `ui_mode` and `role` is
 * optional so the client keeps working while the endpoint evolves.
 */
@Serializable
data class Profile(
    val uiMode: String,
    val role: String,
    val sub: String? = null,
    val subject: String? = null,
    val displayName: String? = null,
    val regionIds: List<String> = emptyList(),
    val regions: List<RegionRef> = emptyList(),
    val capabilities: List<String> = emptyList(),
    val perms: List<String> = emptyList(),
    val emulation: EmulationInfo? = null,
)

@Serializable data class RegionRef(val id: String, val district: String? = null, val state: String? = null)

/** Present while an admin views the app as a tech: read-only, short-lived, shown as a banner with a countdown. */
@Serializable
data class EmulationInfo(
    val sessionId: String? = null,
    val techId: String? = null,
    val techDisplay: String? = null,
    val expiresAt: String,
    val scope: String = "read",
)
