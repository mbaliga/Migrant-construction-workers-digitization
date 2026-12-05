package org.bocw.shared.validation

import org.bocw.shared.text.TextNormalizer

/** Indian mobile number. [national] is 10 digits, [e164] is `+91XXXXXXXXXX`. toString is masked. */
class PhoneNumber internal constructor(val national: String) {
    val e164: String get() = "+91$national"
    val last4: String get() = national.takeLast(4)
    override fun toString(): String = "+91XXXXXX$last4"
    override fun equals(other: Any?): Boolean = other is PhoneNumber && other.national == national
    override fun hashCode(): Int = national.hashCode()
}

object Phone {
    private val SEPARATORS = setOf(' ', '-', '(', ')', '.')

    /** Accepts 10 digits, 0XXXXXXXXXX, 91XXXXXXXXXX, +91XXXXXXXXXX, 0091XXXXXXXXXX with spaces, dashes or brackets. */
    fun validate(raw: String?, field: String = "phone"): ValidationResult<PhoneNumber> {
        if (raw == null) return failure(field, "phone.format", "Phone number is not a valid Indian mobile number.")
        var text = TextNormalizer.compat(raw).trim().filterNot { it in SEPARATORS }
        val plus = text.startsWith("+")
        if (plus) text = text.substring(1)
        val digits = TextNormalizer.asciiDigits(text)
        if (digits.length != text.length || digits.isEmpty()) return failure(field, "phone.format", "Phone number must contain digits only.")
        val national = when {
            plus -> if (digits.length == 12 && digits.startsWith("91")) digits.substring(2) else null
            digits.length == 10 -> digits
            digits.length == 11 && digits.startsWith("0") -> digits.substring(1)
            digits.length == 12 && digits.startsWith("91") -> digits.substring(2)
            digits.length == 14 && digits.startsWith("0091") -> digits.substring(4)
            else -> null
        } ?: return failure(field, "phone.length", "Phone number must be a 10-digit Indian mobile number.")
        if (national[0] !in '6'..'9') return failure(field, "phone.prefix", "Indian mobile numbers start with 6, 7, 8 or 9.")
        return ValidationResult.ok(PhoneNumber(national))
    }

    fun normaliseE164(raw: String?): String? = validate(raw).value?.e164

    /** Input for `phone_bidx`: the E.164 form, or null when the number is invalid. */
    fun forBlindIndex(raw: String?): String? = normaliseE164(raw)

    private fun failure(field: String, code: String, message: String): ValidationResult<PhoneNumber> =
        ValidationResult.failure(ValidationIssue.error(field, code, message))
}
