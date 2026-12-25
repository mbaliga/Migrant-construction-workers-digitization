package support.ankita.api.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** `GET /v1/admin/techs` item. No phone in lists (design note §3). */
@Serializable
data class TechItem(
    val id: String,
    val employeeCode: String,
    val fullName: String? = null,
    val assignedRegionId: String? = null,
    val status: String,
    val languages: List<String> = emptyList(),
    val activeDevices: Int? = null,
    val lastShiftAt: String? = null,
    val version: Int = 0,
)

@Serializable data class TechPage(val items: List<TechItem>, val limit: Int = 50, val offset: Int = 0, val hasMore: Boolean = false)

@Serializable
data class TechCreateRequest(
    val fullName: String,
    val phone: String,
    val assignedRegionId: String,
    val languages: List<String>,
    val employmentType: String? = null,
    val employeeCode: String? = null,
)

@Serializable data class TechInviteRequest(val channel: String)      // no default: one would not be sent (ApiJson.encodeDefaults)

@Serializable
data class TechInviteResponse(
    val inviteId: String? = null,
    val techId: String,
    val channel: String,
    val expiresAt: String,
    /** Only returned for `in_person` invites, to be read out to the tech; never logged. */
    val code: String? = null,
)

@Serializable data class EnrollmentCodeResponse(val code: String, val expiresAt: String, val techId: String)

@Serializable data class EmulationStartRequest(val techId: String, val reason: String)

/** The server's emulation session (`session` of `POST /v1/admin/emulation`). */
@Serializable
data class EmulationSessionView(
    val id: String,
    val adminId: String? = null,
    val techId: String? = null,
    val techEmployeeCode: String? = null,
    val regionIds: List<String> = emptyList(),
    val reason: String? = null,
    val scope: String = "read",
    val startedAt: String? = null,
    val expiresAt: String,
    val endedAt: String? = null,
    val endedReason: String? = null,
    val active: Boolean = true,
)

/** `POST /v1/admin/emulation`: a read-only, non-refreshable token for the tech's view. */
@Serializable
data class EmulationStartResponse(
    val session: EmulationSessionView,
    val accessToken: String,
    val expiresIn: Long,
    val tokenType: String = "Bearer",
    val role: String = "field_tech",
)

@Serializable
data class ConflictItem(
    val id: String,
    val entity: String,
    val entityId: String,
    val regionId: String? = null,
    val baseVersion: Int? = null,
    val serverVersion: Int? = null,
    val status: String,
    val submittedRole: String? = null,
    val techId: String? = null,
    val patchFields: List<String> = emptyList(),
    val resolution: String? = null,
    val createdAt: String,
)

@Serializable data class ConflictPage(val items: List<ConflictItem>, val limit: Int, val offset: Int, val hasMore: Boolean)

/** One tile of a dashboard: a de-identified table, groups under 10 already shown as "<10". */
@Serializable
data class DashboardTile(
    val id: String,
    val title: String,
    val columns: List<ResultColumn> = emptyList(),
    val rows: List<List<JsonElement>> = emptyList(),
    val suppressedGroups: Int = 0,
    val truncated: Boolean = false,
)

/** `GET /v1/admin/dashboard/{name}` (`overview`, `field-team`, `renewals`). */
@Serializable
data class DashboardResponse(
    val name: String,
    val tiles: List<DashboardTile>,
    val omittedTiles: List<String> = emptyList(),
    val caveats: List<String> = emptyList(),
    val generatedAt: String? = null,
)

@Serializable data class ResultColumn(val name: String, val type: String, val semantic: String? = null)
