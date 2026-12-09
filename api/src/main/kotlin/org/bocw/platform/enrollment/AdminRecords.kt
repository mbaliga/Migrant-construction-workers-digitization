package org.bocw.platform.enrollment

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import com.fasterxml.jackson.databind.node.ObjectNode
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AdminOverride
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RecordSource
import org.bocw.platform.common.RequestIdFilter
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.fieldops.sync.ConflictService
import org.bocw.platform.fieldops.sync.IfMatch
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** One admin add/override as listed by `GET /v1/admin/workers/{id}/overrides`: field NAMES only, never values. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class RecordOverrideView(
    val id: UUID, val entity: String, val entityId: UUID, val workerId: UUID, val kind: String, val actorId: UUID, val actorRole: String,
    @field:Schema(description = "Why the office added or changed the record (redacted when the worker was erased)") val reason: String,
    val fields: List<String>, val baseVersion: Int?, val newVersion: Int?, val bundleId: UUID?, val at: Instant,
)

/**
 * Admin "add / override a worker" (plan §6.3, screen A10). Every call runs the SAME service as the field-tech endpoint (same parsing,
 * shared-model validation, dedupe, consent rule, RLS and domain events) inside the [AdminOverride] context, which admits an admin holding
 * `override_worker` and stamps `record_source = admin_direct | admin_override`. In the same transaction one append-only `record_override`
 * row is written (field names, versions, reason). Overrides never auto-win: a PATCH needs `If-Match`, and a stale version goes the normal
 * 409 `version_conflict` path with a `conflict_review` item, exactly like a tech's offline edit.
 */
