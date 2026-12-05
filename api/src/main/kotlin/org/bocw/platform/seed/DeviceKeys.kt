package org.bocw.platform.seed

import java.math.BigDecimal
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.bocw.platform.identity.JwtKeys
import org.bocw.shared.canonical.CanonicalJson

/** A synthetic field-tech device key pair (ECDSA P-256), derived deterministically from the seed so seed + fixtures agree without files. */
class DeviceKeyPair(val privateKey: ECPrivateKey, val publicKey: ECPublicKey) {
    val publicDer: ByteArray get() = publicKey.encoded
    val privatePkcs8B64: String get() = Base64.getEncoder().encodeToString(privateKey.encoded)

    /** DER ECDSA signature over the raw [message] bytes, exactly what Android's `SHA256withECDSA` produces. */
    fun sign(message: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(privateKey)
        update(message)
        sign()
    }

    companion object {
        private val params: ECParameterSpec = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)

        /** Demo-only derivation: the private scalar is SHA-256("bocw-seed-device|seed|index") reduced into [1, n-1]. NEVER for real devices. */
        fun derive(seed: Long, techIndex: Int): DeviceKeyPair {
            val h = MessageDigest.getInstance("SHA-256").digest("bocw-seed-device|$seed|$techIndex".toByteArray())
            val d = BigInteger(1, h).mod(params.order.subtract(BigInteger.ONE)).add(BigInteger.ONE)
            val kf = KeyFactory.getInstance("EC")
            val priv = kf.generatePrivate(ECPrivateKeySpec(d, params)) as ECPrivateKey
            return DeviceKeyPair(priv, JwtKeys.derivePublic(priv))
        }

        fun fromPkcs8(b64: String): ECPrivateKey =
            KeyFactory.getInstance("EC").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64))) as ECPrivateKey
    }
}

/** Builds the signed request payloads described in docs/signing.md (shift events and capture bundles). */
object Signed {
    private fun num(v: Double) = BigDecimal.valueOf(v).setScale(6, java.math.RoundingMode.HALF_UP).toPlainString()
    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    class ShiftEvent(val payloadJson: String, val canonical: String, val signature: ByteArray, val sha256: ByteArray)

    fun shiftEvent(
        key: DeviceKeyPair, techId: UUID, deviceId: UUID, siteId: UUID, lat: Double, lng: Double, accuracy: Double,
        at: Instant, nonce: String, event: String, mockLocation: Boolean = false,
    ): ShiftEvent {
        val json = "{\"tech_id\":${q(techId.toString())},\"device_id\":${q(deviceId.toString())},\"lat\":${num(lat)},\"lng\":${num(lng)}," +
            "\"accuracy\":${BigDecimal.valueOf(accuracy).setScale(1, java.math.RoundingMode.HALF_UP).toPlainString()}," +
            "\"device_timestamp\":${q(at.toString())},\"site_id\":${q(siteId.toString())},\"nonce\":${q(nonce)},\"event\":${q(event)}," +
            "\"mock_location\":$mockLocation}"
        val canonical = CanonicalJson.canonicalize(json)
        val bytes = canonical.encodeToByteArray()
        return ShiftEvent(json, canonical, key.sign(bytes), MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    /** The full `{payload, signature}` request body for POST /v1/shifts/check-in|check-out. */
    fun shiftRequestBody(e: ShiftEvent): String = "{\"payload\":${e.payloadJson},\"signature\":${q(Base64.getEncoder().encodeToString(e.signature))}}"

    class Bundle(val id: UUID, val body: String, val payloadHashHex: String, val signature: ByteArray, val envelope: String)

    /**
     * A bundle body signed per docs/signing.md: canonical envelope (without payload_hash/signature) -> SHA-256 -> ECDSA over the 32 digest bytes.
     * [fields] are typed manifest fields; one scan and no voice note keeps the payload small.
     */
    fun bundle(
        key: DeviceKeyPair, id: UUID, shiftId: UUID?, workerId: UUID?, capturedAt: Instant, lat: Double, lng: Double, accuracy: Double,
        scanIds: List<UUID>, scanSha256: List<String>, fields: List<Triple<String, String, String>>,
    ): Bundle {
        val scans = scanIds.indices.joinToString(",") { i ->
            "{\"id\":${q(scanIds[i].toString())},\"doc_type\":${q(if (i == 0) "bocw_form_page1" else "bocw_form_page2")},\"sha256\":${q(scanSha256[i])}," +
                "\"content_type\":\"image/jpeg\",\"size\":${40_000 + i}}"
        }
        val fieldJson = fields.joinToString(",") { (k, v, s) -> "{\"field_key\":${q(k)},\"value\":${q(v)},\"source\":${q(s)}}" }
        val envelope = buildString {
            append("{\"id\":").append(q(id.toString()))
            if (shiftId != null) append(",\"shift_id\":").append(q(shiftId.toString()))
            if (workerId != null) append(",\"worker_id\":").append(q(workerId.toString()))
            append(",\"captured_at\":").append(q(capturedAt.toString()))
            append(",\"lat\":").append(num(lat)).append(",\"lng\":").append(num(lng))
            append(",\"gps_accuracy_m\":").append(BigDecimal.valueOf(accuracy).setScale(1, java.math.RoundingMode.HALF_UP).toPlainString())
            append(",\"manifest\":{\"scans\":[").append(scans).append("],\"fields\":[").append(fieldJson).append("]}}")
        }
        val canonical = CanonicalJson.canonicalize(envelope)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.encodeToByteArray())
        val sig = key.sign(digest)
        val hex = digest.joinToString("") { "%02x".format(it) }
        val body = envelope.dropLast(1) + ",\"payload_hash\":${q(hex)},\"signature\":${q(Base64.getEncoder().encodeToString(sig))}}"
        return Bundle(id, body, hex, sig, canonical)
    }
}
