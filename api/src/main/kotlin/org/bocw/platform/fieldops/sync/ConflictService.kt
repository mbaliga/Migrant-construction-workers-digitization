package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.shared.id.Uuid7
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/** The five entities that take versioned writes (PATCH/PUT, push) and may therefore produce conflict reviews. */
object VersionedEntities {
    val ALL = setOf("worker", "dependant", "nominee", "enrollment", "claim")
    private val TABLE = ALL.associateWith { it }

    fun table(entity: String): String = TABLE[entity] ?: throw IllegalArgumentException("unknown entity")
}

/** Where an entity lives: its worker (key owner, region anchor) and the version stored now. */
data class Located(val workerId: UUID, val regionId: UUID, val version: Int)

/** `If-Match` / body `version` handling shared by every versioned write. */
object IfMatch {
    /** `"3"`, `W/"3"` or `3`. Throws 400 `invalid_if_match`. */
    fun parse(header: String): Int {
        val raw = header.trim().removePrefix("W/").trim().trim('"').trim()
        return raw.toIntOrNull()?.takeIf { it >= 0 } ?: throw BadRequestException("If-Match must hold the version number", "invalid_if_match")
    }

    /** The version of a write: the header, else the body field; both present but different is a 400. Null when neither is given. */
    fun resolve(header: String?, body: Int?): Int? {
        val h = header?.takeIf { it.isNotBlank() }?.let(::parse)
        if (h != null && body != null && h != body) throw BadRequestException("If-Match and the body version differ", "version_mismatch")
        return h ?: body
    }
}

/**
 * The single place that turns a stale-version write into a `conflict_review` row. Every versioned write path (REST PATCH/PUT of
 * worker, dependant, nominee, enrollment, claim; the batch push; the conflict resolver) goes through [guard]: the service
 * throws 409 `version_conflict` (the write rolled back, nothing is overwritten) and the proposed patch is kept for a human in a
 * SEPARATE transaction, encrypted under the worker's data key, before the 409 is returned with `conflict_id`.
 */
