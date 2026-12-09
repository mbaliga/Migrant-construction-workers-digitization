package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import com.fasterxml.jackson.databind.node.ObjectNode
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.enrollment.PiiAccess
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PushOperation(
    @field:Schema(description = "Client generated UUIDv7: the idempotency key of the operation") val opId: String? = null,
    @field:Schema(description = "`patch` (default) changes an existing record; `create` adds one recorded offline", allowableValues = ["patch", "create"]) val op: String? = null,
    @field:Schema(description = "patch: worker | dependant | nominee | enrollment | claim. create: worker | dependant | nominee | enrollment | consent") val entity: String? = null,
    @field:Schema(description = "patch: the record to change. create: the id the tablet gave the new record (UUIDv7); the server keeps it") val entityId: UUID? = null,
    @field:Schema(description = "patch only: the `version` the client edited") val baseVersion: Int? = null,
    @field:Schema(description = "patch only: same shape as the PATCH body of the entity, without `version`. A nominee patch with a `nominees` array replaces all nominees (entity_id = worker id, base_version = nominee-set version).")
    val patch: ObjectNode? = null,
    @field:Schema(description = "create only: the worker the new dependant, nominee, enrollment or consent belongs to (may be a worker created earlier in the same batch)") val workerId: UUID? = null,
    @field:Schema(description = "create only: same body as the REST create of the entity (POST /v1/workers, .../dependants, .../nominees, .../enrollments, .../consents). " +
        "A worker may carry `capture_bundle_id` (marks the record as captured from a bundle).")
    val data: ObjectNode? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PushRequest(val operations: List<PushOperation> = emptyList())

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PushResult(
    val opId: String?, @field:Schema(allowableValues = ["applied", "conflict", "rejected", "duplicate"]) val status: String,
    val entity: String? = null, val entityId: UUID? = null,
    @field:Schema(description = "applied: the version after the write") val newVersion: Int? = null,
    @field:Schema(description = "conflict: the version on the server") val currentVersion: Int? = null,
    val conflictId: String? = null,
    @field:Schema(description = "rejected: machine readable reason") val code: String? = null,
    @field:Schema(description = "rejected: field + code pairs, never values") val errors: List<Map<String, String>>? = null,
    @field:Schema(description = "duplicate: the status the first delivery ended with (`pending` while it is still running)") val originalStatus: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PushResponse(val results: List<PushResult>)

/**
 * Batch flush of the offline write queue. Operations run in order, each in its own transactions, and one bad operation never
 * blocks the others. Idempotent on `op_id` (`sync_op`): the first delivery is recorded BEFORE it is applied and its result stored
 * after, so a retry (lost response, crash) answers `duplicate` with the original outcome and never applies twice.
 */
@Service
class SyncPushService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val patcher: EntityPatcher,
    private val creator: EntityCreator,
    private val conflicts: ConflictService,
    private val audit: AuditService,
    private val mapper: ObjectMapper,
) {
    fun push(req: PushRequest): PushResponse {
        val actor = CurrentActor.require(Role.FIELD_TECH).also { CurrentActor.requireNotEmulated() }
        if (req.operations.size > MAX_OPS) throw PiiAccess.validation("operations", "operations.too_many")
        val results = req.operations.map { process(actor.subject, actor.deviceId, it) }
        audit.record("sync.push", "sync", null, detail = results.groupingBy { it.status }.eachCount().mapKeys { "n_${it.key}" }.mapValues { it.value.toString() } + ("count" to results.size.toString()))
        return PushResponse(results)
    }

    private fun process(tech: UUID, device: UUID?, op: PushOperation): PushResult {
        val opId = op.opId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (opId == null || opId.version() != 7) return rejected(op, "invalid_op_id")
        val entity = op.entity
        when (op.op ?: "patch") {
            "patch" -> {}
            "create" -> return processCreate(tech, device, op, opId)
            else -> return rejected(op, "unknown_op")
        }
        if (entity == null || entity !in VersionedEntities.ALL) return rejected(op, "unknown_entity")
        val entityId = op.entityId ?: return rejected(op, "entity_id_required")
        val base = op.baseVersion?.takeIf { it >= 0 } ?: return rejected(op, "base_version_required")
        val patch = op.patch?.takeIf { it.size() > 0 } ?: return rejected(op, "patch_required")
        if (patch.has("version")) return rejected(op, "patch_must_not_hold_version")

        claim(tech, device, op, opId, entity, entityId)?.let { return it }

        // 2. apply through the same services (and the same version check) as the REST endpoints
        val nomineeSet = patcher.isNomineeSet(entity, patch)
        val result = try {
            conflicts.guard(entity, entityId, base, patch, opId, nomineeSet) { patcher.apply(entity, entityId, base, patch) }
            PushResult(op.opId, "applied", entity, entityId, newVersion = patcher.currentVersion(entity, entityId, patch))
        } catch (e: ConflictException) {
            if (e.code == "version_conflict") PushResult(op.opId, "conflict", entity, entityId, currentVersion = e.extra["current_version"] as? Int, conflictId = e.extra["conflict_id"] as? String)
            else PushResult(op.opId, "rejected", entity, entityId, code = e.code)
        } catch (e: ApiException) {
            rejectedBy(op, entity, entityId, e)
        }
        return store(opId, result)
    }

    /**
     * An offline create. Idempotent twice over: on `op_id` (a repeat answers `duplicate` with the first outcome) and on the entity id (a record
     * with that id that the tech can already see answers `duplicate` with its current version, e.g. after a lost response and a new op id).
     */
    private fun processCreate(tech: UUID, device: UUID?, op: PushOperation, opId: UUID): PushResult {
        val entity = op.entity
        if (entity == null || entity !in EntityCreator.CREATABLE) return rejected(op, "unknown_entity")
        val entityId = op.entityId ?: return rejected(op, "entity_id_required")
        if (entityId.version() != 7) return rejected(op, "invalid_entity_id")
        val data = op.data?.takeIf { it.size() > 0 } ?: return rejected(op, "data_required")
        if (data.has("version") || data.has("id")) return rejected(op, "data_must_not_hold_id_or_version")
        if (entity != "worker" && op.workerId == null) return rejected(op, "worker_id_required")
        claim(tech, device, op, opId, entity, entityId)?.let { return it }
        val result = try {
            val existing = creator.existing(entity, entityId)
            if (existing != null) PushResult(op.opId, "duplicate", entity, entityId, newVersion = existing, code = "entity_exists")
            else {
                val c = creator.create(entity, entityId, op.workerId, data)
                if (c.created) PushResult(op.opId, "applied", entity, c.id, newVersion = c.version)
                else PushResult(op.opId, "duplicate", entity, c.id, newVersion = c.version, code = "already_recorded")
            }
        } catch (e: ApiException) {
            rejectedBy(op, entity, entityId, e)
        }
        return store(opId, result)
    }

    private fun rejectedBy(op: PushOperation, entity: String, entityId: UUID, e: ApiException): PushResult {
        val errors = (e.extra["errors"] as? List<*>)?.mapNotNull { item ->
            (mapper.convertValue(item, Map::class.java))?.let { m -> mapOf("field" to m["field"].toString(), "code" to m["code"].toString()) }
        }
        return PushResult(op.opId, "rejected", entity, entityId, code = e.code, errors = errors)
    }

    /** Stores the outcome so a retry sees it. */
    private fun store(opId: UUID, result: PushResult): PushResult {
        tx.runAsCurrent {
            named.update("UPDATE sync_op SET status = :s, result = CAST(:r AS jsonb) WHERE op_id = :op", mapOf("s" to result.status, "r" to mapper.writeValueAsString(result), "op" to opId))
        }
        return result
    }

    /** Claims the op id (first delivery wins). Null = go ahead; otherwise the answer for a repeated or foreign op id. */
    private fun claim(tech: UUID, device: UUID?, op: PushOperation, opId: UUID, entity: String, entityId: UUID): PushResult? {
        val first = tx.runAsCurrent {
            named.update(
                "INSERT INTO sync_op (op_id, submitted_by, device_id, entity, entity_id, status) VALUES (:op, :by, :dev, :e, :eid, 'pending') ON CONFLICT (op_id) DO NOTHING",
                MapSqlParameterSource().addValue("op", opId).addValue("by", tech).addValue("dev", device).addValue("e", entity).addValue("eid", entityId),
            ) == 1
        }
        if (!first) {
            val prior = tx.runAsCurrent {
                // a first delivery that crashed before finishing (pending for over 5 minutes) is taken over
                val takeover = named.update("UPDATE sync_op SET updated_at = now() WHERE op_id = :op AND status = 'pending' AND updated_at < now() - interval '5 minutes'", mapOf("op" to opId)) == 1
                if (takeover) null else named.query("SELECT status, result::text FROM sync_op WHERE op_id = :op", mapOf("op" to opId)) { rs, _ -> rs.getString(1) to rs.getString(2) }.firstOrNull() ?: ("foreign" to null)
            }
            if (prior != null) {
                if (prior.first == "foreign") return PushResult(op.opId, "rejected", entity, entityId, code = "op_id_in_use")
                val stored = prior.second?.let { mapper.readValue(it, PushResult::class.java) }
                return PushResult(op.opId, "duplicate", entity, stored?.entityId ?: entityId, stored?.newVersion, stored?.currentVersion, stored?.conflictId, stored?.code, stored?.errors, originalStatus = prior.first)
            }
        }
        return null
    }

    private fun rejected(op: PushOperation, code: String) = PushResult(op.opId, "rejected", op.entity, op.entityId, code = code)

    companion object { const val MAX_OPS = 200 }
}
