package org.bocw.shared.canonical

/** A parsed JSON value. Numbers keep their (normalised) decimal text, never a binary float. */
sealed interface Json {
    data class Obj(val fields: Map<String, Json>) : Json
    data class Arr(val items: List<Json>) : Json
    data class Str(val value: String) : Json
    /** [text] is the canonical decimal form (see [CanonicalJson.normalizeNumber]). */
    data class Num(val text: String) : Json
    data class Bool(val value: Boolean) : Json
    data object Null : Json
}

class CanonicalJsonException(message: String) : IllegalArgumentException(message)

/**
 * Canonical JSON for device-signed payloads (algorithm documented in docs/signing.md; the Android client must produce
 * byte-identical output). RFC 8785 (JCS) style:
 *  - UTF-8, no insignificant whitespace;
 *  - object members sorted by key, comparing UTF-16 code units (Kotlin `String.compareTo`); duplicate keys are rejected;
 *  - strings escaped as JSON.stringify does: `\"` `\\` `\b` `\f` `\n` `\r` `\t`, other control chars < 0x20 as lowercase `\u00xx`,
 *    everything else (including non-ASCII and `/`) literal;
 *  - numbers: plain decimal, see [normalizeNumber] (deliberate deviation from RFC 8785's ECMAScript double formatting so
 *    that no floating point is involved on either side).
 * Pure Kotlin stdlib so it can be reused unchanged by the Android apps.
 */
object CanonicalJson {
    const val MAX_DEPTH = 16
    private const val MAX_NUMBER_SHIFT = 400

    fun parse(text: String): Json = Parser(text).parseDocument()

    /** Parses [text] and writes its canonical form. */
    fun canonicalize(text: String): String = write(parse(text))

    fun canonicalBytes(text: String): ByteArray = canonicalize(text).encodeToByteArray()

    fun write(value: Json): String = StringBuilder().also { write(value, it) }.toString()

    fun writeBytes(value: Json): ByteArray = write(value).encodeToByteArray()

    private fun write(v: Json, out: StringBuilder) {
        when (v) {
            is Json.Null -> out.append("null")
            is Json.Bool -> out.append(if (v.value) "true" else "false")
            is Json.Num -> out.append(v.text)
            is Json.Str -> writeString(v.value, out)
            is Json.Arr -> {
                out.append('[')
                v.items.forEachIndexed { i, item -> if (i > 0) out.append(','); write(item, out) }
                out.append(']')
            }
            is Json.Obj -> {
                out.append('{')
                v.fields.keys.sorted().forEachIndexed { i, k ->
                    if (i > 0) out.append(',')
                    writeString(k, out); out.append(':'); write(v.fields.getValue(k), out)
                }
                out.append('}')
            }
        }
    }

    private const val HEX = "0123456789abcdef"

    private fun writeString(s: String, out: StringBuilder) {
        out.append('"')
        for (c in s) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c.code < 0x20 -> out.append("\\u00").append(HEX[c.code shr 4]).append(HEX[c.code and 0xF])
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    /**
     * Plain decimal form of a JSON number literal: no exponent, no '+', no leading zeros (except a single `0` before the
     * point), no trailing zeros in the fraction, no trailing `.`, and `-0` / `0.0` / `0e5` become `0`.
     * Examples: `17.3850` -> `17.385`, `1E2` -> `100`, `1.5e-3` -> `0.0015`, `-0.0` -> `0`, `100.00` -> `100`.
     */
    fun normalizeNumber(literal: String): String {
        var i = 0
        val negative = literal.startsWith("-")
        if (negative) i++
        val intStart = i
        while (i < literal.length && literal[i] in '0'..'9') i++
        val intPart = literal.substring(intStart, i)
        var fracPart = ""
        if (i < literal.length && literal[i] == '.') {
            i++
            val s = i
            while (i < literal.length && literal[i] in '0'..'9') i++
            fracPart = literal.substring(s, i)
        }
        var exp = 0
        if (i < literal.length && (literal[i] == 'e' || literal[i] == 'E')) {
            i++
            var expNeg = false
            if (i < literal.length && (literal[i] == '+' || literal[i] == '-')) { expNeg = literal[i] == '-'; i++ }
            val s = i
            while (i < literal.length && literal[i] in '0'..'9') i++
            val digits = literal.substring(s, i)
            if (digits.length > 4) throw CanonicalJsonException("number exponent out of range")
            exp = digits.toInt().let { if (expNeg) -it else it }
        }
        // value = 0.<digits> * 10^pointPos  (digits without leading/trailing zeros)
        var digits = intPart + fracPart
        var pointPos = intPart.length + exp
        val lead = digits.indexOfFirst { it != '0' }
        if (lead < 0) return "0"
        digits = digits.substring(lead).trimEnd('0')
        pointPos -= lead
        if (pointPos > MAX_NUMBER_SHIFT || pointPos < -MAX_NUMBER_SHIFT) throw CanonicalJsonException("number out of range")
        val body = when {
            pointPos <= 0 -> "0." + "0".repeat(-pointPos) + digits
            pointPos >= digits.length -> digits + "0".repeat(pointPos - digits.length)
            else -> digits.substring(0, pointPos) + "." + digits.substring(pointPos)
        }
        return if (negative) "-$body" else body
    }

    private class Parser(private val s: String) {
        private var pos = 0

        fun parseDocument(): Json {
            skipWs()
            val v = value(0)
            skipWs()
            if (pos != s.length) fail("trailing content")
            return v
        }

        private fun fail(msg: String): Nothing = throw CanonicalJsonException("invalid JSON: $msg at $pos")

        private fun skipWs() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) pos++
        }

