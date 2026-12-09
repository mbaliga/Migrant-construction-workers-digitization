package support.ankita.api.signing

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.bocw.shared.canonical.CanonicalJson
import support.ankita.api.ApiJson
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.util.Base64

/**
 * Canonical JSON and request signing exactly as `docs/signing.md` defines them. Canonicalisation is the repo's
 * shared-model `CanonicalJson` (the same code the server runs), so the bytes signed here are the bytes it verifies.
 */
object Canonical {
    fun string(value: JsonElement): String = CanonicalJson.canonicalize(ApiJson.encodeToString(JsonElement.serializer(), value))
    fun bytes(value: JsonElement): ByteArray = string(value).encodeToByteArray()

    /** A JSON number written as a plain decimal (never `Double.toString`, which can emit exponents). */
    fun decimal(value: BigDecimal): JsonElement = JsonUnquotedLiteral(value.stripTrailingZeros().toPlainString().let { if (it == "-0") "0" else it })

    /** Coordinates rounded to 6 decimals (about 0.1 m), as the signing doc recommends. */
    fun coordinate(deg: Double): JsonElement = decimal(BigDecimal.valueOf(deg).setScale(6, RoundingMode.HALF_UP))

    fun metres(m: Double): JsonElement = decimal(BigDecimal.valueOf(m).setScale(2, RoundingMode.HALF_UP))
}

/** `bocw-tech-login/v1\n{challenge_id}\n{nonce}\n{device_id}\n{employee_code}`, UTF-8 (TechLoginChallenge on the server). */
object TechLoginSigning {
    fun message(challengeId: String, nonceBase64: String, deviceId: String, employeeCode: String): ByteArray =
        "bocw-tech-login/v1\n$challengeId\n$nonceBase64\n$deviceId\n$employeeCode".encodeToByteArray()

    suspend fun signature(signer: Signer, challengeId: String, nonceBase64: String, deviceId: String, employeeCode: String): String =
        Base64.getEncoder().encodeToString(signer.sign(message(challengeId, nonceBase64, deviceId, employeeCode)))
}

/** One check-in or check-out, before signing. [nonce] must be single use (a random UUID without dashes). */
data class ShiftEvent(
    val kind: Kind,
    val techId: String,
    val deviceId: String,
    val siteId: String,
    val lat: Double,
    val lng: Double,
    val accuracyM: Double,
    /** ISO-8601 UTC ending in Z. */
    val deviceTimestamp: String,
    val nonce: String,
    val mockLocation: Boolean = false,
    /** Binds the signature to one endpoint (recommended by docs/signing.md; optional on the wire). */
    val bindEvent: Boolean = true,
) {
    enum class Kind(val wire: String) { CHECK_IN("check_in"), CHECK_OUT("check_out") }
}

object ShiftEventSigning {
    fun payload(e: ShiftEvent): JsonObject = JsonObject(
        listOfNotNull(
            "tech_id" to JsonPrimitive(e.techId),
            "device_id" to JsonPrimitive(e.deviceId),
            "lat" to Canonical.coordinate(e.lat),
            "lng" to Canonical.coordinate(e.lng),
            "accuracy" to Canonical.metres(e.accuracyM),
            "device_timestamp" to JsonPrimitive(e.deviceTimestamp),
            "site_id" to JsonPrimitive(e.siteId),
            "nonce" to JsonPrimitive(e.nonce),
            "mock_location" to JsonPrimitive(e.mockLocation),
            if (e.bindEvent) "event" to JsonPrimitive(e.kind.wire) else null,
        ).toMap(),
    )

    /**
     * Signed request body `{"payload":{...},"signature":"<base64 DER>"}`. The payload is sent in canonical form so a
     * retry after a lost response re-sends identical bytes (the server answers 200 `replayed` instead of 409).
     */
    suspend fun signedBody(signer: Signer, e: ShiftEvent): String {
        val canonical = Canonical.string(payload(e))
        val sig = Base64.getEncoder().encodeToString(signer.sign(canonical.encodeToByteArray()))
        return """{"payload":$canonical,"signature":"$sig"}"""
    }
}

/**
 * Capture bundles: the signed object is the whole envelope (body without `payload_hash` and `signature`);
 * `payload_hash` = hex SHA-256 of its canonical bytes, and the signature is over the 32 raw digest bytes.
 */
object BundleSigning {
    data class Sealed(val body: JsonObject, val payloadHash: String)

    suspend fun seal(signer: Signer, envelope: JsonObject): Sealed {
        require("payload_hash" !in envelope && "signature" !in envelope) { "envelope must not contain payload_hash or signature" }
        val digest = MessageDigest.getInstance("SHA-256").digest(Canonical.bytes(envelope))
        val hash = digest.joinToString("") { "%02x".format(it) }
        val sig = Base64.getEncoder().encodeToString(signer.sign(digest))
        val body = JsonObject(envelope + mapOf("payload_hash" to JsonPrimitive(hash), "signature" to JsonPrimitive(sig)))
        return Sealed(body, hash)
    }
}
