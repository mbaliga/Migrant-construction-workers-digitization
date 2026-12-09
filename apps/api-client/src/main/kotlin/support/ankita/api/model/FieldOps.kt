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

/**
 * One `/v1/sync/push` operation. `patch` (default, [op] null) changes a record: [baseVersion] + [patch]. `create` adds a record made
 * offline: [entityId] is the client UUIDv7 the server keeps, [data] the REST create body, [workerId] the owner for child records.
 */
@Serializable
data class PushOperation(
    val opId: String,
    val entity: String,
    val entityId: String,
    val baseVersion: Int? = null,
    val patch: JsonObject? = null,
    val op: String? = null,
    val workerId: String? = null,
    val data: JsonObject? = null,
) {
    companion object {
        fun create(opId: String, entity: String, entityId: String, data: JsonObject, workerId: String? = null) =
            PushOperation(opId, entity, entityId, op = "create", workerId = workerId, data = data)
    }
}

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

/** `GET /v1/me/tech-summary` (plan §3 T2/T12): the tech's own week (Monday to today, India time), counts only. Mirrors the server DTO. */
@Serializable
data class TechSummary(
    val techId: String,
    val employeeCode: String? = null,
    val weekStart: String,
    val shiftsThisWeek: Int,
    val hoursOnSiteThisWeek: Double,
    val onShiftNow: Boolean = false,
    val workersRegisteredThisWeek: Int,
    val enrollmentsThisWeek: Int,
    val enrollmentsTotal: Int,
    /** Percent of captured fields corrected by hand this week; null when nothing was captured. */
    val correctionRatePct: Double? = null,
    val flaggedCheckIns: Int = 0,
    /** The server's wire name has no underscore before the digits. */
    @kotlinx.serialization.SerialName("renewals_due30d") val renewalsDue30d: Int = 0,
    val openConflicts: Int = 0,
)
