package org.bocw.platform.voice

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.bocw.platform.capture.CaptureTestBase
import org.bocw.platform.capture.ClaimedJobDto
import org.bocw.platform.capture.MlResultRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The voice golden files (docs/contracts/voice_job_claim, tts_result, asr_query_result) are the python mock's exact output, checked by
 * ml-worker/tests/test_contract.py; here the api proves it parses exactly that shape strictly. VoiceTest runs them end to end.
 */
class VoiceContractTest {
    private val strict: ObjectMapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    private fun keys(n: JsonNode) = n.fieldNames().asSequence().toSet()
    private fun fx(name: String) = CaptureTestBase.fixture(name)

    @Test
    fun `voice claim sample matches the claim response shape`() {
        val tree = strict.readTree(fx("voice_job_claim.sample.json"))
        val dtos: List<ClaimedJobDto> = strict.readValue(fx("voice_job_claim.sample.json"))
        assertEquals(listOf("tts", "asr_query"), dtos.map { it.kind })
        assertTrue(dtos.all { it.bundleId == null })
        assertEquals(setOf("tts_clip_id", "text", "lang", "voice", "content_type", "put_url", "put_headers"), keys(tree[0]["payload"]))
        assertEquals(setOf("voice_query_id", "content_path", "language_hint"), keys(tree[1]["payload"]))
    }

    @Test
    fun `tts result sample deserialises strictly`() {
        val tree = strict.readTree(fx("tts_result.sample.json"))
        assertEquals(setOf("status", "error", "ocr", "asr", "tts"), keys(tree))
        assertEquals(setOf("engine", "mime", "bytes", "sha256", "duration_ms"), keys(tree["tts"]))
        val dto: MlResultRequest = strict.readValue(fx("tts_result.sample.json"))
        assertEquals("done", dto.status)
        assertTrue(dto.ocr == null && dto.asr == null)
        assertEquals("audio/wav", dto.tts!!.mime)
        assertTrue(dto.tts!!.bytes > 0 && dto.tts!!.sha256.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `asr_query result sample is an asr section and has no tts key`() {
        val tree = strict.readTree(fx("asr_query_result.sample.json"))
        assertEquals(setOf("status", "error", "ocr", "asr"), keys(tree))
        val dto: MlResultRequest = strict.readValue(fx("asr_query_result.sample.json"))
        assertNull(dto.tts)
        assertEquals("claim_status", IntentMatcher.match(dto.asr!!.transcriptEn, dto.asr!!.transcriptOrig))
    }

    @Test
    fun `intent matcher covers the four intents in en, te and hi`() {
        assertEquals("my_schemes", IntentMatcher.match("Which schemes can I get?", null))
        assertEquals("renewal", IntentMatcher.match("When do I need to renew my card?", null))
        assertEquals("call_ngo", IntentMatcher.match("I want to talk to the NGO.", null))
        assertEquals("claim_status", IntentMatcher.match(null, "నా క్లెయిమ్ స్థితి ఏమిటి?"))
        assertEquals("my_schemes", IntentMatcher.match("[mock translation unavailable]", "मुझे कौन सी योजनाएँ मिल सकती हैं?"))
        assertEquals("unknown", IntentMatcher.match("What is the weather?", null))
        assertEquals("open_claims", IntentMatcher.actionOf("claim_status"))
        assertEquals("none", IntentMatcher.actionOf("unknown"))
    }
}
