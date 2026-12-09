package support.ankita.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.bocw.shared.canonical.CanonicalJson
import support.ankita.api.signing.BundleSigning
import support.ankita.api.signing.Canonical
import support.ankita.api.signing.JcaSigner
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.signing.ShiftEventSigning
import support.ankita.api.signing.SignatureVerifier
import support.ankita.api.signing.TechLoginSigning
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The test vectors of docs/signing.md, checked against this client's canonicalisation and signing. */
class SigningVectorsTest {
    private val docPublicKey = Base64.getDecoder().decode(
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEBHM6ZTNDUnPCdfPoCBUctkJMQNgFhGwRl6fTkfvGTxHK0dd+VlEA0D5psl0JMIzCVvzZrhjicV3aZQErlxFOCg==",
    )
    private val docSignature = Base64.getDecoder().decode(
        "MEQCID4lmBiwKTcseyhVRHZjTgZEv01aEI05ineHZrXMXLT9AiA8Er3+zEozCXVjQhMno5yN3EI+ZIRcN92EHWYT/Pdesg==",
    )
    private val docPayload = """{"tech_id":"0190a1b2-0000-7000-8000-00000000e001","device_id":"0190a1b2-0000-7000-8000-00000000d001","lat":17.385044,"lng":78.486671,"accuracy":12.50,
 "device_timestamp":"2026-01-05T04:30:00Z","site_id":"0190a1b2-0000-7000-8000-00000000a001","mock_location":false,"nonce":"k3J9x0Qe7mTn2VbA"}"""
    private val docCanonical =
        """{"accuracy":12.5,"device_id":"0190a1b2-0000-7000-8000-00000000d001","device_timestamp":"2026-01-05T04:30:00Z","lat":17.385044,"lng":78.486671,"mock_location":false,"nonce":"k3J9x0Qe7mTn2VbA","site_id":"0190a1b2-0000-7000-8000-00000000a001","tech_id":"0190a1b2-0000-7000-8000-00000000e001"}"""

    @Test
    fun `number normalisation vectors`() {
        val cases = mapOf("17.3850" to "17.385", "1E2" to "100", "1.5e-3" to "0.0015", "-0.0" to "0", "100.00" to "100", "0e5" to "0", "-12.50" to "-12.5", "5E-1" to "0.5")
        cases.forEach { (input, expected) -> assertEquals(expected, CanonicalJson.normalizeNumber(input), input) }
        assertEquals("12.5", Canonical.string(Canonical.decimal(BigDecimal("12.50"))))
        assertEquals("0", Canonical.string(Canonical.decimal(BigDecimal("-0.000"))))
    }

    @Test
    fun `key order and escaping vectors`() {
        val a = Json.parseToJsonElement("""{ "b" : {"y":"v", "x":[3, 2, {"z":null,"k":true}]}, "a" : 1 }""")
        assertEquals("""{"a":1,"b":{"x":[3,2,{"k":true,"z":null}],"y":"v"}}""", Canonical.string(a))
        val s = Json.parseToJsonElement("\"a\\\"b\\\\c\\n\\t\\u0001\\u001F\\/é€\"")
        assertEquals("\"a\\\"b\\\\c\\n\\t\\u0001\\u001f/é€\"", Canonical.string(s))
    }

    @Test
    fun `documented payload canonicalises to the documented string and its signature verifies`() {
        val canonical = Canonical.string(Json.parseToJsonElement(docPayload))
        assertEquals(docCanonical, canonical)
        assertTrue(SignatureVerifier.verify(docPublicKey, canonical.encodeToByteArray(), docSignature))
        assertFalse(SignatureVerifier.verify(docPublicKey, canonical.replace("12.5", "12.6").encodeToByteArray(), docSignature))
    }

    @Test
    fun `shift event builder produces the documented canonical payload`() {
        val e = ShiftEvent(
            kind = ShiftEvent.Kind.CHECK_IN,
            techId = "0190a1b2-0000-7000-8000-00000000e001",
            deviceId = "0190a1b2-0000-7000-8000-00000000d001",
            siteId = "0190a1b2-0000-7000-8000-00000000a001",
            lat = 17.385044, lng = 78.486671, accuracyM = 12.50,
            deviceTimestamp = "2026-01-05T04:30:00Z", nonce = "k3J9x0Qe7mTn2VbA", bindEvent = false,
        )
        assertEquals(docCanonical, Canonical.string(ShiftEventSigning.payload(e)))
        // With the recommended event binding the field is added in sorted position.
        val bound = Canonical.string(ShiftEventSigning.payload(e.copy(bindEvent = true)))
        assertTrue(bound.contains(""""device_timestamp":"2026-01-05T04:30:00Z","event":"check_in","lat""""))
    }

    @Test
    fun `signed shift body carries the canonical payload and a verifying signature`() = runTest {
        val signer = JcaSigner.generate()
        val e = ShiftEvent(ShiftEvent.Kind.CHECK_OUT, "t", "d", "s", 17.0000004, -0.1, 5.0, "2026-01-05T04:30:00Z", "n0nce0000000000000")
        val body = Json.parseToJsonElement(ShiftEventSigning.signedBody(signer, e)).jsonObject
        val payloadText = Canonical.string(body.getValue("payload"))
        assertTrue(payloadText.contains("\"lat\":17,") && payloadText.contains("\"lng\":-0.1,"), payloadText)
        val sig = Base64.getDecoder().decode((body.getValue("signature") as JsonPrimitive).content)
        assertTrue(SignatureVerifier.verify(signer.publicKeySpki, payloadText.encodeToByteArray(), sig))
    }

    @Test
    fun `tech login message matches the server format`() = runTest {
        val m = TechLoginSigning.message("c1", "bm9uY2U=", "d1", "EMP-7").decodeToString()
        assertEquals("bocw-tech-login/v1\nc1\nbm9uY2U=\nd1\nEMP-7", m)
        val signer = JcaSigner.generate()
        val sig = Base64.getDecoder().decode(TechLoginSigning.signature(signer, "c1", "bm9uY2U=", "d1", "EMP-7"))
        assertTrue(SignatureVerifier.verify(signer.publicKeySpki, m.encodeToByteArray(), sig))
    }

    @Test
    fun `bundle seal hashes the canonical envelope and signs the digest`() = runTest {
        val signer = JcaSigner.generate()
        val envelope = Json.parseToJsonElement(
            """{"id":"0190a1b2-0000-7000-8000-0000000000b1","captured_at":"2026-01-05T04:30:00Z","lat":17.385044,"lng":78.486671,"gps_accuracy_m":8.50,
               "manifest":{"scans":[],"voice_notes":[],"fields":[{"field_key":"worker.trade","value":"mason","source":"typed"}]}}""",
        ).jsonObject
        val sealed = BundleSigning.seal(signer, envelope)
        val digest = MessageDigest.getInstance("SHA-256").digest(Canonical.bytes(envelope))
        assertEquals(digest.joinToString("") { "%02x".format(it) }, sealed.payloadHash)
        assertEquals(sealed.payloadHash, (sealed.body.getValue("payload_hash") as JsonPrimitive).content)
        val sig = Base64.getDecoder().decode((sealed.body.getValue("signature") as JsonPrimitive).content)
        assertTrue(SignatureVerifier.verify(signer.publicKeySpki, digest, sig))
        // The canonical form is stable under whitespace and number spelling changes.
        val respelled = JsonObject(envelope + ("gps_accuracy_m" to Json.parseToJsonElement("8.5")))
        assertEquals(sealed.payloadHash, BundleSigning.seal(signer, respelled).payloadHash)
    }
}
