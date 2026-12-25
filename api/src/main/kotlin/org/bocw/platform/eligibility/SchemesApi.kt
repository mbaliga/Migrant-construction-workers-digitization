package org.bocw.platform.eligibility

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.Biz
import org.bocw.platform.enrollment.Masking
import org.bocw.platform.enrollment.PiiAccess
import org.bocw.platform.enrollment.PiiLevel
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class NomineeDisplay(val name: String, val relation: String, val sharePercent: BigDecimal)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SchemeChip(
    val schemeCode: String,
    @field:Schema(description = "Name in the requested language (Accept-Language, `names_i18n`), English otherwise") val name: String,
    @field:Schema(description = "cash | insurance | in-kind") val benefitType: String?,
    val amountInr: Int?,
    @field:Schema(description = "true until the NGO verified the amount against the board notification") val amountIsPlaceholder: Boolean,
    @field:Schema(description = "true while the scheme and its rules still await NGO verification (PLACEHOLDER)") val needsVerification: Boolean,
    @field:Schema(description = "active | unlocks_on | claim_in_progress | renewal_due | not_eligible | claimed") val stateChip: String,
    @field:Schema(description = "The stored engine state: active | unlocks_on | not_eligible | claimed") val state: String,
    val unlocksOn: LocalDate?,
    @field:Schema(description = "Plain English explanation; `reason_code` is the stable code to localise it") val reason: String,
    val reasonCode: String?,
    val claimInProgress: Boolean,
    @field:Schema(description = "true when the registration ends within 30 days (renewal_due_on <= today <= valid_until)") val renewalDue: Boolean,
    val renewalDueOn: LocalDate?,
    val validUntil: LocalDate?,
    @field:Schema(description = "Only for nominee benefits (death benefit): who the money goes to. Audit logged because it is personal data.") val nomineeDisplay: List<NomineeDisplay>?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminEligibilityItem(
    val schemeCode: String, val state: String, val unlocksOn: LocalDate?, val reason: String, val reasonCode: String, val ruleId: UUID?, val validUntil: LocalDate?, val renewalDueOn: LocalDate?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminEligibilityResponse(@field:Schema(description = "The evaluated date") val asOf: LocalDate, val schemes: List<AdminEligibilityItem>)

/**
 * "My schemes": the worker's home screen. One indexed lookup of the precomputed `eligibility` rows joined to `scheme`: the rule engine never runs per request.
 * The chip (`state_chip`) is derived at read time from the stored state, today's date and any open claim, so it stays right between nightly runs:
 *   claim_in_progress (a draft/filed/under_review claim exists) > renewal_due (active, registration ends within 30 days, no renewal on its way) > the stored state.
 *   A stored `unlocks_on` whose date has passed shows as `active` until the nightly job confirms it.
 * ETag = hash of the response; `If-None-Match` answers 304 before any personal data is decrypted (and before the audit entry).
 */
@Service
class SchemesService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val columns: EncryptedColumns,
    private val audit: AuditService,
    private val clock: Clock,
    private val mapper: ObjectMapper,
) {
    private class Row(
        val code: String, val nameEn: String, val i18n: JsonNode?, val benefitType: String?, val amount: Int?, val amountVerified: Boolean, val needsVerification: Boolean,
        val state: String, val unlocksOn: LocalDate?, val reason: String, val reasonCode: String?, val renewalDueOn: LocalDate?, val validUntil: LocalDate?, val claimOpen: Boolean,
        val forNominee: Boolean, val version: Int, val formWaiting: Boolean,
    )

    private class NomRow(val id: UUID, val enc: ByteArray, val relation: String, val share: BigDecimal, val version: Int)

    private fun rows(workerId: UUID): List<Row> = named.query(
        """SELECT s.code, s.name_en, s.names_i18n::text, s.benefit_type, s.amount_inr, s.amount_verified, s.needs_verification,
                  e.state, e.unlocks_on, e.reason, e.reason_code, e.renewal_due_on, e.valid_until,
                  EXISTS (SELECT 1 FROM claim c WHERE c.worker_id = e.worker_id AND c.scheme_id = e.scheme_id AND c.status IN ('draft', 'filed', 'under_review') AND c.deleted_at IS NULL),
                  EXISTS (SELECT 1 FROM scheme_rule r WHERE r.scheme_id = s.id AND r.applies_to = 'nominee' AND r.deleted_at IS NULL),
                  e.version,
                  EXISTS (SELECT 1 FROM enrollment en WHERE en.worker_id = e.worker_id AND en.status IN ('captured', 'submitted') AND en.deleted_at IS NULL)
             FROM eligibility e JOIN scheme s ON s.id = e.scheme_id
            WHERE e.worker_id = :w AND s.deleted_at IS NULL ORDER BY s.sort_order, s.code""",
        mapOf("w" to workerId),
    ) { rs, _ ->
        Row(
            rs.getString(1), rs.getString(2), rs.getString(3)?.let { mapper.readTree(it) }, rs.getString(4), rs.getInt(5).takeUnless { rs.wasNull() }, rs.getBoolean(6), rs.getBoolean(7),
            rs.getString(8), rs.getDate(9)?.toLocalDate(), rs.getString(10) ?: "", rs.getString(11), rs.getDate(12)?.toLocalDate(), rs.getDate(13)?.toLocalDate(), rs.getBoolean(14), rs.getBoolean(15), rs.getInt(16), rs.getBoolean(17),
        )
    }

    private fun nomineeRows(workerId: UUID): List<NomRow> = named.query(
        "SELECT id, full_name_enc, relation, share_percent, version FROM nominee WHERE worker_id = :w AND deleted_at IS NULL ORDER BY created_at, id", mapOf("w" to workerId),
    ) { rs, _ -> NomRow(rs.getObject(1, UUID::class.java), rs.getBytes(2), rs.getString(3), rs.getBigDecimal(4), rs.getInt(5)) }

    /** The caller's language preferences from `Accept-Language`, simple codes only (te, hi, en, ...), best first. */
    fun languages(acceptLanguage: String?): List<String> {
        if (acceptLanguage.isNullOrBlank()) return emptyList()
        return runCatching { Locale.LanguageRange.parse(acceptLanguage) }.getOrDefault(emptyList())
            .sortedByDescending { it.weight }.map { it.range.lowercase().substringBefore('-') }.filter { it != "*" }.distinct()
    }

    private fun chipOf(r: Row, today: LocalDate): String {
        val effective = if (r.state == "unlocks_on" && r.unlocksOn != null && r.unlocksOn <= today) "active" else r.state
        return when {
            r.claimOpen -> "claim_in_progress"
            effective == "active" && renewalDue(r, today) -> "renewal_due"
            else -> effective
        }
    }

    /** Nobody is told to renew while their renewal is with us or with the board. */
    private fun renewalDue(r: Row, today: LocalDate) = !r.formWaiting && r.renewalDueOn != null && r.validUntil != null && r.renewalDueOn <= today && today <= r.validUntil

    /**
     * Builds the response for [workerId] inside a transaction whose RLS context may read the worker. [level] decides how nominee names are shown.
     * Returns the etag together with a lazy body so a matching If-None-Match skips the decryption.
     */
    private fun build(workerId: UUID, acceptLanguage: String?, level: PiiLevel, ifNoneMatch: String?, auditAction: String, reason: String?, staff: Boolean): ResponseEntity<List<SchemeChip>> {
        val langs = languages(acceptLanguage)
        val today = Biz.todayJava(clock)
        val (rows, noms) = tx.runAsCurrent {
            val r = rows(workerId)
            val n = if (r.any { it.forNominee }) nomineeRows(workerId) else emptyList()
            r to n
        }
        val etag = etagOf(rows, noms, langs, today, level)
        val cc = CacheControl.noCache().cachePrivate()
        if (ifNoneMatch != null && ifNoneMatch.split(',').map { it.trim().removePrefix("W/") }.any { it == etag }) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(etag).cacheControl(cc).header(HttpHeaders.VARY, "Accept-Language, Authorization").build()
        }
        val display: List<NomineeDisplay>? = if (noms.isEmpty()) null else noms.map {
            val name = runCatching { columns.forRow("nominee", it.id, workerId).dec("full_name_enc", it.enc) }.getOrNull() ?: "-"
            NomineeDisplay(if (level == PiiLevel.FULL) name else Masking.name(name), it.relation, it.share)
        }
        val chips = rows.map { r -> chip(r, today, langs, if (r.forNominee) display else null) }
        // reading a nominee's name is a read of personal data; staff reads are always logged. A worker reading their own non-personal
        // eligibility is not (it would put every home-screen load behind the single audit hash chain).
        if (display != null && chips.any { it.nomineeDisplay != null }) audit.record(auditAction, "worker", workerId, reason, mapOf("nominees" to display.size.toString(), "pii" to level.name.lowercase()))
        else if (staff) audit.record(auditAction, "worker", workerId, reason, mapOf("schemes" to chips.size.toString()))
        return ResponseEntity.ok().eTag(etag).cacheControl(cc).header(HttpHeaders.VARY, "Accept-Language, Authorization").body(chips)
    }

    private fun chip(r: Row, today: LocalDate, langs: List<String>, display: List<NomineeDisplay>?) = SchemeChip(
        r.code, SchemeNames.localise(r.nameEn, r.i18n, langs), r.benefitType, r.amount, amountIsPlaceholder = !r.amountVerified, needsVerification = r.needsVerification,
        stateChip = chipOf(r, today), state = r.state, unlocksOn = r.unlocksOn, reason = r.reason, reasonCode = r.reasonCode, claimInProgress = r.claimOpen,
        renewalDue = renewalDue(r, today), renewalDueOn = r.renewalDueOn, validUntil = r.validUntil, nomineeDisplay = display,
    )

    /**
     * The same chips as `/v1/me/schemes` without nominee names (nothing is decrypted, nothing audited): the input of the voice module's
     * listen playlists. Runs in the caller's RLS context.
     */
    fun chipsWithoutNominees(workerId: UUID, langs: List<String>): List<SchemeChip> {
        val today = Biz.todayJava(clock)
        return tx.runAsCurrent { rows(workerId) }.map { chip(it, today, langs, null) }
    }

    private fun etagOf(rows: List<Row>, noms: List<NomRow>, langs: List<String>, today: LocalDate, level: PiiLevel): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun put(s: Any?) { md.update((s?.toString() ?: "~").toByteArray()); md.update(0) }
        put(today); put(level); langs.forEach(::put)
        rows.forEach { r -> put(r.code); put(r.version); put(r.claimOpen); put(r.formWaiting); put(r.amount); put(r.needsVerification); put(r.amountVerified); put(r.nameEn); put(r.i18n) }
        noms.forEach { put(it.id); put(it.version); put(it.share) }
        return "\"" + md.digest().take(12).joinToString("") { "%02x".format(it) } + "\""
    }

    /** `GET /v1/me/schemes`. */
    fun mine(acceptLanguage: String?, ifNoneMatch: String?): ResponseEntity<List<SchemeChip>> {
        val actor = CurrentActor.require(Role.WORKER)
        return build(actor.subject, acceptLanguage, PiiLevel.FULL, ifNoneMatch, "me.schemes.read", null, staff = false)
    }

    /** `GET /v1/workers/{id}/schemes` for staff: region scoped by RLS; nominee names masked for admins unless `reason` + `view_pii`. */
    fun forWorker(workerId: UUID, acceptLanguage: String?, ifNoneMatch: String?, reason: String?): ResponseEntity<List<SchemeChip>> {
        val actor = CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR, Role.FIELD_TECH)
        val level = PiiAccess.level(actor, reason)
        tx.runAsCurrent {
            if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to workerId), Int::class.java) == 0) throw NotFoundException("Worker not found", "worker_not_found")
        }
        return build(workerId, acceptLanguage, level, ifNoneMatch, "worker.schemes.read", reason?.trim()?.takeIf { it.isNotEmpty() }, staff = true)
    }
}

