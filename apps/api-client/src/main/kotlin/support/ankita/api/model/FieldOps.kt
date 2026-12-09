package support.ankita.api.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
data class ShiftDto(
    val id: String,
    val techId: String,
    val siteId: String? = null,
    val deviceId: String? = null,
    val status: String,
    val checkInAt: String,
    val checkOutAt: String? = null,
    val inGeofence: Boolean? = null,
    val outGeofence: Boolean? = null,
    val integrityFlags: List<String> = emptyList(),
)

@Serializable
data class ShiftEventResult(
    val kind: String,
    val receivedAt: String,
    val inGeofence: Boolean? = null,
    val integrityFlags: List<String> = emptyList(),
    val replayed: Boolean = false,
)

@Serializable data class ShiftEventResponse(val shift: ShiftDto, val event: ShiftEventResult)
@Serializable data class ShiftPage(val items: List<ShiftDto>, val limit: Int, val offset: Int, val hasMore: Boolean)

@Serializable
data class SyncChange(
    val entity: String,
    val id: String,
    val op: String,
    val version: Int? = null,
    val regionId: String? = null,
    val data: JsonObject? = null,
    val deletedAt: String? = null,
)

@Serializable
data class SyncPage(
    val changes: List<SyncChange>,
    val nextCursor: String,
    val hasMore: Boolean,
    val initial: Boolean,
    val serverTime: String,
)

@Serializable
data class PushOperation(
    val opId: String,
    val entity: String,
    val entityId: String,
    val baseVersion: Int,
    val patch: JsonObject,
)

@Serializable data class PushRequest(val operations: List<PushOperation>)

@Serializable
data class PushResult(
    val opId: String? = null,
    val status: String,
    val entity: String? = null,
    val entityId: String? = null,
    val newVersion: Int? = null,
    val currentVersion: Int? = null,
    val conflictId: String? = null,
    val code: String? = null,
    val errors: List<JsonElement>? = null,
    val originalStatus: String? = null,
)

@Serializable data class PushResponse(val results: List<PushResult>)

/** `GET /v1/me/tech-summary` (plan §3 T2/T12): the tech's own numbers. Optional fields; shape follows the design note. */
@Serializable
data class TechSummary(
    val enrollmentsToday: Int? = null,
    val enrollmentsWeek: Int? = null,
    val hoursWeek: Double? = null,
    val qualityScore: Double? = null,
    val renewalsNearSite: Int? = null,
    val queued: Int? = null,
)
