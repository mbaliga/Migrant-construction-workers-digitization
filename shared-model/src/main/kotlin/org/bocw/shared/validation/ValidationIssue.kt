package org.bocw.shared.validation

enum class Severity { ERROR, WARNING }

/**
 * One finding. [field] is a path such as `worker.aadhaar_no` or `nominees[0].share_percent`; [code] is a stable
 * machine-readable id (`aadhaar.checksum`). [message] is generic text and NEVER contains the offending value.
 */
data class ValidationIssue(
    val field: String,
    val code: String,
    val severity: Severity,
    val message: String,
) {
    companion object {
        fun error(field: String, code: String, message: String) = ValidationIssue(field, code, Severity.ERROR, message)
        fun warning(field: String, code: String, message: String) = ValidationIssue(field, code, Severity.WARNING, message)
    }
}

/** Outcome of a validator: a parsed/normalised [value] (null when it has errors) plus all issues. */
data class ValidationResult<out T>(val value: T?, val issues: List<ValidationIssue> = emptyList()) {
    val errors: List<ValidationIssue> get() = issues.filter { it.severity == Severity.ERROR }
    val warnings: List<ValidationIssue> get() = issues.filter { it.severity == Severity.WARNING }
    val isValid: Boolean get() = issues.none { it.severity == Severity.ERROR }

    companion object {
        fun <T> ok(value: T, warnings: List<ValidationIssue> = emptyList()) = ValidationResult(value, warnings)
        fun <T> failure(vararg issues: ValidationIssue): ValidationResult<T> = ValidationResult(null, issues.toList())
        fun <T> failure(issues: List<ValidationIssue>): ValidationResult<T> = ValidationResult(null, issues)
    }
}

fun List<ValidationIssue>.hasErrors(): Boolean = any { it.severity == Severity.ERROR }