@RestController
@Tag(name = "Eligibility", description = "Scheme eligibility computed from rules stored as data; PLACEHOLDER amounts until the NGO verifies them.")
@SecurityRequirement(name = "bearerAuth")
class SchemesController(private val schemes: SchemesService, private val recompute: EligibilityRecomputeService, private val tx: RlsTransactions, private val audit: AuditService) {

    @GetMapping("/v1/me/schemes")
    @Operation(
        summary = "My schemes (worker home screen)",
        description = "Precomputed eligibility joined with the scheme: one indexed lookup, no rule evaluation per request. `state_chip`: active | unlocks_on | claim_in_progress | renewal_due | not_eligible | claimed. " +
            "`name` follows Accept-Language (te, hi, ... via `names_i18n`), English otherwise. `amount_is_placeholder` / `needs_verification` stay true until the NGO verified the scheme. " +
            "`nominee_display` (name, relation, share) is present only for nominee benefits (death benefit) and the read is audit logged. " +
            "Cache-Control private, no-cache with an ETag; send `If-None-Match` to get 304 with no body.",
    )
    fun mine(
        @Parameter(description = "Preferred languages, e.g. te,en;q=0.5") @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) acceptLanguage: String?,
        @RequestHeader(HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
    ): ResponseEntity<List<SchemeChip>> = schemes.mine(acceptLanguage, ifNoneMatch)

