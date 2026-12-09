package org.bocw.platform.capture

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The golden files in docs/contracts/ are shared with the ml-worker tests (which check the python mock's output against them).
 * Here the api side proves it reads exactly that shape: strict deserialisation (unknown or missing keys fail) plus an
 * end-to-end run lives in BundleProcessingTest. If the contract changes, change the fixtures, both test suites and docs/BUILD_BRIEF.md together.
 */
class ContractTest {
    private val strict: ObjectMapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    private fun keys(n: JsonNode) = n.fieldNames().asSequence().toSet()
    private fun fx(name: String) = CaptureTestBase.fixture(name)

    @Test
    fun `ocr result sample deserialises strictly and has the documented shape`() {
        val tree = strict.readTree(fx("ocr_result.sample.json"))
        assertEquals(setOf("status", "error", "ocr", "asr"), keys(tree))
        val dto: MlResultRequest = strict.readValue(fx("ocr_result.sample.json"))
        assertEquals("done", dto.status)
        assertTrue(dto.asr == null && dto.ocr != null)
        assertTrue(dto.ocr!!.fields.size > 20)
        tree["ocr"]["fields"].forEach { f ->
            assertEquals(setOf("field_key", "value", "value_en", "script", "confidence", "bbox"), keys(f))
            assertTrue(FieldKeys.PATTERN.matches(f["field_key"].asText()), f["field_key"].asText())
            assertTrue(f["confidence"].asDouble() in 0.0..1.0 && f["bbox"].size() == 4)
        }
        assertTrue(dto.ocr!!.fields.any { it.script == "te" && it.valueEn != null }, "Telugu values carry an English transliteration")
    }

    @Test
    fun `asr result sample deserialises strictly and has the documented shape`() {
        val tree = strict.readTree(fx("asr_result.sample.json"))
        assertEquals(setOf("status", "error", "ocr", "asr"), keys(tree))
        assertEquals(setOf("engine", "detected_language", "transcript_orig", "transcript_en", "confidence", "facts"), keys(tree["asr"]))
        tree["asr"]["facts"].forEach { assertEquals(setOf("type", "value", "confidence"), keys(it)) }
        val dto: MlResultRequest = strict.readValue(fx("asr_result.sample.json"))
        assertTrue(dto.ocr == null && dto.asr != null && dto.asr!!.facts.isNotEmpty())
    }

    @Test
    fun `claim sample matches the claim response shape the api produces`() {
        val tree = strict.readTree(fx("job_claim.sample.json"))
        assertEquals(2, tree.size())
        tree.forEach { assertEquals(setOf("job_id", "kind", "bundle_id", "attempt", "payload"), keys(it)) }
        val dtos: List<ClaimedJobDto> = strict.readValue(fx("job_claim.sample.json"))
        assertEquals(listOf("ocr", "asr"), dtos.map { it.kind })
        // same key sets BundleProcessingTest asserts on a real claim response
        assertEquals(setOf("scan_id", "doc_type", "template", "page", "content_path", "script_hints"), keys(tree[0]["payload"]))
        assertEquals(setOf("voice_note_id", "content_path", "language_hint"), keys(tree[1]["payload"]))
        assertTrue(tree[1]["payload"]["language_hint"].isNull, "language_hint is present even when null")
    }

    @Test
    fun `failed result shape is accepted`() {
        val dto: MlResultRequest = strict.readValue("""{"status":"failed","error":"scan is not a readable image","ocr":null,"asr":null}""")
        assertEquals("failed", dto.status)
    }
}