        private fun value(depth: Int): Json {
            if (depth > MAX_DEPTH) fail("nesting too deep")
            if (pos >= s.length) fail("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> Json.Str(string())
                't' -> literal("true", Json.Bool(true))
                'f' -> literal("false", Json.Bool(false))
                'n' -> literal("null", Json.Null)
                else -> if (c == '-' || c in '0'..'9') number() else fail("unexpected character")
            }
        }

        private fun literal(word: String, v: Json): Json {
            if (!s.startsWith(word, pos)) fail("bad literal")
            pos += word.length
            return v
        }

        private fun obj(depth: Int): Json {
            pos++
            val fields = LinkedHashMap<String, Json>()
            skipWs()
            if (peek() == '}') { pos++; return Json.Obj(fields) }
            while (true) {
                skipWs()
                if (peek() != '"') fail("expected key")
                val k = string()
                skipWs()
                if (peek() != ':') fail("expected ':'")
                pos++
                skipWs()
                if (fields.containsKey(k)) fail("duplicate key")
                fields[k] = value(depth + 1)
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> { pos++; return Json.Obj(fields) }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun arr(depth: Int): Json {
            pos++
            val items = ArrayList<Json>()
            skipWs()
            if (peek() == ']') { pos++; return Json.Arr(items) }
            while (true) {
                skipWs()
                items += value(depth + 1)
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> { pos++; return Json.Arr(items) }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun peek(): Char = if (pos < s.length) s[pos] else fail("unexpected end")

        private fun string(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) fail("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString().also { checkSurrogates(it) }
                    c == '\\' -> {
                        if (pos >= s.length) fail("unterminated escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) fail("bad unicode escape")
                                var code = 0
                                for (k in 0 until 4) {
                                    val d = s[pos + k].digitToIntOrNull(16) ?: fail("bad unicode escape")
                                    code = code * 16 + d
                                }
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> fail("bad escape '$e'")
                        }
                    }
                    c.code < 0x20 -> fail("control character in string")
                    else -> sb.append(c)
                }
            }
        }

        private fun checkSurrogates(str: String) {
            var k = 0
            while (k < str.length) {
                val ch = str[k]
                if (ch.isHighSurrogate()) {
                    if (k + 1 >= str.length || !str[k + 1].isLowSurrogate()) fail("lone surrogate")
                    k++
                } else if (ch.isLowSurrogate()) fail("lone surrogate")
                k++
            }
        }

        private fun number(): Json {
            val start = pos
            if (s[pos] == '-') pos++
            if (pos >= s.length) fail("bad number")
            if (s[pos] == '0') pos++
            else if (s[pos] in '1'..'9') { while (pos < s.length && s[pos] in '0'..'9') pos++ }
            else fail("bad number")
            if (pos < s.length && s[pos] == '.') {
                pos++
                val d = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == d) fail("bad number")
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                val d = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == d) fail("bad number")
            }
            return Json.Num(normalizeNumber(s.substring(start, pos)))
        }
    }
}