@Component
class ConflictService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val columns: EncryptedColumns,
    private val audit: AuditService,
    private val mapper: ObjectMapper,
) {
    /**
     * Runs [op]; on `version_conflict` records the review item and rethrows the 409 with `conflict_id`. A worker who changes their own record is on the
     * screen: they are told, look again and save again, so nothing of theirs waits for the office, where it could later undo what they saved.
     * When a save works, what the same person sent before for the same fields is settled by it.
     */
    fun <T> guard(entity: String, entityId: UUID, baseVersion: Int?, patch: JsonNode, opId: UUID? = null, nomineeSet: Boolean = false, op: () -> T): T {
        val started = java.time.Instant.now()
        try {
            return op().also { settle(entity, entityId, patch, started) }
        } catch (e: ConflictException) {
            if (e.code != "version_conflict") throw e
            val server = (e.extra["current_version"] as? Int) ?: locate(entity, entityId)?.version
            if (opId == null && CurrentActor.require().role == Role.WORKER) {
                throw ConflictException(e.message ?: "Version conflict", "version_conflict", e.extra + (if (server != null) mapOf("current_version" to server) else emptyMap()))
            }
            val id = record(entity, entityId, baseVersion, server, patch, opId, nomineeSet)
            val extra = e.extra + mapOf("conflict_id" to id.toString()) + (if (server != null) mapOf("current_version" to server) else emptyMap())
            throw ConflictException(e.message ?: "Version conflict", "version_conflict", extra)
        }
    }

    private fun fieldsOf(patch: JsonNode) = (patch as? ObjectNode)?.fieldNames()?.asSequence()?.filter { it != "version" }?.sorted()?.toList().orEmpty()

    private fun settle(entity: String, entityId: UUID, patch: JsonNode, before: java.time.Instant) {
        val actor = CurrentActor.require()
        tx.run(RlsContext.system()) {
            named.update(
                """UPDATE conflict_review SET status = 'resolved', resolution = 'superseded', resolved_by = :by, resolved_at = now(), version = version + 1
                    WHERE status = 'open' AND entity = :entity AND entity_id = :eid AND submitted_by = :by AND patch_fields <@ CAST(:fields AS text[]) AND created_at < :before""",
                MapSqlParameterSource().addValue("entity", entity).addValue("eid", entityId).addValue("by", actor.subject).addValue("fields", fieldsOf(patch).toTypedArray())
                    .addValue("before", java.sql.Timestamp.from(before)),
            )
        }
    }

    /** Entity row as visible to the caller (RLS). Null when it does not exist or is not visible. */
    fun locate(entity: String, id: UUID): Located? = tx.runAsCurrent { locateInTx(entity, id) }

    fun locateInTx(entity: String, id: UUID): Located? {
        val sql = if (entity == "worker") "SELECT id, region_id, version FROM worker WHERE id = :id"
        else "SELECT x.worker_id, w.region_id, x.version FROM ${VersionedEntities.table(entity)} x JOIN worker w ON w.id = x.worker_id WHERE x.id = :id"
        return named.query(sql, mapOf("id" to id)) { rs, _ -> Located(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getInt(3)) }.firstOrNull()
    }

    /** @return the id of the open conflict (an existing one for a repeated push of the same op). */
    fun record(entity: String, entityId: UUID, baseVersion: Int?, serverVersion: Int?, patch: JsonNode, opId: UUID?, nomineeSet: Boolean = false): UUID {
        val actor = CurrentActor.require()
        // a worker patching their own record cannot insert region rows themselves: the review item is written as the system
        val located = if (nomineeSet) locate("worker", entityId) else locate(entity, entityId)
        val id = UUID.fromString(Uuid7.generate())
        val fields = fieldsOf(patch)
        val enc = located?.let { l ->
            try {
                columns.forRow("conflict_review", id, l.workerId).enc("client_payload_enc", mapper.writeValueAsString(patch))
            } catch (e: CryptoException) { null }   // erased worker: the key is gone, nothing worth keeping
        }
        val params = MapSqlParameterSource().addValue("id", id).addValue("entity", entity).addValue("eid", entityId).addValue("region", located?.regionId)
            .addValue("tech", if (actor.role == Role.FIELD_TECH) actor.subject else null).addValue("device", actor.deviceId)
            .addValue("base", baseVersion).addValue("server", serverVersion).addValue("enc", enc).addValue("worker", located?.workerId)
            .addValue("by", actor.subject).addValue("role", actor.role.wire).addValue("fields", fields.toTypedArray()).addValue("op", opId)
        val existing = try {
            tx.run(RlsContext.system()) {
                if (opId != null) {
                    named.query("SELECT id FROM conflict_review WHERE op_id = :op AND submitted_by = :by", params) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
                        ?.let { return@run it }
                }
                named.update(
                    """INSERT INTO conflict_review (id, entity, entity_id, region_id, tech_id, device_id, base_version, server_version, client_payload_enc, status,
                              created_by, worker_id, submitted_by, submitted_role, patch_fields, op_id)
                       VALUES (:id, :entity, :eid, :region, :tech, :device, :base, :server, :enc, 'open', :by, :worker, :by, :role, :fields, :op)""", params,
                )
                null
            }
        } catch (e: DuplicateKeyException) { null }
        if (existing != null) return existing
        audit.record("conflict.create", "conflict_review", id, detail = mapOf("entity" to entity, "entity_id" to entityId.toString(), "fields" to fields.joinToString(",")))
        return id
    }

    /** Decrypts the proposed patch of a conflict row. */
    fun decryptPatch(id: UUID, workerId: UUID?, enc: ByteArray?): ObjectNode? {
        if (enc == null || workerId == null) return null
        val text = try { columns.forRow("conflict_review", id, workerId).dec("client_payload_enc", enc) } catch (e: CryptoException) { return null }
        return text?.let { mapper.readTree(it) as? ObjectNode }
    }

    fun encryptPatch(id: UUID, workerId: UUID, patch: JsonNode): ByteArray? =
        columns.forRow("conflict_review", id, workerId).enc("resolved_patch_enc", mapper.writeValueAsString(patch))

    companion object {
        fun notFound() = ApiException(HttpStatus.NOT_FOUND, "conflict_not_found", "Conflict not found")
    }
}
