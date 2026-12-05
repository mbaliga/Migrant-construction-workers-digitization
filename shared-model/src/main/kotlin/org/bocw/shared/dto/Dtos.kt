package org.bocw.shared.dto

import org.bocw.shared.date.LocalDate
import org.bocw.shared.enums.EligibilityState
import org.bocw.shared.enums.Role
import org.bocw.shared.validation.Severity
import org.bocw.shared.validation.ValidationIssue

/*
 * Minimal request/response shapes shared by the api and the Android apps. No annotations (serialisation is the
 * api's / app's concern); dates are shared-model LocalDate (ISO-8601 in JSON). None carry raw personal values
 * except where the field is the point of the request.
 */

/** Field-level error as returned in RFC 7807 problem bodies: never echoes the offending value. */
data class FieldErrorDto(val field: String, val code: String, val severity: Severity, val message: String) {
    companion object { fun from(i: ValidationIssue) = FieldErrorDto(i.field, i.code, i.severity, i.message) }
}

data class ProblemDto(
    val type: String,
    val title: String,
    val status: Int,
    val code: String,
    val requestId: String,
    val detail: String? = null,
    val errors: List<FieldErrorDto> = emptyList(),
)

data class TokenResponse(val accessToken: String, val expiresInSeconds: Long, val role: Role, val tokenType: String = "Bearer")

data class OtpRequest(val phone: String)
data class OtpVerifyRequest(val phone: String, val code: String)

/** One row of `GET /v1/me/schemes`. */
data class SchemeEligibilityDto(
    val schemeCode: String,
    val nameEn: String,
    val state: EligibilityState,
    val unlocksOn: LocalDate? = null,
    val reason: String? = null,
)

/** Response of `POST /v1/enrollments/{id}/receipt`. */
data class ReceiptResponse(val enrollmentId: String, val acknowledgementNo: String?, val smsQueued: Boolean)

data class ValidationResponse(val valid: Boolean, val issues: List<FieldErrorDto>) {
    companion object {
        fun of(issues: List<ValidationIssue>) =
            ValidationResponse(issues.none { it.severity == Severity.ERROR }, issues.map(FieldErrorDto::from))
    }
}
