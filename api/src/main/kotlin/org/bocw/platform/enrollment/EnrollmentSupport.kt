package org.bocw.platform.enrollment

import java.time.Clock
import java.time.ZoneId
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.Role
import org.bocw.platform.identity.PhoneMask
import org.bocw.shared.validation.ValidationIssue
import org.springframework.http.HttpStatus

/** Business dates (declaration, enrolment, renewal) are calendar dates in India. */
object Biz {
    val IST: ZoneId = ZoneId.of("Asia/Kolkata")

    fun today(clock: Clock): org.bocw.shared.date.LocalDate = java.time.LocalDate.ofInstant(clock.instant(), IST).toShared()
    fun todayJava(clock: Clock): java.time.LocalDate = java.time.LocalDate.ofInstant(clock.instant(), IST)
}

fun java.time.LocalDate.toShared() = org.bocw.shared.date.LocalDate(year, monthValue, dayOfMonth)
fun org.bocw.shared.date.LocalDate.toJava(): java.time.LocalDate = java.time.LocalDate.of(year, month, day)

object Masking {
    /** "Test Worker One" -> "T*** W*** O***" (initial of each part only). */
    fun name(name: String): String = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        .joinToString(" ") { String(Character.toChars(it.codePointAt(0))) + "***" }.ifEmpty { "***" }

    fun phone(e164: String): String = PhoneMask.mask(e164)
    fun tail(value: String, keep: Int = 4): String = "*".repeat((value.length - keep).coerceAtLeast(4)) + value.takeLast(keep)
}

/** How much personal data the caller may see in a response. */
enum class PiiLevel { FULL, MASKED }

object PiiAccess {
    const val REASON_MIN = 3
    const val REASON_MAX = 200

    /**
     * Field techs (who captured the data) and workers (their own record, RLS) see their data in full. Admins see masked values unless
     * they pass a `reason` AND hold `view_pii`: that unmasked read is audit logged with the reason by the caller.
     */
    fun level(actor: AuthenticatedPrincipal, reason: String?): PiiLevel = when (actor.role) {
        Role.WORKER, Role.FIELD_TECH, Role.SYSTEM -> PiiLevel.FULL
        else -> if (reason.isNullOrBlank()) PiiLevel.MASKED else {
            if (Perms.VIEW_PII !in actor.perms) throw ForbiddenException("Permission required", "view_pii_required")
            if (reason.trim().length !in REASON_MIN..REASON_MAX) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed",
                mapOf("errors" to listOf(mapOf("field" to "reason", "code" to "reason.invalid"))))
            PiiLevel.FULL
        }
    }

    fun requireReason(reason: String?): String {
        val r = reason?.trim().orEmpty()
        if (r.length !in REASON_MIN..REASON_MAX) throw validation("reason", "reason.required")
        return r
    }

    fun validation(field: String, code: String) = ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed",
        mapOf("errors" to listOf(mapOf("field" to field, "code" to code))))
}

/** 422 problem+json with every ERROR finding listed (field + code + generic message) and the warnings next to them. */
fun validationFailed(issues: List<ValidationIssue>): ApiException {
    val errors = issues.filter { it.severity == org.bocw.shared.validation.Severity.ERROR }.map { IssueDto.of(it) }
    val warnings = issues.filter { it.severity == org.bocw.shared.validation.Severity.WARNING }.map { IssueDto.of(it) }
    return ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors, "warnings" to warnings))
}

/** 422 `consent_required`: activation without the worker's own enrollment and benefit_tracking consents. */
fun consentRequired(missing: List<String>) = ApiException(
    HttpStatus.UNPROCESSABLE_ENTITY, "consent_required", "The worker needs enrollment and benefit_tracking consent before becoming active",
    mapOf("missing_purposes" to missing),
)