@Service
class AdminRecordService(
    private val workers: WorkerService,
    private val family: FamilyService,
    private val enrollments: EnrollmentService,
    private val conflicts: ConflictService,
    private val tx: RlsTransactions,
    private val named: NamedParameterJdbcTemplate,
    private val audit: AuditService,
    private val mapper: ObjectMapper,
) {
    /** A write result plus the id of the `record_override` row. */
    class Outcome<T>(val body: T, val overrideId: UUID)

    private fun admin(): AuthenticatedPrincipal {
        val p = CurrentActor.require()
        if (p.isEmulation) throw ForbiddenException("Emulation sessions are read-only", "emulation_read_only")
        if (p.role !in ADMIN_ROLES) throw ForbiddenException("Role not permitted")
        if (Perms.OVERRIDE_WORKER !in p.perms) throw ForbiddenException("The override_worker permission is required", "permission_required")
        return p
    }

    /** Removes and validates `reason` (10-500 characters) from the body. */
    private fun takeReason(body: ObjectNode): String {
        val node = body.remove("reason")
        val r = if (node != null && node.isTextual) node.asText().trim() else ""
        if (r.isEmpty()) throw PiiAccess.validation("reason", "reason.required")
        if (r.length !in REASON_MIN..REASON_MAX) throw PiiAccess.validation("reason", "reason.too_short")
        return r
    }

    /** `If-Match` is REQUIRED for admin overrides (428 `if_match_required`); a body `version` must agree with it. */
    private fun requireIfMatch(ifMatch: String?, body: ObjectNode): Int {
        if (ifMatch.isNullOrBlank()) throw ApiException(HttpStatus.PRECONDITION_REQUIRED, "if_match_required", "Overrides need the If-Match header with the version you edited")
        val bodyVersion = body.get("version")?.takeIf { it.isInt || it.isLong }?.asInt()
        return IfMatch.resolve(ifMatch, bodyVersion)!!
    }

    /** Names only (never values); anything that is not a plain field name is left out. */
    private fun fieldNames(body: ObjectNode): List<String> =
        body.fieldNames().asSequence().filter { it != "version" && it != "reason" && FIELD_NAME.matches(it) }.sorted().toList()

    private fun <T> toRequest(body: ObjectNode, type: Class<T>): T = try {
        mapper.treeToValue(body, type)
    } catch (e: com.fasterxml.jackson.core.JsonProcessingException) {
        throw PiiAccess.validation("body", "body.malformed")
    }

    // ================================================================== workers

    fun createWorker(body: ObjectNode): Outcome<WorkerWriteResponse> {
        val actor = admin()
        val reason = takeReason(body)
        if (body.get("region_id")?.takeIf { !it.isNull } == null) throw PiiAccess.validation("region_id", "region_id.required")
        val fields = fieldNames(body).filter { it != "region_id" }
        return tx.runAsCurrent {
            AdminOverride.run(reason) {
                val res = workers.create(body)
                val w = res.worker
                Outcome(res, log(actor, "worker", w.id, w.id, w.regionId, "create", reason, fields, null, w.version, null))
            }
        }.also { audited(it.overrideId, "worker", it.body.worker.id, "create", reason, fields) }
    }

    fun patchWorker(id: UUID, body: ObjectNode, ifMatch: String?): Outcome<WorkerWriteResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val version = requireIfMatch(ifMatch, body)
        body.put("version", version)
        val fields = fieldNames(body)
        val patch = body.deepCopy().also { it.remove("version") }
        return conflicts.guard("worker", id, version, patch) {
            tx.runAsCurrent {
                val bundle = evidence("worker", id)
                AdminOverride.run(reason) {
                    val res = workers.patch(id, body)
                    Outcome(res, log(actor, "worker", id, id, res.worker.regionId, "override", reason, fields, version, res.worker.version, bundle))
                }
            }
        }.also { audited(it.overrideId, "worker", id, "override", reason, fields) }
    }

    // ================================================================== dependants

    fun createDependant(workerId: UUID, body: ObjectNode): Outcome<DependantResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val fields = fieldNames(body)
        val req = toRequest(body, DependantRequest::class.java)
        return tx.runAsCurrent {
            AdminOverride.run(reason) {
                val res = family.createDependant(workerId, req)
                Outcome(res, log(actor, "dependant", res.dependant.id, workerId, regionOf(workerId), "create", reason, fields, null, res.dependant.version, null))
            }
        }.also { audited(it.overrideId, "dependant", it.body.dependant.id, "create", reason, fields) }
    }

    fun patchDependant(workerId: UUID, id: UUID, body: ObjectNode, ifMatch: String?): Outcome<DependantResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val version = requireIfMatch(ifMatch, body)
        val fields = fieldNames(body)
        val req = toRequest(body.deepCopy().also { it.remove("version") }, DependantRequest::class.java).copy(version = version)
        val patch = body.deepCopy().also { it.remove("version") }
        return conflicts.guard("dependant", id, version, patch) {
            tx.runAsCurrent {
                val bundle = evidence("dependant", id)
                AdminOverride.run(reason) {
                    val res = family.patchDependant(workerId, id, req)
                    Outcome(res, log(actor, "dependant", id, workerId, regionOf(workerId), "override", reason, fields, version, res.dependant.version, bundle))
                }
            }
        }.also { audited(it.overrideId, "dependant", id, "override", reason, fields) }
    }

    // ================================================================== nominees

    fun createNominee(workerId: UUID, body: ObjectNode): Outcome<NomineeResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val fields = fieldNames(body)
        val req = toRequest(body, NomineeRequest::class.java)
        return tx.runAsCurrent {
            AdminOverride.run(reason) {
                val res = family.createNominee(workerId, req)
                Outcome(res, log(actor, "nominee", res.nominee.id, workerId, regionOf(workerId), "create", reason, fields, null, res.nominee.version, null))
            }
        }.also { audited(it.overrideId, "nominee", it.body.nominee.id, "create", reason, fields) }
    }

    fun patchNominee(workerId: UUID, id: UUID, body: ObjectNode, ifMatch: String?): Outcome<NomineeResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val version = requireIfMatch(ifMatch, body)
        val fields = fieldNames(body)
        val req = toRequest(body.deepCopy().also { it.remove("version") }, NomineeRequest::class.java).copy(version = version)
        val patch = body.deepCopy().also { it.remove("version") }
        return conflicts.guard("nominee", id, version, patch) {
            tx.runAsCurrent {
                val bundle = evidence("nominee", id)
                AdminOverride.run(reason) {
                    val res = family.patchNominee(workerId, id, req)
                    Outcome(res, log(actor, "nominee", id, workerId, regionOf(workerId), "override", reason, fields, version, res.nominee.version, bundle))
                }
            }
        }.also { audited(it.overrideId, "nominee", id, "override", reason, fields) }
    }

    fun replaceNominees(workerId: UUID, body: ObjectNode, ifMatch: String?): Outcome<NomineesResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val version = requireIfMatch(ifMatch, body)
        val req = toRequest(body.deepCopy().also { it.remove("version") }, NomineesReplaceRequest::class.java).copy(version = version)
        val patch = body.deepCopy().also { it.remove("version") }
        val fields = listOf("nominees")
        return conflicts.guard("nominee", workerId, version, patch, nomineeSet = true) {
            tx.runAsCurrent {
                AdminOverride.run(reason) {
                    val res = family.replaceNominees(workerId, req)
                    Outcome(res, log(actor, "nominee", workerId, workerId, regionOf(workerId), "override", reason, fields, version, family.nomineeSetVersion(workerId), null))
                }
            }
        }.also { audited(it.overrideId, "nominee", workerId, "override", reason, fields) }
    }

    // ================================================================== enrollments

    fun createEnrollment(workerId: UUID, body: ObjectNode): Outcome<EnrollmentResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val fields = fieldNames(body)
        val req = toRequest(body, EnrollmentCreateRequest::class.java)
        return tx.runAsCurrent {
            AdminOverride.run(reason) {
                val res = enrollments.create(workerId, req)
                val e = res.enrollment
                Outcome(res, log(actor, "enrollment", e.id, workerId, regionOf(workerId), "create", reason, fields, null, e.version, e.captureBundleId))
            }
        }.also { audited(it.overrideId, "enrollment", it.body.enrollment.id, "create", reason, fields) }
    }

    fun patchEnrollment(id: UUID, body: ObjectNode, ifMatch: String?): Outcome<EnrollmentResponse> {
        val actor = admin()
        val reason = takeReason(body)
        val version = requireIfMatch(ifMatch, body)
        val fields = fieldNames(body)
        val req = toRequest(body.deepCopy().also { it.remove("version") }, EnrollmentPatchRequest::class.java).copy(version = version)
        val patch = body.deepCopy().also { it.remove("version") }
        return conflicts.guard("enrollment", id, version, patch) {
            tx.runAsCurrent {
                AdminOverride.run(reason) {
                    val res = enrollments.patch(id, req)
                    val e = res.enrollment
                    Outcome(res, log(actor, "enrollment", id, e.workerId, regionOf(e.workerId), "override", reason, fields, version, e.version, e.captureBundleId))
                }
            }
        }.also { audited(it.overrideId, "enrollment", id, "override", reason, fields) }
    }

    // ================================================================== history

    /** Any admin who can see the worker may read its history (no override permission needed to see who changed what). */
    fun list(workerId: UUID): List<RecordOverrideView> {
        CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val rows = tx.runAsCurrent {
            if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :id", mapOf("id" to workerId), Int::class.java) == 0) throw NotFoundException("Worker not found", "worker_not_found")
            named.query(
                """SELECT id, entity, entity_id, worker_id, kind, actor_id, actor_role, reason, fields, base_version, new_version, bundle_id, at
                     FROM record_override WHERE worker_id = :w ORDER BY at DESC, id DESC LIMIT 200""", mapOf("w" to workerId),
            ) { rs, _ ->
                RecordOverrideView(
                    rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3, UUID::class.java), rs.getObject(4, UUID::class.java), rs.getString(5),
                    rs.getObject(6, UUID::class.java), rs.getString(7), rs.getString(8), (rs.getArray(9).array as Array<*>).map { it.toString() },
                    rs.getInt(10).takeUnless { rs.wasNull() }, rs.getInt(11).takeUnless { rs.wasNull() }, rs.getObject(12, UUID::class.java), rs.getTimestamp(13).toInstant(),
                )
            }
        }
        audit.record("record_override.list", "worker", workerId, detail = mapOf("count" to rows.size.toString()))
        return rows
    }

    // ================================================================== internals (inside the caller's transaction)

    private fun regionOf(workerId: UUID): UUID? =
        named.query("SELECT region_id FROM worker WHERE id = :id", mapOf("id" to workerId)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()

    /** The capture bundle behind a row that is about to be overridden (null unless it was captured from a bundle). */
    private fun evidence(entity: String, id: UUID): UUID? {
        val sql = when (entity) {
            "worker" -> "SELECT w.record_source, w.id FROM worker w WHERE w.id = :id"
            "dependant" -> "SELECT x.record_source, x.worker_id FROM dependant x WHERE x.id = :id"
            "nominee" -> "SELECT x.record_source, x.worker_id FROM nominee x WHERE x.id = :id"
            else -> return null
        }
        val row = named.query(sql, mapOf("id" to id)) { rs, _ -> rs.getString(1) to rs.getObject(2, UUID::class.java) }.firstOrNull() ?: return null
        if (row.first != RecordSource.TECH_CAPTURE) return null
        return named.query(
            "SELECT id FROM capture_bundle WHERE worker_id = :w AND deleted_at IS NULL ORDER BY captured_at DESC, id DESC LIMIT 1", mapOf("w" to row.second),
        ) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
    }

    private fun log(
        actor: AuthenticatedPrincipal, entity: String, entityId: UUID, workerId: UUID, regionId: UUID?, kind: String, reason: String, fields: List<String>,
        base: Int?, newVersion: Int?, bundle: UUID?,
    ): UUID {
        val id = UUID.fromString(Uuid7.generate())
        named.update(
            """INSERT INTO record_override (id, entity, entity_id, worker_id, region_id, kind, actor_id, actor_role, reason, fields, base_version, new_version, bundle_id, request_id)
               VALUES (:id, :entity, :eid, :w, :region, :kind, :actor, :role, :reason, CAST(:fields AS text[]), :base, :new, :bundle, :rid)""",
            MapSqlParameterSource().addValue("id", id).addValue("entity", entity).addValue("eid", entityId).addValue("w", workerId).addValue("region", regionId)
                .addValue("kind", kind).addValue("actor", actor.subject).addValue("role", actor.role.wire).addValue("reason", reason)
                .addValue("fields", fields.joinToString(",", "{", "}")).addValue("base", base).addValue("new", newVersion)
                .addValue("bundle", bundle).addValue("rid", RequestIdFilter.current()),
        )
        return id
    }

    private fun audited(overrideId: UUID, entity: String, entityId: UUID, kind: String, reason: String, fields: List<String>) {
        val source = if (kind == "create") RecordSource.ADMIN_DIRECT else RecordSource.ADMIN_OVERRIDE
        audit.record("$entity.$kind", entity, entityId, reason, mapOf("source" to source, "override_id" to overrideId.toString(), "fields" to fields.joinToString(",")))
    }

    companion object {
        private val FIELD_NAME = Regex("[a-z][a-z0-9_]{0,63}")
        const val REASON_MIN = 10
        const val REASON_MAX = 500
        private val ADMIN_ROLES = setOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
    }
}

