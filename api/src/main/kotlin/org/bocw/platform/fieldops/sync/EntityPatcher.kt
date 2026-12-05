package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID
import org.bocw.platform.claims.ClaimService
import org.bocw.platform.claims.ClaimUpdateRequest
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.enrollment.DependantRequest
import org.bocw.platform.enrollment.EnrollmentPatchRequest
import org.bocw.platform.enrollment.EnrollmentService
import org.bocw.platform.enrollment.FamilyService
import org.bocw.platform.enrollment.NomineeRequest
import org.bocw.platform.enrollment.NomineesReplaceRequest
import org.bocw.platform.enrollment.WorkerService
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component

/**
 * Applies a JSON patch (the same shape as the REST PATCH body of the entity) at an explicit version, through the SAME service
 * methods as the REST endpoints, so validation, RLS, audit and domain events cannot differ between REST, push and the resolver.
 * Whoever calls it has already decided on [version]; a stale one makes the service throw 409 `version_conflict`.
 *
 * Nominee special case: a patch with a `nominees` array is the replace-all (PUT) form and `entityId` is then the WORKER id;
 * its version is the nominee-set version (see [FamilyService.nomineeSetVersion]).
 */
@Component
class EntityPatcher(
    private val workers: WorkerService,
    private val family: FamilyService,
    private val enrollments: EnrollmentService,
    private val claims: ClaimService,
    private val conflicts: ConflictService,
    private val mapper: ObjectMapper,
) {
    fun isNomineeSet(entity: String, patch: JsonNode) = entity == "nominee" && patch.has("nominees")

    fun apply(entity: String, entityId: UUID, version: Int, patch: ObjectNode) {
        val body = patch.deepCopy().also { it.put("version", version) }
        try {
            when (entity) {
                "worker" -> workers.patch(entityId, body)
                "enrollment" -> enrollments.patch(entityId, mapper.treeToValue(body, EnrollmentPatchRequest::class.java))
                "claim" -> claims.update(entityId, mapper.treeToValue(body, ClaimUpdateRequest::class.java))
                "dependant" -> family.patchDependant(workerOf(entity, entityId), entityId, mapper.treeToValue(body, DependantRequest::class.java))
                "nominee" ->
                    if (body.has("nominees")) family.replaceNominees(entityId, mapper.treeToValue(body, NomineesReplaceRequest::class.java))
                    else family.patchNominee(workerOf(entity, entityId), entityId, mapper.treeToValue(body, NomineeRequest::class.java))
                else -> throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unknown_entity", "Entity cannot be written through sync")
            }
        } catch (e: com.fasterxml.jackson.core.JsonProcessingException) {
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to "patch", "code" to "patch.malformed"))))
        }
    }

    /** Version currently stored (nominee sets: the set version of the worker). Null when the caller cannot see it. */
    fun currentVersion(entity: String, entityId: UUID, patch: JsonNode): Int? =
        if (isNomineeSet(entity, patch)) conflicts.locate("worker", entityId)?.let { family.nomineeSetVersionFor(entityId) }
        else conflicts.locate(entity, entityId)?.version

    /** Worker + region of the entity the patch targets (the worker itself for a nominee set). */
    fun locate(entity: String, entityId: UUID, patch: JsonNode): Located? =
        if (isNomineeSet(entity, patch)) conflicts.locate("worker", entityId)?.let { Located(entityId, it.regionId, family.nomineeSetVersionFor(entityId)) }
        else conflicts.locate(entity, entityId)

    private fun workerOf(entity: String, id: UUID): UUID = conflicts.locate(entity, id)?.workerId ?: throw NotFoundException("$entity not found", "${entity}_not_found")
}
