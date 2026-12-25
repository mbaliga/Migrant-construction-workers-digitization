package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import com.fasterxml.jackson.databind.node.ObjectNode
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.common.WriteDelegation
import org.bocw.platform.enrollment.PiiAccess
import org.bocw.platform.enrollment.PiiLevel
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ConflictItem(
    val id: UUID, val entity: String, val entityId: UUID, val regionId: UUID?, val baseVersion: Int?, val serverVersion: Int?, val status: String,
    val submittedBy: UUID?, val submittedRole: String?, val techId: UUID?, val deviceId: UUID?, val patchFields: List<String>,
    val resolution: String?, val resolvedBy: UUID?, val resolvedAt: Instant?, val createdAt: Instant,
    val workerId: UUID? = null,
    @field:Schema(description = "Initials of the worker whose record it is") val workerName: String? = null, val workerDistrict: String? = null,
    @field:Schema(description = "Employee code of the field tech who sent it") val techCode: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ConflictPage(val items: List<ConflictItem>, val limit: Int, val offset: Int, val hasMore: Boolean)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ConflictDetail(
    val conflict: ConflictItem, val currentVersion: Int?,
    @field:Schema(description = "The rejected client patch; null unless the caller passes `reason` and holds `view_pii` (it can hold personal data)") val proposedPatch: JsonNode?,
    val masked: Boolean,
    @field:Schema(description = "What the record says now in the same fields; null under the same conditions as the patch. A bank account shows its last digits only, here and in the patch") val currentValues: JsonNode? = null,
    @field:Schema(description = "true: the record was changed again after this item was made, and `apply_client` is refused (409 `changed_since`)") val changedSince: Boolean = false,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ResolveRequest(
    @field:Schema(allowableValues = ["keep_server", "apply_client", "merge"]) val resolution: String? = null,
    @field:Schema(description = "Required for `merge`: the patch to apply on top of the current server state") val mergedPatch: ObjectNode? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ResolveResponse(val conflict: ConflictItem, val appliedVersion: Int?)

@Service
class ConflictAdminService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val conflicts: ConflictService,
    private val patcher: EntityPatcher,
    private val audit: AuditService,
    private val columns: org.bocw.platform.crypto.EncryptedColumns,
    private val clock: Clock,
) {
    private val select = """SELECT id, entity, entity_id, region_id, base_version, server_version, status, submitted_by, submitted_role, tech_id, device_id, patch_fields,
        resolution, resolved_by, resolved_at, created_at, worker_id, client_payload_enc,
        (SELECT w.full_name_enc FROM worker w WHERE w.id = conflict_review.worker_id AND w.deleted_at IS NULL), (SELECT w.present_district FROM worker w WHERE w.id = conflict_review.worker_id),
        (SELECT t.employee_code FROM field_tech t WHERE t.id = conflict_review.tech_id) FROM conflict_review"""

    private class Row(val item: ConflictItem, val workerId: UUID?, val enc: ByteArray?)

    private fun row(rs: java.sql.ResultSet) = Row(
        ConflictItem(
            rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3, UUID::class.java), rs.getObject(4, UUID::class.java), rs.getInt(5).takeUnless { rs.wasNull() },
            rs.getInt(6).takeUnless { rs.wasNull() }, rs.getString(7), rs.getObject(8, UUID::class.java), rs.getString(9), rs.getObject(10, UUID::class.java),
            rs.getObject(11, UUID::class.java), (rs.getArray(12).array as Array<*>).map { it.toString() }, rs.getString(13), rs.getObject(14, UUID::class.java),
            rs.getTimestamp(15)?.toInstant(), rs.getTimestamp(16).toInstant(),
            rs.getObject(17, UUID::class.java), nameOf(rs.getObject(17, UUID::class.java), rs.getBytes(19)), rs.getString(20), rs.getString(21),
        ),
        rs.getObject(17, UUID::class.java), rs.getBytes(18),
    )

    private fun nameOf(worker: UUID?, enc: ByteArray?): String? = if (worker == null || enc == null) null else try {
        columns.forRow("worker", worker, worker).dec("full_name_enc", enc)?.let(org.bocw.platform.enrollment.Masking::name)
    } catch (e: org.bocw.platform.crypto.CryptoException) { null }

    /** Everywhere else in a record a bank account shows its last digits only. */
    private fun shorten(n: JsonNode?): JsonNode? {
        when (n) {
            is ObjectNode -> {
                n.get("bank_account")?.takeIf { it.isTextual }?.let { n.put("bank_account", org.bocw.platform.enrollment.Masking.tail(it.asText())) }
                n.forEach { shorten(it) }
            }
            is com.fasterxml.jackson.databind.node.ArrayNode -> n.forEach { shorten(it) }
            else -> Unit
        }
        return n
    }

    fun list(status: String?, entity: String?, limit: Int, offset: Int): ConflictPage {
        val actor = CurrentActor.require(*ADMINS)
        if (status != null && status !in setOf("open", "resolved")) throw PiiAccess.validation("status", "status.invalid")
        if (entity != null && entity !in VersionedEntities.ALL) throw PiiAccess.validation("entity", "entity.invalid")
        val rows = tx.runAsCurrent {
            named.query(
                "$select WHERE (CAST(:st AS text) IS NULL OR status = :st) AND (CAST(:en AS text) IS NULL OR entity = :en) ORDER BY created_at DESC, id LIMIT :lim OFFSET :off",
                MapSqlParameterSource().addValue("st", status).addValue("en", entity).addValue("lim", limit + 1).addValue("off", offset),
            ) { rs, _ -> row(rs) }
        }
        audit.record("conflict.list", "conflict_review", null, detail = mapOf("count" to rows.take(limit).size.toString(), "role" to actor.role.wire))
        return ConflictPage(rows.take(limit).map { it.item }, limit, offset, rows.size > limit)
    }

    fun get(id: UUID, reason: String?): ConflictDetail {
        val actor = CurrentActor.require(*ADMINS)
        val level = PiiAccess.level(actor, reason)
        val (r, current) = tx.runAsCurrent {
            val r = named.query("$select WHERE id = :id", mapOf("id" to id)) { rs, _ -> row(rs) }.firstOrNull() ?: throw ConflictService.notFound()
            r to patcher.currentVersion(r.item.entity, r.item.entityId, conflicts.decryptPatch(id, r.workerId, r.enc) ?: com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode())
        }
        val patch = if (level == PiiLevel.FULL) conflicts.decryptPatch(id, r.workerId, r.enc) else null
        val now = patch?.let { p -> patcher.now(r.item.entity, r.item.entityId, p, reason) }
        audit.record("conflict.read", "conflict_review", id, reason?.trim()?.takeIf { it.isNotEmpty() }, mapOf("pii" to level.name.lowercase(), "entity" to r.item.entity))
        return ConflictDetail(r.item, current, shorten(patch), level != PiiLevel.FULL, shorten(now), r.item.status == "open" && current != r.item.serverVersion)
    }

    fun resolve(id: UUID, req: ResolveRequest): ResolveResponse {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *ADMINS)
        val resolution = req.resolution ?: throw PiiAccess.validation("resolution", "resolution.required")
        if (resolution !in RESOLUTIONS) throw PiiAccess.validation("resolution", "resolution.invalid")
        if (resolution == "merge" && (req.mergedPatch == null || req.mergedPatch.size() == 0)) throw PiiAccess.validation("merged_patch", "merged_patch.required")
        if (req.mergedPatch?.has("version") == true) throw PiiAccess.validation("merged_patch", "merged_patch.version_not_allowed")
        var appliedVersion: Int? = null
        // one transaction: the apply and the status change commit together; a failing apply (422, newer 409) leaves the item open
        val resolved = tx.runAsCurrent {
            val r = named.query("$select WHERE id = :id FOR UPDATE", mapOf("id" to id)) { rs, _ -> row(rs) }.firstOrNull() ?: throw ConflictService.notFound()
            if (r.item.status != "open") throw ApiException(HttpStatus.CONFLICT, "already_resolved", "The conflict has already been resolved")
            val patch: ObjectNode? = when (resolution) {
                "keep_server" -> null
                "merge" -> req.mergedPatch
                else -> conflicts.decryptPatch(id, r.workerId, r.enc) ?: throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "patch_unavailable", "The proposed change can no longer be read (worker erased?)")
            }
            if (patch != null) {
                val version = patcher.currentVersion(r.item.entity, r.item.entityId, patch) ?: throw NotFoundException("The record no longer exists", "${r.item.entity}_not_found")
                // newer than both: putting the old change on top would undo it, and nobody would notice. `merge` says every value on purpose.
                if (resolution == "apply_client" && version != r.item.serverVersion) throw ApiException(HttpStatus.CONFLICT, "changed_since", "The record was changed again after this")
                asWriter(actor, r.item.entity) { patcher.apply(r.item.entity, r.item.entityId, version, patch) }
                appliedVersion = patcher.currentVersion(r.item.entity, r.item.entityId, patch)
            }
            val enc = if (resolution == "merge" && r.workerId != null) conflicts.encryptPatch(id, r.workerId, req.mergedPatch!!) else null
            named.update(
                """UPDATE conflict_review SET status = 'resolved', resolution = :res, resolved_by = :by, resolved_at = :at, resolved_patch_enc = :enc, version = version + 1
                    WHERE id = :id AND status = 'open'""",
                MapSqlParameterSource().addValue("id", id).addValue("res", resolution).addValue("by", actor.subject).addValue("at", java.sql.Timestamp.from(clock.instant())).addValue("enc", enc),
            )
            named.query("$select WHERE id = :id", mapOf("id" to id)) { rs, _ -> row(rs).item }.first()
        }
        audit.record("conflict.resolve", "conflict_review", id, detail = mapOf("resolution" to resolution, "entity" to resolved.entity, "entity_id" to resolved.entityId.toString(), "applied_version" to (appliedVersion?.toString() ?: "")))
        return ResolveResponse(resolved, appliedVersion)
    }

    /**
     * Applies the patch for an admin. The worker/dependant/nominee services accept writes from field techs and the super admin only, so a
     * district coordinator or state admin applies it under the scoped [WriteDelegation] capability: the admin stays the principal, so RLS keeps
     * the admin's region scope and every audit row (e.g. `worker.update`) names the admin, with `detail.via = conflict_resolution`.
     * Enrollment and claim services accept the admin roles themselves.
     */
    private fun <T> asWriter(actor: AuthenticatedPrincipal, entity: String, block: () -> T): T {
        if (actor.role == Role.SUPER_ADMIN || entity == "enrollment" || entity == "claim") return block()
        return WriteDelegation.conflictResolution(block)
    }

    companion object {
        private val ADMINS = arrayOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val RESOLUTIONS = setOf("keep_server", "apply_client", "merge")
    }
}