private const val OVERRIDE_NOTE = "Needs `override_worker` (super_admin and state_admin by default; a district coordinator only when granted in admin_user.perms) and the record " +
    "inside the caller's regions. The body takes the same fields as the field-tech endpoint plus `reason` (10-500 characters, 422 `reason.required` / `reason.too_short`). " +
    "Validation, dedupe and the consent rule are identical. The row gets `record_source` `admin_direct` (add) or `admin_override` (change), and an append-only " +
    "`record_override` row (field names, versions, reason; never values) is written in the same transaction; its id is returned in `X-Record-Override`."
private const val IF_MATCH_NOTE = " `If-Match` (the version you edited) is REQUIRED: 428 `if_match_required` without it. A stale version answers 409 `version_conflict` with " +
    "`conflict_id`: nothing is overwritten and the change waits in /v1/admin/conflicts like any offline edit (admin overrides never auto-win)."
private const val HEADER = "X-Record-Override"

@RestController
@Tag(name = "Admin: workers", description = "Office add / override of worker records (plan §6.3): reason required, provenance recorded, conflicts reviewed.")
@SecurityRequirement(name = "bearerAuth")
class AdminRecordController(private val service: AdminRecordService) {
    private fun <T> ok(o: AdminRecordService.Outcome<T>, status: HttpStatus = HttpStatus.OK): ResponseEntity<T> =
        ResponseEntity.status(status).header(HEADER, o.overrideId.toString()).body(o.body)

