package org.bocw.platform.eligibility

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.ontology.OntologyModel
import org.bocw.platform.ontology.OntologyService
import org.bocw.platform.ontology.Privacy
import org.bocw.platform.ontology.TermKind
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ExplanationStepView(
    @field:Schema(description = "Check: rule_in_force | registration | registration_valid | subject | condition | condition_<key> | age_limit | waiting_period | membership_years | claim_limit | outcome") val step: String,
    @field:Schema(description = "The check's name in the response language (SKOS bocw:ExplanationStepScheme)") val stepLabel: String,
    @field:Schema(description = "IRI of the ontology term the check is about (class, property or concept)") val conceptIri: String,
    val conceptLabel: String?,
    @field:Schema(description = "SKOS concept code of bocw:ReasonCodeScheme (stable; `withheld` when the check uses sensitive data)") val reasonCode: String,
    val reasonIri: String?,
    @field:Schema(description = "Plain-language sentence for the reason, in the response language; engine reason codes are also voice phrases `reason.<code>`") val reasonLabel: String?,
    @field:Schema(description = "met | not_met | pending | future | unknown | not_applicable | withheld; for the outcome step the engine state") val valueClass: String,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SchemeExplanation(
    val schemeCode: String,
    @field:Schema(description = "Scheme name in the response language (`names_i18n`), English otherwise") val schemeName: String,
    @field:Schema(description = "active | unlocks_on | not_eligible | claimed (evaluated live for today)") val state: String,
    val reasonCode: String,
    @field:Schema(description = "Language of the labels: the first of `lang` / Accept-Language among en, te, hi") val language: String,
    val ontologyVersion: String,
    val steps: List<ExplanationStepView>,
)

/**
 * "Why is this scheme (not) available?": the [EligibilityEngine] trace of the winning rule ([SchemeOutcome.steps]) mapped onto ontology terms
 * and localised through SKOS labels. No values and no personal data: steps say which check, about which concept, and its class (met / not_met
 * / future ...). Checks whose concept is a pii / restricted property (e.g. a dependant's disability) are `withheld` for staff.
 */
@Service
class SchemeExplanationService(
    private val recompute: EligibilityRecomputeService,
    private val schemes: SchemesService,
    private val ontology: OntologyService,
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val mapper: ObjectMapper,
) {
    companion object {
        val LANGUAGES = setOf("en", "te", "hi")
        val CODE = Regex("^[A-Z][A-Z0-9_]{1,40}$")
    }

    fun mine(code: String, lang: String?, acceptLanguage: String?): SchemeExplanation {
        val actor = CurrentActor.require(Role.WORKER)
        return explain(actor.subject, code, lang, acceptLanguage, staff = false)
    }

    fun forWorker(workerId: UUID, code: String, lang: String?, acceptLanguage: String?): SchemeExplanation {
        CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR, Role.FIELD_TECH)
        val out = explain(workerId, code, lang, acceptLanguage, staff = true)
        audit.record("worker.scheme.explanation", "worker", workerId, detail = mapOf("scheme" to out.schemeCode, "state" to out.state))
        return out
    }

    private fun explain(workerId: UUID, rawCode: String, lang: String?, acceptLanguage: String?, staff: Boolean): SchemeExplanation {
        val code = rawCode.trim().uppercase()
        if (!CODE.matches(code)) throw NotFoundException("Scheme not found", "scheme_not_found")
        val langs = (listOfNotNull(lang?.trim()?.lowercase()) + schemes.languages(acceptLanguage)).filter { it in LANGUAGES }.distinct()
        val language = langs.firstOrNull() ?: "en"
        val (outcome, names) = tx.runAsCurrent {
            val scheme = named.query("SELECT name_en, names_i18n::text FROM scheme WHERE code = :c AND deleted_at IS NULL", mapOf("c" to code)) { rs, _ -> rs.getString(1) to rs.getString(2) }
                .firstOrNull() ?: throw NotFoundException("Scheme not found", "scheme_not_found")
            val outcomes = recompute.evaluateAsOf(workerId, recompute.today()) ?: throw NotFoundException("Worker not found", "worker_not_found")
            (outcomes.firstOrNull { it.schemeCode == code } ?: throw NotFoundException("Scheme not found", "scheme_not_found")) to scheme
        }
        val m = ontology.model
        val steps = outcome.steps.map { view(it, m, listOf(language), staff) }
        val name = SchemeNames.localise(names.first, names.second?.let { mapper.readTree(it) }, listOf(language))
        return SchemeExplanation(outcome.schemeCode, name, outcome.state.wire, outcome.reasonCode, language, m.versionIri, steps)
    }

    private fun view(s: EngineStep, m: OntologyModel, langs: List<String>, staff: Boolean): ExplanationStepView {
        val concept = m.local(s.subject)
        val sensitive = staff && concept?.kind == TermKind.DATA_PROPERTY && concept.privacy.let { it == Privacy.PII || it == Privacy.RESTRICTED }
        val reasonCode = if (sensitive) "withheld" else s.reasonCode
        val reason = m.concept("ReasonCodeScheme", reasonCode)
        val stepConcept = m.concept("ExplanationStepScheme", s.step)
        return ExplanationStepView(
            step = s.step,
            stepLabel = stepConcept?.label(langs) ?: s.step,
            conceptIri = concept?.iri ?: m.iriOf(s.subject),
            conceptLabel = concept?.label(langs),
            reasonCode = reasonCode,
            reasonIri = reason?.iri,
            reasonLabel = reason?.label(langs),
            valueClass = if (sensitive) "withheld" else s.valueClass,
        )
    }
}

@RestController
@Tag(name = "Eligibility", description = "Scheme eligibility computed from rules stored as data; PLACEHOLDER amounts until the NGO verifies them.")
@SecurityRequirement(name = "bearerAuth")
class SchemeExplanationController(private val explanations: SchemeExplanationService) {

    @GetMapping("/v1/me/schemes/{code}/explanation")
    @Operation(
        summary = "Why a scheme is (not) available to me",
        description = "Runs the eligibility engine for today and returns the checks of the deciding rule in order: `[{step, concept_iri, reason_code, value_class}]` " +
            "plus labels in the requested language (`lang` or Accept-Language: en, te, hi) taken from the ontology's SKOS labels. No values and no personal data. " +
            "Engine reason codes are also voice phrases `reason.<code>` (the ontology binds them), so the app can play them. 404 `scheme_not_found` for an unknown code.",
    )
    fun mine(
        @PathVariable code: String,
        @Parameter(description = "en | te | hi; overrides Accept-Language") @RequestParam("lang", required = false) lang: String?,
        @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) acceptLanguage: String?,
    ): SchemeExplanation = explanations.mine(code, lang, acceptLanguage)

    @GetMapping("/v1/workers/{id}/schemes/{code}/explanation")
    @Operation(
        summary = "Why a scheme is (not) available to a worker (staff)",
        description = "Same as /v1/me/schemes/{code}/explanation for a worker the caller can see (region scoped by RLS; 404 otherwise). " +
            "Checks about sensitive data (pii / restricted ontology properties such as a dependant's disability) are returned as `withheld`. Audit logged.",
    )
    fun forWorker(
        @PathVariable id: UUID,
        @PathVariable code: String,
        @Parameter(description = "en | te | hi; overrides Accept-Language") @RequestParam("lang", required = false) lang: String?,
        @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) acceptLanguage: String?,
    ): SchemeExplanation = explanations.forWorker(id, code, lang, acceptLanguage)
}
