package org.bocw.shared.canonical

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The vectors below are copied into docs/signing.md; the Android client must reproduce them byte for byte. */
class CanonicalJsonTest {
    private fun c(s: String) = CanonicalJson.canonicalize(s)

    @Test
    fun sortsKeysRecursivelyAndStripsWhitespace() {
        assertEquals("""{"a":1,"b":{"x":[3,2,{"k":true,"z":null}],"y":"v"}}""", c(""" { "b" : {"y":"v", "x":[3, 2, {"z":null,"k":true}]}, "a" : 1 } """))
    }

    @Test
    fun numbersAreNormalisedDecimals() {
        val cases = mapOf(
            "17.3850" to "17.385", "1E2" to "100", "1.5e-3" to "0.0015", "-0.0" to "0", "100.00" to "100", "0" to "0",
            "0e5" to "0", "-12.50" to "-12.5", "1e+2" to "100", "78.486671" to "78.486671", "0.000001" to "0.000001",
            "123456789012345678901234567890" to "123456789012345678901234567890", "5E-1" to "0.5", "10.0e1" to "100",
        )
        cases.forEach { (inp, out) -> assertEquals(out, CanonicalJson.normalizeNumber(inp), inp); assertEquals(out, c(inp), inp) }
    }

    @Test
    fun stringEscaping() {
        assertEquals("\"a\\\"b\\\\c\\n\\t\\u0001\\u001f/é\u20ac\"", c("\"a\\\"b\\\\c\\n\\t\\u0001\\u001F\\/\u00e9\\u20AC\""))
        assertEquals("\"\uD83D\uDE00\"", c("\"\\ud83d\\ude00\""))
        assertEquals("\"\\b\\f\"", c("\"\\b\\f\""))
    }

    @Test
    fun keysSortedByUtf16CodeUnits() {
        assertEquals("""{"B":1,"a":2,"é":3}""", c("""{"é":3,"a":2,"B":1}"""))
    }

    @Test
    fun emptyContainersAndLiterals() {
        assertEquals("""{"a":[],"b":{},"c":false}""", c("""{"c":false,"b":{ },"a":[ ]}"""))
    }

    @Test
    fun utf8Bytes() {
        assertEquals(listOf<Byte>(0x22, 0xC3.toByte(), 0xA9.toByte(), 0x22), CanonicalJson.canonicalBytes("\"\u00e9\"").toList())
    }

    @Test
    fun rejectsMalformedInput() {
        listOf("", "{", "{\"a\":1,}", "[1,]", "01", "1.", ".5", "+1", "{\"a\":1,\"a\":2}", "\"\\ud800\"", "nul", "{} x", "\"a\nb\"", "1e99999", "'a'", "[[[[[[[[[[[[[[[[[[1]]]]]]]]]]]]]]]]]]")
            .forEach { assertFailsWith<CanonicalJsonException>(it) { CanonicalJson.canonicalize(it) } }
    }

    @Test
    fun idempotent() {
        val once = c("""{"z":1.50,"a":[1e1]}""")
        assertEquals(once, c(once))
    }
}
