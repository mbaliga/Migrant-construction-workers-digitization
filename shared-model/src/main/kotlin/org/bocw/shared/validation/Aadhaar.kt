package org.bocw.shared.validation

import org.bocw.shared.text.TextNormalizer

/** A checksum-valid Aadhaar number. toString never prints the digits. */
class AadhaarNumber internal constructor(val digits: String) {
    val last4: String get() = digits.takeLast(4)
    val masked: String get() = Aadhaar.MASK + last4
    override fun toString(): String = masked
    override fun equals(other: Any?): Boolean = other is AadhaarNumber && other.digits == digits
    override fun hashCode(): Int = digits.hashCode()
}

object Aadhaar {
    const val MASK = "XXXX XXXX "

    /** Strips spaces/hyphens and maps Indic digits to ASCII; null when other characters remain. */
    fun clean(raw: String): String? {
        val compact = TextNormalizer.compat(raw).filterNot { it == ' ' || it == '-' }
        val digits = TextNormalizer.asciiDigits(compact)
        return if (digits.length == compact.length) digits else null
    }

    fun validate(raw: String?, field: String = "aadhaar_no"): ValidationResult<AadhaarNumber> {
        val digits = raw?.let(::clean)
            ?: return ValidationResult.failure(ValidationIssue.error(field, "aadhaar.non_digit", "Aadhaar must contain digits only."))
        if (digits.length != 12) {
            return ValidationResult.failure(ValidationIssue.error(field, "aadhaar.length", "Aadhaar must have 12 digits."))
        }
        if (digits[0] == '0' || digits[0] == '1') {
            return ValidationResult.failure(ValidationIssue.error(field, "aadhaar.first_digit", "Aadhaar cannot start with 0 or 1."))
        }
        if (!Verhoeff.isValid(digits)) {
            return ValidationResult.failure(ValidationIssue.error(field, "aadhaar.checksum", "Aadhaar checksum does not match."))
        }
        return ValidationResult.ok(AadhaarNumber(digits))
    }

    fun isValid(raw: String?): Boolean = validate(raw).isValid

    /** Last four digits of a well-formed number (any 12 digits), else null. */
    fun last4(raw: String): String? = clean(raw)?.takeIf { it.length == 12 }?.takeLast(4)

    /** `XXXX XXXX 1234`, or null unless [raw] is 12 digits. Use for every screen and log line. */
    fun mask(raw: String): String? = last4(raw)?.let { MASK + it }

    /** Normalised input for the (restricted) Aadhaar reference: digits only. */
    fun normalise(raw: String): String? = clean(raw)?.takeIf { it.length == 12 }
}
