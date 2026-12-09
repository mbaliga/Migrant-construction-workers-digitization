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
    val employmentType: String = "ngo_staff",
    val employeeCode: String? = null,
)

@Serializable data class TechInviteRequest(val channel: String = "sms")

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

@Serializable
data class EmulationStartResponse(
    val sessionId: String,
    val accessToken: String,
    val expiresAt: String,
    val techDisplay: String? = null,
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

/** One dashboard card (`GET /v1/admin/dashboard/{card}`): a de-identified table, groups under 10 already shown as "<10". */
@Serializable
data class DashboardCard(
    val card: String? = null,
    val columns: List<ResultColumn> = emptyList(),
    val rows: List<List<JsonElement>> = emptyList(),
    val suppressedGroups: Int = 0,
    val caveats: List<String> = emptyList(),
)

@Serializable data class ResultColumn(val name: String, val type: String, val semantic: String? = null)
