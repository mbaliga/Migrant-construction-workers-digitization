package org.bocw.platform.common.logging

/**
 * Masks personal data in free text before it is written to a log. Defence in depth: the code must not log personal data in
 * the first place; this catches accidents (exception messages, library logs, key=value dumps).
 *
 * Order matters: tokens and key=value pairs first, then emails, Aadhaar, phones, long digit runs, base64 blobs.
 */
object LogScrubber {
    const val REDACTED = "[REDACTED]"
    /** Base64/hex-like runs of at least this many characters are treated as blobs (keys, scans, ciphertext). */
    const val BLOB_MIN_CHARS = 64

    /** Key tokens whose values are always masked (compared case-insensitively on `_`, `-`, `.`, camelCase tokens). */
    private val SENSITIVE_TOKENS = setOf(
        "aadhaar", "aadhar", "uid", "phone", "mobile", "msisdn", "name", "fullname", "firstname", "lastname", "username",
        "dob", "birth", "birthdate", "address", "addr", "email", "mail", "social", "category", "caste", "religion",
        "father", "husband", "spouse", "guardian", "nominee", "account", "acct", "ifsc", "ration", "voter", "uan", "pan",
        "password", "passwd", "pwd", "pin", "otp", "secret", "token", "apikey", "authorization", "auth", "cookie",
        "credential", "credentials", "ciphertext", "transcript", "photo",
    )
    /** Keys that contain a sensitive token but are not personal. */
    private val SAFE_KEYS = setOf(
        "logger_name", "hostname", "host_name", "class_name", "classname", "file_name", "filename", "thread_name",
        "application_name", "spring.application.name", "bucket_name", "schema_name", "table_name", "column_name",
        "entity_name", "action_name", "kind_name", "token_type", "name_bidx", "category_count",
    )

    private val CAMEL = Regex("(?<=[a-z0-9])(?=[A-Z])")
    private val KEY_SPLIT = Regex("[^A-Za-z0-9]+")

    private val BEARER = Regex("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{6,}")
    private val JWT = Regex("\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*")
    private val KEY_VALUE = Regex(
        "([\"']?)([A-Za-z][A-Za-z0-9_.\\-]*)\\1(\\s*[:=]\\s*)((?:(?:Bearer|Basic)\\s+)?(?:\\[REDACTED\\]|\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[^\\s,;&}\\])\"']+))",
    )
    private val EMAIL = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9\\-]+(?:\\.[A-Za-z0-9\\-]+)*\\.[A-Za-z]{2,}")
    // Digit runs must not touch letters/hyphens so UUID segments and ids stay readable.
    private const val NB = "(?<![\\p{L}\\p{N}_-])"
    private const val NA = "(?![\\p{L}\\p{N}_-])"
    private val AADHAAR = Regex("$NB\\p{Nd}{4}[\\s-]?\\p{Nd}{4}[\\s-]?\\p{Nd}{4}$NA")
    private val PHONE = Regex("$NB(?:(?:\\+|00)\\s?91[\\s-]?|91[\\s-]?|0)?[6-9]\\p{Nd}{4}[\\s-]?\\p{Nd}{5}$NA")
    private val PHONE_INTL = Regex("(?<![\\p{L}\\p{N}_-])(?:\\+|00)\\s?91[\\s-]?\\(?[6-9]\\p{Nd}{1,4}\\)?[\\s-]?\\p{Nd}{3,5}[\\s-]?\\p{Nd}{0,5}$NA")
    private val LONG_DIGITS = Regex("$NB\\p{Nd}{9,}$NA")
    private val BLOB = Regex("(?<![A-Za-z0-9+/=_-])[A-Za-z0-9+/_-]{$BLOB_MIN_CHARS,}={0,2}")

    fun scrub(text: String?): String? {
        if (text.isNullOrEmpty()) return text
        var s: String = text
        s = BEARER.replace(s) { "${it.groupValues[1]} $REDACTED" }
        s = JWT.replace(s, REDACTED)
        s = KEY_VALUE.replace(s) { m ->
            if (isSensitiveKey(m.groupValues[2])) "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[1]}${m.groupValues[3]}$REDACTED" else m.value
        }
        s = EMAIL.replace(s, "[EMAIL]")
        s = AADHAAR.replace(s, "[AADHAAR]")
        s = PHONE_INTL.replace(s, "[PHONE]")
        s = PHONE.replace(s, "[PHONE]")
        s = LONG_DIGITS.replace(s, "[NUMBER]")
        s = BLOB.replace(s, "[BLOB]")
        return s
    }

    /** True when a field/key name denotes personal or secret data (used by the JSON layout for structured fields too). */
    fun isSensitiveKey(key: String): Boolean {
        val lower = key.lowercase()
        if (lower in SAFE_KEYS) return false
        val tokens = CAMEL.split(key).flatMap { KEY_SPLIT.split(it) }.map { it.lowercase() }.filter { it.isNotEmpty() }
        if (tokens.any { it in SENSITIVE_TOKENS }) return true
        // run-together names: fullname, workername, phoneno, aadhaarref ...
        return SENSITIVE_PREFIXES.any { lower.contains(it) } && lower !in SAFE_KEYS
    }

    private val SENSITIVE_PREFIXES = listOf("aadhaar", "aadhar", "phone", "mobile", "password", "secret", "fullname", "socialcategory", "dateofbirth")
}
