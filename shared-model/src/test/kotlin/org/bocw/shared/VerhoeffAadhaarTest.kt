package org.bocw.shared

import org.bocw.shared.validation.Aadhaar
import org.bocw.shared.validation.Verhoeff
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VerhoeffAadhaarTest {
    private fun withCheck(payload: String) = payload + Verhoeff.checkDigit(payload)

    @Test
    fun verhoeffKnownVectors() {
        assertEquals(3, Verhoeff.checkDigit("236")) // Wikipedia example
        assertEquals(1, Verhoeff.checkDigit("12345"))
        assertTrue(Verhoeff.isValid("2363"))
        assertTrue(Verhoeff.isValid("123451"))
        assertFalse(Verhoeff.isValid("2364"))
        assertFalse(Verhoeff.isValid("123450"))
        assertFalse(Verhoeff.isValid(""))
        assertFalse(Verhoeff.isValid("23a3"))
    }

    @Test
    fun detectsEverySingleDigitErrorAndAdjacentTransposition() {
        val good = withCheck("23456789012")
        assertTrue(Verhoeff.isValid(good))
        for (i in good.indices) for (digit in '0'..'9') {
            if (digit == good[i]) continue
            val bad = good.substring(0, i) + digit + good.substring(i + 1)
            assertFalse(Verhoeff.isValid(bad), "single-digit error at $i")
        }
        for (i in 0 until good.lastIndex) {
            if (good[i] == good[i + 1]) continue
            val swapped = good.substring(0, i) + good[i + 1] + good[i] + good.substring(i + 2)
            assertFalse(Verhoeff.isValid(swapped), "transposition at $i")
        }
    }

    @Test
    fun aadhaarAcceptsValidNumbersInCommonWrites() {
        val n = withCheck("23456789012")
        assertTrue(Aadhaar.isValid(n))
        assertTrue(Aadhaar.isValid(n.chunked(4).joinToString(" ")))
        assertTrue(Aadhaar.isValid(n.chunked(4).joinToString("-")))
        val r = Aadhaar.validate(n)
        assertEquals(n.takeLast(4), r.value!!.last4)
        assertEquals("XXXX XXXX " + n.takeLast(4), r.value!!.masked)
        assertEquals(r.value!!.masked, r.value.toString()) // toString must not leak the number
    }

    @Test
    fun aadhaarAcceptsTeluguDigits() {
        val n = withCheck("23456789012")
        val telugu = n.map { ('౦'.code + (it - '0')).toChar() }.joinToString("")
        assertTrue(Aadhaar.isValid(telugu))
    }

    @Test
    fun aadhaarRejectionsTable() {
        val valid = withCheck("23456789012")
        val cases = listOf(
            "" to "aadhaar.length",
            "12345" to "aadhaar.length",
            valid + "1" to "aadhaar.length",
            valid.dropLast(1) to "aadhaar.length",
            "ABCD5678901Z" to "aadhaar.non_digit",
            withCheck("02345678901") to "aadhaar.first_digit",
            withCheck("12345678901") to "aadhaar.first_digit",
            valid.dropLast(1) + ((valid.last() - '0' + 1) % 10) to "aadhaar.checksum",
        )
        for ((input, code) in cases) {
            val r = Aadhaar.validate(input, "worker.aadhaar_no")
            assertFalse(r.isValid, input)
            assertEquals(code, r.errors.single().code, "code for case")
            assertEquals("worker.aadhaar_no", r.errors.single().field)
            if (input.isNotEmpty()) assertFalse(r.errors.single().message.contains(input), "message must not echo value")
        }
        assertFalse(Aadhaar.isValid(null))
    }

    @Test
    fun lastFourAndMasking() {
        assertEquals("9012", Aadhaar.last4("2345 6789 9012"))
        assertEquals("XXXX XXXX 9012", Aadhaar.mask("234567899012"))
        assertNull(Aadhaar.mask("1234"))
        assertNull(Aadhaar.last4("abcd"))
        assertEquals("234567899012", Aadhaar.normalise("2345-6789-9012"))
    }
}
