package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.enrollment.ConsentRequest
import org.bocw.platform.enrollment.ConsentService
import org.bocw.platform.enrollment.DependantRequest
import org.bocw.platform.enrollment.EnrollmentCreateRequest
import org.bocw.platform.enrollment.EnrollmentService
import org.bocw.platform.enrollment.FamilyService
import org.bocw.platform.enrollment.NomineeRequest
import org.bocw.platform.enrollment.WorkerService
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/**
 * Offline creates from the batch push: the record gets the id the tablet generated (UUIDv7) and goes through the SAME service method as the
 * REST create (validation, dedupe, consent rules, RLS, audit, domain events). Children name their worker with `worker_id`; a worker and its
 * family created offline are pushed in order in one batch.
 */
@Component
class EntityCreator(
    private val workers: WorkerService,
    private val family: FamilyService,
    private val enrollments: EnrollmentService,
    private val consents: ConsentService,
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val mapper: ObjectMapper,
) {
    /** Outcome of a create: the id that now holds the record (for a consent that already existed: the existing one) and its version. */
    class Created(val id: UUID, val version: Int?, val created: Boolean)

    /** Version of an existing row with this id visible to the caller, or null. */
    fun existing(entity: String, id: UUID): Int? {
        val table = TABLES[entity] ?: return null
        return tx.runAsCurrent {
            named.query("SELECT version FROM $table WHERE id = :id", mapOf("id" to id)) { rs, _ -> rs.getInt(1) }.firstOrNull()
        }
    }

    fun create(entity: String, id: UUID, workerId: UUID?, data: ObjectNode): Created {
        fun worker() = workerId ?: throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed",
            mapOf("errors" to listOf(mapOf("field" to "worker_id", "code" to "worker_id.required"))))
        try {
            return when (entity) {
                "worker" -> {
                    val body = data.deepCopy()
                    val captured = body.remove("capture_bundle_id")?.let { !it.isNull } ?: false
                    val r = workers.create(body, id, captured)
                    Created(r.worker.id, r.worker.version, true)
                }
                "dependant" -> family.createDependant(worker(), mapper.treeToValue(data, DependantRequest::class.java), id).let { Created(it.dependant.id, it.dependant.version, true) }
                "nominee" -> family.createNominee(worker(), mapper.treeToValue(data, NomineeRequest::class.java), id).let { Created(it.nominee.id, it.nominee.version, true) }
                "enrollment" -> enrollments.create(worker(), mapper.treeToValue(data, EnrollmentCreateRequest::class.java), id).let { Created(it.enrollment.id, it.enrollment.version, true) }
                "consent" -> consents.give(worker(), mapper.treeToValue(data, ConsentRequest::class.java), id).let { (v, created) -> Created(v.id, v.version, created) }
                else -> throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "unknown_entity", "Entity cannot be created through sync")
            }
        } catch (e: com.fasterxml.jackson.core.JsonProcessingException) {
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to "data", "code" to "data.malformed"))))
        }
    }

    companion object {
        val CREATABLE = setOf("worker", "dependant", "nominee", "enrollment", "consent")
        private val TABLES = CREATABLE.associateWith { it }
    }
}