    @PostMapping("/v1/admin/workers", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Add a worker from the office",
        description = OVERRIDE_NOTE + " `region_id` is required (422 `region_id.required`; 403 `region_not_permitted` outside the caller's regions). 409 `duplicate_phone` as for techs.",
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = AdminWorkerCreateSchema::class))]),
        responses = [ApiResponse(responseCode = "201", headers = [Header(name = HEADER, description = "id of the record_override row")])],
    )
    fun createWorker(@RequestBody body: ObjectNode): ResponseEntity<WorkerWriteResponse> = ok(service.createWorker(body), HttpStatus.CREATED)

    @PatchMapping("/v1/admin/workers/{id}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Override worker fields from the office",
        description = OVERRIDE_NOTE + IF_MATCH_NOTE,
        parameters = [Parameter(name = "If-Match", `in` = ParameterIn.HEADER, required = true, description = "Version you edited, e.g. \"3\"")],
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = AdminWorkerCreateSchema::class))]),
    )
    fun patchWorker(@PathVariable id: UUID, @RequestBody body: ObjectNode, @RequestHeader("If-Match", required = false) ifMatch: String?): ResponseEntity<WorkerWriteResponse> =
        ok(service.patchWorker(id, body, ifMatch))

    @GetMapping("/v1/admin/workers/{id}/overrides")
    @Operation(summary = "Office add/override history of a worker", description = "Field names, versions, who and why; never values. Any admin role, region scoped (404 `worker_not_found` outside your regions); no override permission needed. Audit logged.")
    fun overrides(@PathVariable id: UUID): List<RecordOverrideView> = service.list(id)

    @PostMapping("/v1/admin/workers/{id}/dependants")
    @Operation(summary = "Add a dependant from the office", description = OVERRIDE_NOTE, requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(
        required = true, content = [Content(schema = Schema(implementation = AdminDependantSchema::class))]))
    fun createDependant(@PathVariable id: UUID, @RequestBody body: ObjectNode): ResponseEntity<DependantResponse> = ok(service.createDependant(id, body), HttpStatus.CREATED)

    @PatchMapping("/v1/admin/workers/{id}/dependants/{dependantId}")
    @Operation(summary = "Override a dependant from the office", description = OVERRIDE_NOTE + IF_MATCH_NOTE,
        parameters = [Parameter(name = "If-Match", `in` = ParameterIn.HEADER, required = true)],
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = AdminDependantSchema::class))]))
    fun patchDependant(
        @PathVariable id: UUID, @PathVariable dependantId: UUID, @RequestBody body: ObjectNode, @RequestHeader("If-Match", required = false) ifMatch: String?,
    ): ResponseEntity<DependantResponse> = ok(service.patchDependant(id, dependantId, body, ifMatch))

    @PostMapping("/v1/admin/workers/{id}/nominees")
    @Operation(summary = "Add a nominee from the office", description = OVERRIDE_NOTE, requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(
        required = true, content = [Content(schema = Schema(implementation = AdminNomineeSchema::class))]))
    fun createNominee(@PathVariable id: UUID, @RequestBody body: ObjectNode): ResponseEntity<NomineeResponse> = ok(service.createNominee(id, body), HttpStatus.CREATED)

    @PutMapping("/v1/admin/workers/{id}/nominees")
    @Operation(summary = "Replace all nominees from the office (shares must add up to 100)", description = OVERRIDE_NOTE + IF_MATCH_NOTE + " The version is the nominee-set version.",
        parameters = [Parameter(name = "If-Match", `in` = ParameterIn.HEADER, required = true)],
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = AdminNomineesSchema::class))]))
    fun replaceNominees(@PathVariable id: UUID, @RequestBody body: ObjectNode, @RequestHeader("If-Match", required = false) ifMatch: String?): ResponseEntity<NomineesResponse> =
        ok(service.replaceNominees(id, body, ifMatch))

    @PatchMapping("/v1/admin/workers/{id}/nominees/{nomineeId}")
    @Operation(summary = "Override a nominee from the office", description = OVERRIDE_NOTE + IF_MATCH_NOTE,
        parameters = [Parameter(name = "If-Match", `in` = ParameterIn.HEADER, required = true)],
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = AdminNomineeSchema::class))]))
    fun patchNominee(
        @PathVariable id: UUID, @PathVariable nomineeId: UUID, @RequestBody body: ObjectNode, @RequestHeader("If-Match", required = false) ifMatch: String?,
    ): ResponseEntity<NomineeResponse> = ok(service.patchNominee(id, nomineeId, body, ifMatch))

    @PostMapping("/v1/admin/workers/{id}/enrollments")
    @Operation(summary = "Add an enrollment from the office", description = OVERRIDE_NOTE, requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(
        required = true, content = [Content(schema = Schema(implementation = AdminEnrollmentCreateSchema::class))]))
    fun createEnrollment(@PathVariable id: UUID, @RequestBody body: ObjectNode): ResponseEntity<EnrollmentResponse> = ok(service.createEnrollment(id, body), HttpStatus.CREATED)

    @PatchMapping("/v1/admin/enrollments/{id}")
    @Operation(summary = "Override an enrollment from the office", description = OVERRIDE_NOTE + IF_MATCH_NOTE,
        parameters = [Parameter(name = "If-Match", `in` = ParameterIn.HEADER, required = true)],
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = AdminEnrollmentPatchSchema::class))]))
    fun patchEnrollment(@PathVariable id: UUID, @RequestBody body: ObjectNode, @RequestHeader("If-Match", required = false) ifMatch: String?): ResponseEntity<EnrollmentResponse> =
        ok(service.patchEnrollment(id, body, ifMatch))
}