@RestController
@Tag(name = "Sync", description = "Conflict review for offline writes that met a newer server version.")
@SecurityRequirement(name = "bearerAuth")
class ConflictAdminController(private val service: ConflictAdminService) {
    @GetMapping("/v1/admin/conflicts")
    @Operation(
        summary = "List conflict review items (admins, region scoped)",
        description = "Created when a versioned write (PATCH/PUT, batch push) carried a stale `version`. Filters `status` (open | resolved), `entity`. The list holds field NAMES of the rejected patch, never values. `limit` 1-200, `offset`, `has_more`.",
    )
    fun list(
        @RequestParam("status", required = false) status: String?, @RequestParam("entity", required = false) entity: String?,
        @RequestParam("limit", defaultValue = "50") limit: Int, @RequestParam("offset", defaultValue = "0") offset: Int,
    ): ConflictPage = service.list(status, entity, limit.coerceIn(1, 200), offset.coerceAtLeast(0))

    @GetMapping("/v1/admin/conflicts/{id}")
    @Operation(summary = "Get one conflict with the rejected patch (audit logged)", description = "The proposed patch is shown only with a `reason` (3-200 characters) and the `view_pii` permission.")
    fun get(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?): ConflictDetail = service.get(id, reason)

    @PostMapping("/v1/admin/conflicts/{id}/resolve")
    @Operation(
        summary = "Resolve a conflict",
        description = "`keep_server`: the server state stays. `apply_client`: the original patch is applied, unless the record was changed again after the item was made (409 `changed_since`). `merge`: `merged_patch` is applied instead. " +
            "Applying uses the normal write rules (422 on invalid data, 409 if the record changed again meanwhile; the item then stays open). 409 `already_resolved`. Audit logged.",
    )
    fun resolve(@PathVariable id: UUID, @RequestBody req: ResolveRequest): ResolveResponse = service.resolve(id, req)
}
