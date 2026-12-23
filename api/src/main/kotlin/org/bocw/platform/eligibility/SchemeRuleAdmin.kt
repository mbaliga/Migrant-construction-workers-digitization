package org.bocw.platform.eligibility

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.sql.Date
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SchemeRuleRequest(
    val schemeCode: String? = null,
    val waitingDays: Int? = null,
    val minAge: Int? = null,
    val maxAge: Int? = null,
    val appliesTo: String? = null,
    val conditions: Map<String, Any?>? = null,
    val effectiveFrom: LocalDate? = null,
    val effectiveTo: LocalDate? = null,
    val needsVerification: Boolean? = null,
    val description: String? = null,
    /** Required for PUT (optimistic concurrency). */
    val version: Int? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SchemeRuleView(
    val id: UUID, val schemeCode: String, val waitingDays: Int, val minAge: Int?, val maxAge: Int?, val appliesTo: String, val conditions: Map<String, Any?>?,
    val effectiveFrom: LocalDate, val effectiveTo: LocalDate?, val needsVerification: Boolean, val description: String?, val version: Int,
)

/**
 * Admin CRUD for `scheme_rule` (rules are data, not code). Every change is audit logged and, in the SAME transaction, queues a fan-out
 * job that recomputes every worker (in batches, see [EligibilityJobHandler]). Rules are never hard-deleted: DELETE soft-deletes.
 */
@Service
class SchemeRuleService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val events: EligibilityEvents,
    private val mapper: ObjectMapper,
) {
    companion object {
        private val WRITERS = arrayOf(Role.SUPER_ADMIN, Role.STATE_ADMIN)
        private val APPLIES = setOf("worker", "dependant", "nominee")
        private const val SELECT = """SELECT r.id, s.code, r.waiting_days, r.min_age, r.max_age, r.applies_to, r.conditions::text, r.effective_from, r.effective_to,
            r.needs_verification, r.description, r.version FROM scheme_rule r JOIN scheme s ON s.id = r.scheme_id"""
    }

    private fun view(rs: java.sql.ResultSet): SchemeRuleView {
        @Suppress("UNCHECKED_CAST")
        val cond = rs.getString(7)?.let { mapper.readValue(it, Map::class.java) as Map<String, Any?> }
        return SchemeRuleView(
            rs.getObject(1, UUID::class.java), rs.getString(2), rs.getInt(3), rs.getInt(4).takeUnless { rs.wasNull() }, rs.getInt(5).takeUnless { rs.wasNull() }, rs.getString(6), cond,
            rs.getDate(8).toLocalDate(), rs.getDate(9)?.toLocalDate(), rs.getBoolean(10), rs.getString(11), rs.getInt(12),
        )
    }

    fun list(schemeCode: String?): List<SchemeRuleView> {
        CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        return named.query(
            "$SELECT WHERE r.deleted_at IS NULL AND (CAST(:code AS text) IS NULL OR s.code = :code) ORDER BY s.code, r.effective_from, r.id",
            MapSqlParameterSource().addValue("code", schemeCode),
        ) { rs, _ -> view(rs) }
    }

    private class Valid(val schemeId: UUID, val waiting: Int, val conditionsJson: String?)

    private fun fail(errors: List<Pair<String, String>>): Nothing =
        throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))

    private fun validate(req: SchemeRuleRequest, schemeIdOfRule: UUID?): Valid {
        val errors = mutableListOf<Pair<String, String>>()
        var schemeId = schemeIdOfRule
        if (schemeIdOfRule == null) {
            val code = req.schemeCode?.trim().orEmpty()
            if (code.isEmpty()) errors += "scheme_code" to "required"
            else schemeId = named.query("SELECT id FROM scheme WHERE code = :c AND deleted_at IS NULL", mapOf("c" to code)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
                .also { if (it == null) errors += "scheme_code" to "scheme.not_found" }
        } else if (req.schemeCode != null) {
            val same = named.queryForObject("SELECT count(*) FROM scheme WHERE id = :id AND code = :c", mapOf("id" to schemeIdOfRule, "c" to req.schemeCode), Int::class.java) == 1
            if (!same) errors += "scheme_code" to "scheme.immutable"
        }
        val waiting = req.waitingDays ?: 365
        if (waiting !in 0..3650) errors += "waiting_days" to "range"
        req.minAge?.let { if (it !in 0..120) errors += "min_age" to "range" }
        req.maxAge?.let { if (it !in 0..120) errors += "max_age" to "range" }
        if (req.minAge != null && req.maxAge != null && req.minAge > req.maxAge) errors += "max_age" to "less_than_min_age"
        if (req.appliesTo !in APPLIES) errors += "applies_to" to "invalid"
        if (req.effectiveFrom == null) errors += "effective_from" to "required"
        else if (req.effectiveFrom.year !in 1990..2200) errors += "effective_from" to "range"
        if (req.effectiveTo != null && req.effectiveFrom != null && req.effectiveTo < req.effectiveFrom) errors += "effective_to" to "before_effective_from"
        if ((req.description?.length ?: 0) > 500) errors += "description" to "too_long"
        val parsed = RuleConditionsParser.parse(req.conditions)
        parsed.errors.forEach { errors += "conditions.${it.substringBefore('.')}" to it.substringAfter('.') }
        if (errors.isNotEmpty()) fail(errors)
        val json = req.conditions?.takeIf { it.isNotEmpty() }?.let { mapper.writeValueAsString(it) }
        return Valid(schemeId!!, waiting, json)
    }

    private fun params(id: UUID, v: Valid, req: SchemeRuleRequest) = MapSqlParameterSource().addValue("id", id).addValue("scheme", v.schemeId).addValue("wait", v.waiting)
        .addValue("minAge", req.minAge).addValue("maxAge", req.maxAge).addValue("applies", req.appliesTo).addValue("cond", v.conditionsJson)
        .addValue("from", Date.valueOf(req.effectiveFrom!!)).addValue("to", req.effectiveTo?.let(Date::valueOf))
        .addValue("verify", req.needsVerification ?: true).addValue("desc", req.description?.trim()?.ifEmpty { null })

    fun create(req: SchemeRuleRequest): SchemeRuleView {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *WRITERS)
        val id = UUID.fromString(Uuid7.generate())
        tx.runAsCurrent {
            val v = validate(req, null)
            named.update(
                """INSERT INTO scheme_rule (id, scheme_id, waiting_days, min_age, max_age, applies_to, conditions, effective_from, effective_to, needs_verification, description, created_by)
                   VALUES (:id, :scheme, :wait, :minAge, :maxAge, :applies, CAST(:cond AS jsonb), :from, :to, :verify, :desc, :by)""",
                params(id, v, req).addValue("by", actor.subject),
            )
            events.recomputeAll("scheme_rule.created")
        }
        audit.record("scheme_rule.create", "scheme_rule", id, detail = mapOf("scheme_code" to req.schemeCode.orEmpty()))
        return tx.runAsCurrent { named.query("$SELECT WHERE r.id = :id", mapOf("id" to id)) { rs, _ -> view(rs) }.first() }
    }

    fun update(id: UUID, req: SchemeRuleRequest): SchemeRuleView {
        CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *WRITERS)
        val version = req.version ?: fail(listOf("version" to "required"))
        tx.runAsCurrent {
            val schemeId = named.query("SELECT scheme_id, version FROM scheme_rule WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getInt(2) }
                .firstOrNull() ?: throw NotFoundException("Scheme rule not found", "scheme_rule_not_found")
            if (schemeId.second != version) throw ConflictException("The rule was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to schemeId.second))
            val v = validate(req, schemeId.first)
            named.update(
                """UPDATE scheme_rule SET waiting_days = :wait, min_age = :minAge, max_age = :maxAge, applies_to = :applies, conditions = CAST(:cond AS jsonb), effective_from = :from,
                          effective_to = :to, needs_verification = :verify, description = :desc, version = version + 1, updated_at = now() WHERE id = :id""",
                params(id, v, req),
            )
            events.recomputeAll("scheme_rule.updated")
        }
        audit.record("scheme_rule.update", "scheme_rule", id)
        return tx.runAsCurrent { named.query("$SELECT WHERE r.id = :id", mapOf("id" to id)) { rs, _ -> view(rs) }.first() }
    }

    fun delete(id: UUID, reason: String?) {
        CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *WRITERS)
        val why = reason?.trim().orEmpty()
        if (why.length !in 3..200) fail(listOf("reason" to "required"))
        tx.runAsCurrent {
            if (named.update("UPDATE scheme_rule SET deleted_at = now(), deleted_reason = :r, version = version + 1, updated_at = now() WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id, "r" to why)) != 1) {
                throw NotFoundException("Scheme rule not found", "scheme_rule_not_found")
            }
            events.recomputeAll("scheme_rule.deleted")
        }
        audit.record("scheme_rule.delete", "scheme_rule", id, why)
    }
}