// ---- documentation-only request schemas (the endpoints read JSON objects so `reason` can be split off)

private const val REASON_DOC = "Why the office adds or changes this record (10-500 characters). Stored in record_override and the audit log."

@Schema(name = "AdminWorkerFields", description = "WorkerFields (every field of POST /v1/workers is accepted; the main ones are listed) plus `reason`; `region_id` is required on POST.")
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminWorkerCreateSchema(
    @field:Schema(description = REASON_DOC, requiredMode = Schema.RequiredMode.REQUIRED) val reason: String = "",
    val regionId: UUID? = null, val fullName: String? = null, val phone: String? = null, val aadhaarNo: String? = null, val rationCardNo: String? = null,
    val socialCategory: String? = null, val dob: String? = null, val ageDeclared: Int? = null, val gender: String? = null, val trade: String? = null,
    val presentDistrict: String? = null, val currentSiteId: UUID? = null, val preferredLanguage: String? = null,
    @field:Schema(description = "PATCH only", allowableValues = ["draft", "active", "lapsed", "deceased"]) val status: String? = null,
)

@Schema(name = "AdminDependantRequest")
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminDependantSchema(
    @field:Schema(description = REASON_DOC, requiredMode = Schema.RequiredMode.REQUIRED) val reason: String = "",
    val fullName: String? = null, val relation: String? = null, val age: Int? = null, val capturedOn: java.time.LocalDate? = null, val dob: java.time.LocalDate? = null,
    val gender: String? = null, val isStudent: Boolean? = null, val schoolClass: String? = null, val disability: Boolean? = null,
)

