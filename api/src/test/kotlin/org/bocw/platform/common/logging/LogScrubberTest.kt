package org.bocw.platform.common.logging

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LogScrubberTest {
    private fun s(x: String) = LogScrubber.scrub(x)!!

    @Test
    fun `aadhaar plain spaced and hyphenated`() {
        for (v in listOf("234567890124", "2345 6789 0124", "2345-6789-0124")) {
            val out = s("verifying $v now")
            assertFalse(Regex("\\d{4}").containsMatchIn(out), out)
            assertTrue(out.contains("[AADHAAR]"), out)
        }
    }

    @Test
    fun `phones in indian formats`() {
        for (v in listOf("9876543210", "+919876543210", "+91 98765 43210", "+91-9876543210", "09876543210", "0091 9876543210", "98765 43210", "91 9876543210")) {
            val out = s("call $v today")
            assertFalse(Regex("\\d{5}").containsMatchIn(out), "$v -> $out")
        }
        assertEquals("call [PHONE] today", s("call +91 98765 43210 today"))
    }

    @Test
    fun `emails and bearer tokens and jwt`() {
        assertEquals("sent to [EMAIL] ok", s("sent to ramesh.k+x@example.co.in ok"))
        assertEquals("Authorization: [REDACTED]", s("Authorization: Bearer abc.DEF-123_xyz"))
        assertFalse(s("header Bearer abcdef123456 trailing").contains("abcdef123456"))
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.c2lnbmF0dXJl"
        assertFalse(s("tok $jwt end").contains("eyJ"))
    }

    @Test
    fun `long digit strings and base64 blobs`() {
        assertEquals("acct [NUMBER] done", s("acct 123456789012345 done"))
        val blob = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZnaGlqa2xtbm9wcXJzdHV2d3h5ejAxMjM0NTY3ODk="
        assertEquals("data [BLOB] end", s("data $blob end"))
        // short tokens and uuids survive
        val uuid = "0194b3c2-7a10-7c3e-8f00-123456789012"
        assertEquals("id $uuid ok", s("id $uuid ok"))
        assertEquals("took 12345 ms", s("took 12345 ms"))
    }

    @Test
    fun `key value pairs for sensitive keys in several syntaxes`() {
        val cases = mapOf(
            "name=Ramesh Kumar" to "Ramesh",
            "full_name: Ramesh" to "Ramesh",
            "fullName=Ramesh" to "Ramesh",
            "\"name\":\"Ramesh\"" to "Ramesh",
            "'address': 'H.No 4-5, Hyderabad'" to "Hyderabad",
            "dob=1990-05-17" to "1990-05-17",
            "aadhaar=wxyz" to "wxyz",
            "phone=whatever" to "whatever",
            "social_category=OBC" to "OBC",
            "SocialCategory=SC" to "SC",
            "password=hunter22" to "hunter22",
            "otp=482913" to "482913",
            "father_or_husband=Somebody" to "Somebody",
            "bank_account=xyz-42" to "xyz-42",
        )
        for ((input, secret) in cases) {
            val out = s("ctx $input end")
            assertFalse(out.contains(secret), "$input -> $out")
            assertTrue(out.contains(LogScrubber.REDACTED), "$input -> $out")
        }
    }

    @Test
    fun `benign text is untouched`() {
        for (v in listOf("GET /v1/workers/0194b3c2-7a10-7c3e-8f00-123456789012 -> 200 in 12 ms", "Started PlatformApplication in 3.2 seconds", "logger_name=foo hostname=bar")) {
            assertEquals(v, s(v))
        }
    }

    @Test
    fun `exception messages are scrubbed as plain text`() {
        val msg = java.lang.IllegalStateException("duplicate phone +91 98765 43210 for aadhaar 2345 6789 0124 mail a@b.com name=Ramesh").toString()
        val out = s(msg)
        for (p in listOf("98765", "2345", "a@b.com", "Ramesh")) assertFalse(out.contains(p), out)
    }

    @Test
    fun `null and empty pass through, scrub is idempotent`() {
        assertEquals(null, LogScrubber.scrub(null))
        assertEquals("", LogScrubber.scrub(""))
        val once = s("phone=+919876543210 mail x@y.org 234567890124")
        assertEquals(once, s(once))
    }
}
