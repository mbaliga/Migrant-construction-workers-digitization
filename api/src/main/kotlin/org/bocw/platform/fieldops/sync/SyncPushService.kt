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
    @field:Schema(allowableValues = ["worker", "dependant", "nominee", "enrollment", "claim"]) val entity: String? = null,
    val entityId: UUID? = null,
    @field:Schema(description = "The `version` the client edited") val baseVersion: Int? = null,
    @field:Schema(description = "Same shape as the PATCH body of the entity, without `version`. A nominee patch with a `nominees` array replaces all nominees (entity_id = worker id, base_version = nominee-set version).")
    val patch: ObjectNode? = null,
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
        if (entity == null || entity !in VersionedEntities.ALL) return rejected(op, "unknown_entity")
        val entityId = op.entityId ?: return rejected(op, "entity_id_required")
        val base = op.baseVersion?.takeIf { it >= 0 } ?: return rejected(op, "base_version_required")
        val patch = op.patch?.takeIf { it.size() > 0 } ?: return rejected(op, "patch_required")
        if (patch.has("version")) return rejected(op, "patch_must_not_hold_version")

        // 1. claim the op id (first delivery wins); a repeat gets the stored outcome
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
                return PushResult(op.opId, "duplicate", entity, entityId, stored?.newVersion, stored?.currentVersion, stored?.conflictId, stored?.code, stored?.errors, originalStatus = prior.first)
            }
        }

        // 2. apply through the same services (and the same version check) as the REST endpoints
        val nomineeSet = patcher.isNomineeSet(entity, patch)
        val result = try {
            conflicts.guard(entity, entityId, base, patch, opId, nomineeSet) { patcher.apply(entity, entityId, base, patch) }
            PushResult(op.opId, "applied", entity, entityId, newVersion = patcher.currentVersion(entity, entityId, patch))
        } catch (e: ConflictException) {
            if (e.code == "version_conflict") PushResult(op.opId, "conflict", entity, entityId, currentVersion = e.extra["current_version"] as? Int, conflictId = e.extra["conflict_id"] as? String)
            else PushResult(op.opId, "rejected", entity, entityId, code = e.code)
        } catch (e: ApiException) {
            val errors = (e.extra["errors"] as? List<*>)?.mapNotNull { item ->
                (mapper.convertValue(item, Map::class.java))?.let { m -> mapOf("field" to m["field"].toString(), "code" to m["code"].toString()) }
            }
            PushResult(op.opId, "rejected", entity, entityId, code = e.code, errors = errors)
        }
        // 3. store the outcome so a retry sees it
        tx.runAsCurrent {
            named.update("UPDATE sync_op SET status = :s, result = CAST(:r AS jsonb) WHERE op_id = :op", mapOf("s" to result.status, "r" to mapper.writeValueAsString(result), "op" to opId))
        }
        return result
    }

    private fun rejected(op: PushOperation, code: String) = PushResult(op.opId, "rejected", op.entity, op.entityId, code = code)

    companion object { const val MAX_OPS = 200 }
}