@RestController
@Tag(name = "Eligibility", description = "Scheme eligibility computed from rules stored as data; PLACEHOLDER amounts until the NGO verifies them.")
@SecurityRequirement(name = "bearerAuth")
class SchemeRuleController(private val rules: SchemeRuleService) {
    @GetMapping("/v1/admin/scheme-rules")
    @Operation(summary = "List the scheme rules (admins)", description = "Optional `scheme_code` filter. Conditions schema: see docs/eligibility.md.")
    fun list(@RequestParam("scheme_code", required = false) schemeCode: String?): List<SchemeRuleView> = rules.list(schemeCode)

    @PostMapping("/v1/admin/scheme-rules")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create a scheme rule (super_admin, state_admin)",
        description = "`scheme_code`, `applies_to` (worker | dependant | nominee), `effective_from` required; `waiting_days` defaults to 365; `conditions` follows the documented schema (unknown keys are rejected with 422). " +
            "Queues a recompute of ALL workers (fan-out in batches) in the same transaction. Audit logged.",
    )
    fun create(@RequestBody req: SchemeRuleRequest): SchemeRuleView = rules.create(req)

    @PutMapping("/v1/admin/scheme-rules/{id}")
    @Operation(
        summary = "Replace a scheme rule (super_admin, state_admin)",
        description = "Full replacement; `version` is required (409 `version_conflict` when stale). `scheme_code` cannot change. Queues a recompute of all workers.",
    )
    fun update(@PathVariable id: UUID, @RequestBody req: SchemeRuleRequest): SchemeRuleView = rules.update(id, req)

    @DeleteMapping("/v1/admin/scheme-rules/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Soft-delete a scheme rule (super_admin, state_admin)", description = "`reason` (3-200 chars) is required. Queues a recompute of all workers.")
    fun delete(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?) = rules.delete(id, reason)
}
