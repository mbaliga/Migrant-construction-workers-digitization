package org.bocw.platform.identity

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import org.bocw.platform.fieldops.identity.CanonicalJson
import org.bocw.platform.fieldops.identity.DevicePublicKeys
import org.bocw.platform.fieldops.identity.DeviceSignatureVerifier
import org.bocw.platform.fieldops.identity.InvalidDevicePublicKeyException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DeviceSignatureVerifierTest {
    private val verifier = DeviceSignatureVerifier()
    private fun p256() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun sign(kp: java.security.KeyPair, msg: ByteArray) = Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(msg) }.sign()

    @Test
    fun `valid signature verifies, tampered message or signature or other key does not`() {
        val kp = p256()
        val msg = "hello".toByteArray()
        val sig = sign(kp, msg)
        assertTrue(verifier.verify(kp.public.encoded, msg, sig))
        assertFalse(verifier.verify(kp.public.encoded, "hellO".toByteArray(), sig))
        assertFalse(verifier.verify(kp.public.encoded, msg, sig.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }))
        assertFalse(verifier.verify(p256().public.encoded, msg, sig))
        assertFalse(verifier.verify(kp.public.encoded, msg, ByteArray(0)))
        assertFalse(verifier.verify(kp.public.encoded, msg, ByteArray(64) { 1 }))   // raw r||s is not DER
        assertFalse(verifier.verify(ByteArray(10), msg, sig))
        assertTrue(verifier.verifyBase64(kp.public.encoded, msg, Base64.getEncoder().encodeToString(sig)))
        assertFalse(verifier.verifyBase64(kp.public.encoded, msg, "***"))
    }

    @Test
    fun `canonical json ignores key order and whitespace and keeps numbers verbatim`() {
        val a = """{"tech_id":"t","lat": 17.3850, "lng":78.4867,"nested":{"b":1,"a":[3,2,{"z":1,"y":2}]},"accuracy":5.0}"""
        val b = """{ "accuracy":5.0, "nested":{"a":[3,2,{"y":2,"z":1}],"b":1}, "lng":78.4867, "lat":17.3850, "tech_id":"t" }"""
        assertEquals(CanonicalJson.canonicalize(a), CanonicalJson.canonicalize(b))
        assertEquals("""{"accuracy":5.0,"lat":17.3850,"lng":78.4867,"nested":{"a":[3,2,{"y":2,"z":1}],"b":1},"tech_id":"t"}""", CanonicalJson.canonicalize(a))
        val kp = p256()
        val sig = sign(kp, CanonicalJson.bytes(a))
        assertTrue(verifier.verifyCanonicalJson(kp.public.encoded, b, sig))
        assertFalse(verifier.verifyCanonicalJson(kp.public.encoded, b.replace("17.3850", "17.3851"), sig))
        assertFalse(verifier.verifyCanonicalJson(kp.public.encoded, "{not json", sig))
    }

    @Test
    fun `public key validation accepts p256 spki only`() {
        val kp = p256()
        assertEquals(kp.public, DevicePublicKeys.parse(kp.public.encoded))
        val p384 = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        assertEquals("not_p256", assertThrows<InvalidDevicePublicKeyException> { DevicePublicKeys.parse(p384.public.encoded) }.reason)
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertThrows<InvalidDevicePublicKeyException> { DevicePublicKeys.parse(rsa.public.encoded) }
        assertThrows<InvalidDevicePublicKeyException> { DevicePublicKeys.parse(ByteArray(0)) }
        assertThrows<InvalidDevicePublicKeyException> { DevicePublicKeys.parse(ByteArray(91) { 7 }) }
        assertThrows<InvalidDevicePublicKeyException> { DevicePublicKeys.decodeBase64("%%%") }
        assertArrayEquals(kp.public.encoded, DevicePublicKeys.decodeBase64(Base64.getUrlEncoder().encodeToString(kp.public.encoded)))
    }

    @Test
    fun `a point that is not on the curve is rejected`() {
        val kp = p256()
        val pub = kp.public as java.security.interfaces.ECPublicKey
        val off = ECPoint(pub.w.affineX, pub.w.affineY.add(java.math.BigInteger.ONE))
        val der = runCatching { KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(off, pub.params)).encoded }.getOrNull()
        // some JDKs refuse to build the key at all; if one does, our validator must catch it
        if (der != null) assertEquals("point_not_on_curve", assertThrows<InvalidDevicePublicKeyException> { DevicePublicKeys.parse(der) }.reason)
    }
}