    @GetMapping("/v1/workers/{id}/schemes")
    @Operation(
        summary = "A worker's schemes (staff)",
        description = "Same content as /v1/me/schemes for a worker the caller can see (region scoped by RLS; 404 otherwise). Nominee names are masked for admins unless `reason` is given and the admin holds `view_pii`. Audit logged.",
    )
    fun forWorker(
        @PathVariable id: UUID,
        @RequestParam("reason", required = false) reason: String?,
        @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) acceptLanguage: String?,
        @RequestHeader(HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
    ): ResponseEntity<List<SchemeChip>> = schemes.forWorker(id, acceptLanguage, ifNoneMatch, reason)

    @GetMapping("/v1/admin/workers/{id}/eligibility")
    @Operation(
        summary = "Eligibility as of a date (admin)",
        description = "Runs the engine live for `as_of` (default today) with the rules in force on that date, e.g. the date of an accident. Uses the worker's CURRENT registration, family and claims data. " +
            "Nothing is stored. 404 for a worker outside the admin's region. Audit logged.",
    )
    fun asOf(
        @PathVariable id: UUID,
        @Parameter(description = "ISO date, default today (India)") @RequestParam("as_of", required = false) asOf: LocalDate?,
    ): AdminEligibilityResponse {
        val actor = CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val date = asOf ?: recompute.today()
        if (date.year !in 1990..2200) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to "as_of", "code" to "as_of.invalid"))))
        val out = tx.runAsCurrent { recompute.evaluateAsOf(id, date) } ?: throw NotFoundException("Worker not found", "worker_not_found")
        audit.record("worker.eligibility.as_of", "worker", id, null, mapOf("as_of" to date.toString(), "role" to actor.role.wire))
        return AdminEligibilityResponse(date, out.map { AdminEligibilityItem(it.schemeCode, it.state.wire, it.unlocksOn, it.reason, it.reasonCode, it.ruleId, it.validUntil, it.renewalDueOn) })
    }
}
