package org.bocw.platform.capture

import java.util.UUID
import org.bocw.shared.id.Uuid7
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BundleRequestParserTest {
    private val limits = CaptureProperties()
    private val sha = "a".repeat(64)
    private val bundleId = Uuid7.generate()
    private val scanId = UUID.randomUUID()
    private fun body(extra: String = "", manifest: String = """{"scans":[{"id":"$scanId","doc_type":"bocw_form_page1","sha256":"$sha","content_type":"image/jpeg","size":10}]}""") =
        """{"id":"$bundleId","captured_at":"2026-01-05T04:30:00Z","lat":17.38,"lng":78.48,"gps_accuracy_m":5,"payload_hash":"$sha","signature":"AAAA","manifest":$manifest$extra}"""

    @Test
    fun `canonical payload excludes hash and signature and is independent of spelling`() {
        val a = BundleRequestParser.parse(body(), limits)
        assertTrue(!a.canonicalPayload.contains("payload_hash") && !a.canonicalPayload.contains("signature"))
        assertTrue(a.canonicalPayload.startsWith("{\"captured_at\":"))
        val spelled = body().replace("\"lat\":17.38", "\"lat\":1.738E1").replace("\"gps_accuracy_m\":5", "\"gps_accuracy_m\":5.00")
        assertEquals(a.canonicalPayload, BundleRequestParser.parse(spelled, limits).canonicalPayload)
    }

    @Test
    fun `rejects bad shapes with field and code only`() {
        fun errors(raw: String) = assertThrows(BundleValidationException::class.java) { BundleRequestParser.parse(raw, limits) }.errors.map { "${it.first}:${it.second}" }
        assertTrue("manifest:empty_bundle" in errors(body(manifest = "{}")))
        assertTrue("manifest.scans[0].size:out_of_range" in errors(body(manifest = """{"scans":[{"id":"${UUID.randomUUID()}","doc_type":"bocw_form_page1","sha256":"$sha","content_type":"image/jpeg","size":999999999999}]}""")))
        assertTrue("manifest.scans[0].content_type:unsupported_content_type" in errors(body(manifest = """{"scans":[{"id":"${UUID.randomUUID()}","doc_type":"bocw_form_page1","sha256":"$sha","content_type":"application/pdf","size":5}]}""")))
        val dup = UUID.randomUUID()
        assertTrue("manifest:duplicate_file_id" in errors(body(manifest = """{"scans":[{"id":"$dup","doc_type":"a_b","sha256":"$sha","content_type":"image/png","size":5},{"id":"$dup","doc_type":"a_b","sha256":"$sha","content_type":"image/png","size":5}]}""")))
        assertTrue("lat:out_of_range" in errors(body().replace("\"lat\":17.38", "\"lat\":91")))
        assertTrue("captured_at:invalid_utc_timestamp" in errors(body().replace("2026-01-05T04:30:00Z", "yesterday")))
        assertTrue("payload_hash:invalid_hex_sha256" in errors(body().replace(sha, "xyz")))
        assertTrue("manifest.voice_notes[0].language_hint:invalid_language" in errors(body(manifest = """{"voice_notes":[{"id":"${UUID.randomUUID()}","duration_s":3,"sha256":"$sha","size":5,"language_hint":"Not A Lang"}]}""")))
        assertEquals(1, assertThrows(BundleValidationException::class.java) { BundleRequestParser.parse(body(manifest = "[]"), limits) }.errors.count { it.first == "manifest" })
    }

    @Test
    fun `voice notes default to mp4 audio and fields are collected`() {
        val p = BundleRequestParser.parse(body(manifest = """{"voice_notes":[{"id":"${UUID.randomUUID()}","duration_s":3.5,"sha256":"$sha","size":5}],"fields":[{"field_key":"worker.phone","value":"9000000001","source":"typed"}]}"""), limits)
        assertEquals("audio/mp4", p.voiceNotes.single().contentType)
        assertEquals("worker.phone", p.fields.single().fieldKey)
        assertEquals(3.5, p.voiceNotes.single().durationS)
    }

    @Test
    fun `ocr templates map doc types to pages and carry script hints from the shared template file`() {
        val t = OcrTemplates()
        assertEquals(setOf("bocw_form_page1", "bocw_form_page2"), t.docTypes())
        val p1 = t.planFor("bocw_form_page1")!!
        assertEquals("ts_form_xxvii", p1.template); assertEquals(1, p1.page)
        assertEquals("te", p1.scriptHints["worker.full_name"]); assertEquals("en", p1.scriptHints["worker.phone"]); assertEquals("en", p1.scriptHints["worker.social_category"])
        assertEquals("te", p1.scriptHints["dependant[5].relation"]); assertEquals("en", p1.scriptHints["dependant[0].age"])
        assertEquals(2, t.planFor("bocw_form_page2")!!.page)
        assertEquals("en", t.planFor("bocw_form_page2")!!.scriptHints["worker.is_migrant"])
        assertEquals(null, t.planFor("aadhaar_card"))
    }
}