@Schema(name = "AdminNomineeRequest")
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminNomineeSchema(
    @field:Schema(description = REASON_DOC, requiredMode = Schema.RequiredMode.REQUIRED) val reason: String = "",
    val dependantId: UUID? = null, val fullName: String? = null, val fatherOrHusband: String? = null, val age: Int? = null, val relation: String? = null,
    val phone: String? = null, val sharePercent: java.math.BigDecimal? = null, val isMinor: Boolean? = null, val guardianName: String? = null,
    val bankAccount: String? = null, val ifsc: String? = null,
)

@Schema(name = "AdminNomineesReplaceRequest")
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminNomineesSchema(
    @field:Schema(description = REASON_DOC, requiredMode = Schema.RequiredMode.REQUIRED) val reason: String = "",
    val nominees: List<NomineeRequest> = emptyList(),
)

@Schema(name = "AdminEnrollmentCreateRequest")
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminEnrollmentCreateSchema(
    @field:Schema(description = REASON_DOC, requiredMode = Schema.RequiredMode.REQUIRED) val reason: String = "",
    val membershipTerm: String? = null, val feePaidOn: java.time.LocalDate? = null, val declaredOn: java.time.LocalDate? = null, val declaredPlace: String? = null,
    val signatureType: String? = null, val documentsAttached: List<String>? = null, val applicationNo: String? = null, val acknowledgementNo: String? = null,
)

@Schema(name = "AdminEnrollmentPatchRequest")
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminEnrollmentPatchSchema(
    @field:Schema(description = REASON_DOC, requiredMode = Schema.RequiredMode.REQUIRED) val reason: String = "",
    val status: String? = null, val applicationNo: String? = null, val registrationNo: String? = null, val acknowledgementNo: String? = null,
    val enrolledOn: java.time.LocalDate? = null, val membershipTerm: String? = null,
)
