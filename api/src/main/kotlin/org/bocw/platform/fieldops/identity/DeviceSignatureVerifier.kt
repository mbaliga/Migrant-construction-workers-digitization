package org.bocw.platform.fieldops.identity

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.core.JsonGenerator
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class InvalidDevicePublicKeyException(val reason: String) : RuntimeException(reason)

/** Parsing and validation of the ECDSA P-256 public key a field-tech device registers (Android Keystore, X.509 SubjectPublicKeyInfo). */
object DevicePublicKeys {
    private val p256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    /** Standard or url-safe base64 of the DER SubjectPublicKeyInfo -> the DER bytes. */
    fun decodeBase64(text: String): ByteArray = try {
        val t = text.trim()
        if (t.contains('-') || t.contains('_')) Base64.getUrlDecoder().decode(t) else Base64.getDecoder().decode(t)
    } catch (e: IllegalArgumentException) {
        throw InvalidDevicePublicKeyException("not_base64")
    }

    /** Parses [der] and checks it is an EC key on P-256 (secp256r1) whose point lies on the curve. */
    fun parse(der: ByteArray): ECPublicKey {
        if (der.isEmpty() || der.size > 200) throw InvalidDevicePublicKeyException("bad_length")
        val key = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        } catch (e: Exception) {
            throw InvalidDevicePublicKeyException("not_x509_spki_ec")
        } as? ECPublicKey ?: throw InvalidDevicePublicKeyException("not_ec")
        val params = key.params
        val curve = params.curve
        if (params.order != p256.order || curve.field.fieldSize != 256 || params.cofactor != 1 ||
            curve.a != p256.curve.a || curve.b != p256.curve.b || params.generator != p256.generator
        ) throw InvalidDevicePublicKeyException("not_p256")
        val p = (curve.field as java.security.spec.ECFieldFp).p
        val w = key.w
        if (w == java.security.spec.ECPoint.POINT_INFINITY) throw InvalidDevicePublicKeyException("point_at_infinity")
        val x = w.affineX; val y = w.affineY
        if (x.signum() < 0 || x >= p || y.signum() < 0 || y >= p) throw InvalidDevicePublicKeyException("point_out_of_range")
        val lhs = y.modPow(BigInteger.TWO, p)
        val rhs = (x.modPow(BigInteger.valueOf(3), p) + curve.a * x + curve.b).mod(p)
        if (lhs != rhs) throw InvalidDevicePublicKeyException("point_not_on_curve")
        return key
    }
}

/**
 * Canonical JSON for device-signed payloads: object keys sorted (recursively), no insignificant whitespace, UTF-8,
 * numbers kept exactly as written (no float round trip). Android signs these bytes; the server re-derives them
 * from the received JSON text, so field order and whitespace do not matter.
 */
object CanonicalJson {
    private val mapper: ObjectMapper = ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
        .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true))

    fun canonicalize(json: String): String = canonicalize(mapper.readTree(json))

    fun bytes(json: String): ByteArray = canonicalize(json).toByteArray(Charsets.UTF_8)

    private fun canonicalize(node: JsonNode): String {
        val sorted = sort(node)
        return mapper.writeValueAsString(sorted)
    }

    private fun sort(node: JsonNode): JsonNode = when {
        node.isObject -> mapper.createObjectNode().also { out ->
            node.fieldNames().asSequence().sorted().forEach { out.set<JsonNode>(it, sort(node.get(it))) }
        }
        node.isArray -> mapper.createArrayNode().also { out -> node.forEach { out.add(sort(it)) } }
        else -> node
    }
}

/**
 * Verifies SHA256withECDSA signatures (ASN.1 DER, as produced by Android Keystore) made by an enrolled device key.
 * Reused by the shift check-in/out and bundle-signing milestones. Never throws on bad input: returns false.
 */
class DeviceSignatureVerifier {

    fun verify(publicKeyDer: ByteArray, message: ByteArray, signatureDer: ByteArray): Boolean =
        runCatching { verify(DevicePublicKeys.parse(publicKeyDer), message, signatureDer) }.getOrDefault(false)

    fun verify(publicKey: PublicKey, message: ByteArray, signatureDer: ByteArray): Boolean = try {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(message)
            verify(signatureDer)
        }
    } catch (e: Exception) {
        false
    }

    /** Verifies a signature over the canonical form of [json] (see [CanonicalJson]). */
    fun verifyCanonicalJson(publicKeyDer: ByteArray, json: String, signatureDer: ByteArray): Boolean =
        runCatching { verify(publicKeyDer, CanonicalJson.bytes(json), signatureDer) }.getOrDefault(false)

    fun verifyBase64(publicKeyDer: ByteArray, message: ByteArray, signatureBase64: String): Boolean {
        val sig = try {
            Base64.getDecoder().decode(signatureBase64.trim())
        } catch (e: IllegalArgumentException) {
            return false
        }
        return verify(publicKeyDer, message, sig)
    }
}

/** The exact byte string a device signs to log in: documented in the OpenAPI description of `/v1/auth/tech/login`. */
object TechLoginChallenge {
    fun signingBytes(challengeId: String, nonceBase64: String, deviceId: String, employeeCode: String): ByteArray =
        "bocw-tech-login/v1\n$challengeId\n$nonceBase64\n$deviceId\n$employeeCode".toByteArray(Charsets.UTF_8)
}
