package org.bocw.shared.text

/**
 * Text normalisation shared by every platform so blind-index inputs are byte-identical on server and devices.
 *
 * kotlin-stdlib has no Unicode normaliser, so [compat] implements the practical subset of NFKC that matters for
 * form input: full-width/half-width forms, exotic spaces, ligatures and invisible format characters. It does NOT
 * compose/decompose accents (OCR and keyboards already emit composed Latin and Telugu text).
 * The api MUST use these functions (not java.text.Normalizer) when computing `_bidx` hashes.
 */
object TextNormalizer {
    private val LIGATURES = mapOf(
        'ﬀ' to "ff", 'ﬁ' to "fi", 'ﬂ' to "fl", 'ﬃ' to "ffi", 'ﬄ' to "ffl", 'ﬆ' to "st",
        'Ω' to "ω", 'K' to "K", 'Å' to "Å",
    )

    /** NFKC subset: see class doc. */
    fun compat(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text) {
            val code = c.code
            when {
                code in 0xFF01..0xFF5E -> sb.append((code - 0xFEE0).toChar()) // full-width ASCII
                code == 0x3000 || code == 0x00A0 || code in 0x2000..0x200A || code == 0x202F || code == 0x205F ||
                    code == 0x2028 || code == 0x2029 || code == 0x0085 -> sb.append(' ')
                code == 0x200B || code == 0x200C || code == 0x200D || code == 0x2060 || code == 0xFEFF ||
                    code == 0x00AD -> Unit // zero-width / soft hyphen
                c in LIGATURES -> sb.append(LIGATURES.getValue(c))
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /** Letters, digits and combining marks (Telugu vowel signs and viramas are marks, not letters). */
    fun isWordChar(c: Char): Boolean =
        c.isLetterOrDigit() || c.category == CharCategory.NON_SPACING_MARK ||
            c.category == CharCategory.COMBINING_SPACING_MARK || c.category == CharCategory.ENCLOSING_MARK

    /** compat + lowercase, every non-word run becomes one space, trimmed. Used as a lookup key for synonyms. */
    fun lookupKey(text: String): String {
        val sb = StringBuilder(text.length)
        var pendingSpace = false
        for (c in compat(text).lowercase()) {
            if (isWordChar(c)) {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                sb.append(c)
            } else {
                pendingSpace = true
            }
        }
        return sb.toString()
    }

    /** Collapse runs of whitespace to one space and trim; keeps case and punctuation (for stored display text). */
    fun collapseWhitespace(text: String): String = compat(text).trim().replace(WHITESPACE, " ")

    private val WHITESPACE = Regex("\\s+")

    private val HONORIFICS = setOf(
        "mr", "mrs", "ms", "miss", "mister", "dr", "late", "shri", "shree", "sri", "sree", "shrimati", "srimati",
        "srimathi", "smt", "smti", "kumari", "kum", "km",
        "శ్రీ", // sri (Telugu)
        "శ్రీమతి", // srimathi
        "కుమారి", // kumari
    )
    private val TRAILING_HONORIFICS = setOf("garu", "గారు")

    /**
     * Input for the `name_bidx` HMAC: compat, lowercase, punctuation removed, whitespace collapsed, leading
     * honorifics (Sri, Smt, Mr, ...) and a trailing "garu" removed. A name that is only an honorific is kept.
     */
    fun nameForBlindIndex(name: String): String {
        val tokens = lookupKey(name).split(' ').filter { it.isNotEmpty() }.toMutableList()
        while (tokens.size > 1 && tokens.first() in HONORIFICS) tokens.removeAt(0)
        if (tokens.size > 1 && tokens.last() in TRAILING_HONORIFICS) tokens.removeAt(tokens.lastIndex)
        return tokens.joinToString(" ")
    }

    /** Alphanumerics only, upper-cased: ration card numbers, vehicle-style ids, IFSC. */
    fun alnumUpper(text: String): String {
        val sb = StringBuilder()
        for (c in compat(text)) if (c.isLetterOrDigit()) sb.append(c)
        return sb.toString().uppercase()
    }

    /** Unicode decimal digits (Latin, Telugu, Devanagari, ...) mapped to ASCII; everything else dropped. */
    fun asciiDigits(text: String): String {
        val sb = StringBuilder()
        for (c in compat(text)) c.digitToIntOrNull()?.let { sb.append(('0'.code + it).toChar()) }
        return sb.toString()
    }

    /** Ration card number as hashed: [alnumUpper]. */
    fun rationCardForBlindIndex(raw: String): String = alnumUpper(raw)

    /** Generic free-text token (e.g. voter id, UAN) as hashed. */
    fun tokenForBlindIndex(raw: String): String = alnumUpper(raw)
}
