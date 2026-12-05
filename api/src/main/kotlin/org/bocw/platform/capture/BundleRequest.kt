package org.bocw.platform.capture

import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import org.bocw.platform.common.ApiException
import org.bocw.shared.canonical.CanonicalJson
import org.bocw.shared.canonical.CanonicalJsonException
import org.bocw.shared.canonical.Json
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus

data class ScanItem(val id: UUID, val docType: String, val sha256: String, val contentType: String, val size: Long)
data class VoiceItem(val id: UUID, val durationS: Double, val sha256: String, val contentType: String, val size: Long, val languageHint: String?)
data class TypedField(val fieldKey: String, val value: String, val source: String)

/** A syntactically valid `POST /v1/bundles` body. Nothing here is trusted until the hash and signature are verified. */
class ParsedBundle(
    val id: UUID, val shiftId: UUID?, val workerId: UUID?, val capturedAt: Instant,
    val lat: Double, val lng: Double, val gpsAccuracyM: Double,
    val payloadHash: ByteArray, val signature: ByteArray,
    val scans: List<ScanItem>, val voiceNotes: List<VoiceItem>, val fields: List<TypedField>,
    /** Canonical JSON of the request body without `payload_hash` and `signature`: the bytes whose SHA-256 is `payload_hash`. */
    val canonicalPayload: String,
) {
    val computedHash: ByteArray by lazy { MessageDigest.getInstance("SHA-256").digest(canonicalPayload.encodeToByteArray()) }
}

class BundleValidationException(val errors: List<Pair<String, String>>) : RuntimeException("validation failed")

object FieldKeys {
    /** `worker.full_name`, `dependant[0].name`, `enrollment.declared_on` ... */
    val PATTERN = Regex("[a-z][a-z0-9_]{0,40}(\\[[0-9]{1,2}])?\\.[a-z][a-z0-9_]{0,60}")
    const val MAX_VALUE_LENGTH = 2000
}

object BundleRequestParser {
    private val TOP = setOf("id", "shift_id", "worker_id", "captured_at", "lat", "lng", "gps_accuracy_m", "payload_hash", "signature", "manifest")
    private val SCAN_KEYS = setOf("id", "doc_type", "sha256", "content_type", "size")
    private val VOICE_KEYS = setOf("id", "duration_s", "sha256", "size", "language_hint", "content_type")
    private val FIELD_KEYS = setOf("field_key", "value", "source")
    private val MANIFEST_KEYS = setOf("scans", "voice_notes", "fields")
    private val HEX64 = Regex("[0-9a-f]{64}")
    private val DOC_TYPE = Regex("[a-z][a-z0-9_]{1,39}")
    private val LANG = Regex("[a-z]{2,3}(-[A-Za-z]{2,4})?")
    val SCAN_TYPES = setOf("image/jpeg", "image/png", "image/webp")
    val AUDIO_TYPES = setOf("audio/mp4", "audio/aac", "audio/mpeg", "audio/ogg", "audio/webm", "audio/wav", "audio/x-wav", "audio/3gpp", "audio/amr")
    const val DEFAULT_AUDIO_TYPE = "audio/mp4"

    fun parse(raw: String, limits: CaptureProperties): ParsedBundle {
        val root = try { CanonicalJson.parse(raw) } catch (e: CanonicalJsonException) {
            throw ApiException(HttpStatus.BAD_REQUEST, "malformed_json", "Request body is not valid JSON")
        } as? Json.Obj ?: throw ApiException(HttpStatus.BAD_REQUEST, "malformed_json", "Request body must be a JSON object")
        val errors = mutableListOf<Pair<String, String>>()
        val f = root.fields
        (f.keys - TOP).forEach { errors += "body.unknown_field" to "not_allowed" }

        fun str(obj: Map<String, Json>, name: String, path: String, required: Boolean = true): String? = when (val v = obj[name]) {
            null, Json.Null -> { if (required) errors += "$path$name" to "required"; null }
            is Json.Str -> v.value
            else -> { errors += "$path$name" to "not_string"; null }
        }
        fun uuid(obj: Map<String, Json>, name: String, path: String, v7: Boolean, required: Boolean = true): UUID? {
            val s = str(obj, name, path, required) ?: return null
            val ok = if (v7) Uuid7.isValid(s.lowercase()) else runCatching { UUID.fromString(s) }.isSuccess
            if (!ok) { errors += "$path$name" to (if (v7) "invalid_uuid_v7" else "invalid_uuid"); return null }
            return UUID.fromString(s)
        }
        fun num(obj: Map<String, Json>, name: String, path: String, min: Double, max: Double): Double? {
            val n = obj[name] as? Json.Num ?: run { errors += "$path$name" to (if (obj[name] == null) "required" else "not_number"); return null }
            val d = runCatching { BigDecimal(n.text).toDouble() }.getOrNull()
            if (d == null || d < min || d > max) { errors += "$path$name" to "out_of_range"; return null }
            return d
        }
        fun size(obj: Map<String, Json>, path: String, max: Long): Long? {
            val n = obj["size"] as? Json.Num ?: run { errors += "${path}size" to (if (obj["size"] == null) "required" else "not_number"); return null }
            val v = runCatching { BigDecimal(n.text).longValueExact() }.getOrNull()
            if (v == null || v <= 0 || v > max) { errors += "${path}size" to "out_of_range"; return null }
            return v
        }
        fun sha(obj: Map<String, Json>, path: String): String? =
            str(obj, "sha256", path)?.lowercase()?.also { if (!HEX64.matches(it)) { errors += "${path}sha256" to "invalid_hex_sha256" } }?.takeIf { HEX64.matches(it) }

        val id = uuid(f, "id", "", v7 = true)
        val shiftId = uuid(f, "shift_id", "", v7 = false, required = false)
        val workerId = uuid(f, "worker_id", "", v7 = false, required = false)
        val capturedAt = str(f, "captured_at", "")?.let {
            try { Instant.parse(it).truncatedTo(ChronoUnit.MICROS) } catch (e: DateTimeParseException) { errors += "captured_at" to "invalid_utc_timestamp"; null }
        }
        val lat = num(f, "lat", "", -90.0, 90.0)
        val lng = num(f, "lng", "", -180.0, 180.0)
        val acc = num(f, "gps_accuracy_m", "", 0.0, 100_000.0)
        val hash = str(f, "payload_hash", "")?.lowercase()?.takeIf { HEX64.matches(it) }.also { if (it == null && f["payload_hash"] != null) errors += "payload_hash" to "invalid_hex_sha256" }
        val sig = str(f, "signature", "")?.let { s -> runCatching { Base64.getDecoder().decode(s.trim()) }.getOrNull()?.takeIf { it.isNotEmpty() && it.size <= 200 } }
            .also { if (it == null && f["signature"] != null) errors += "signature" to "invalid_base64_der" }

        val scans = mutableListOf<ScanItem>(); val voices = mutableListOf<VoiceItem>(); val fields = mutableListOf<TypedField>()
        val manifest = f["manifest"] as? Json.Obj
        if (manifest == null) errors += "manifest" to (if (f["manifest"] == null) "required" else "not_object")
        else {
            (manifest.fields.keys - MANIFEST_KEYS).forEach { errors += "manifest.unknown_field" to "not_allowed" }
            fun items(name: String, max: Int): List<Map<String, Json>> {
                val a = manifest.fields[name] ?: return emptyList()
                if (a !is Json.Arr) { errors += "manifest.$name" to "not_array"; return emptyList() }
                if (a.items.size > max) { errors += "manifest.$name" to "too_many"; return emptyList() }
                return a.items.mapIndexedNotNull { i, it -> (it as? Json.Obj)?.fields ?: run { errors += "manifest.$name[$i]" to "not_object"; null } }
            }
            items("scans", limits.maxScans).forEachIndexed { i, o ->
                val p = "manifest.scans[$i]."
                (o.keys - SCAN_KEYS).forEach { errors += "${p}unknown_field" to "not_allowed" }
                val sid = uuid(o, "id", p, v7 = false); val dt = str(o, "doc_type", p)?.also { if (!DOC_TYPE.matches(it)) errors += "${p}doc_type" to "invalid_doc_type" }
                val ct = str(o, "content_type", p)?.also { if (it !in SCAN_TYPES) errors += "${p}content_type" to "unsupported_content_type" }
                val sh = sha(o, p); val sz = size(o, p, limits.maxScanBytes)
                if (sid != null && dt != null && DOC_TYPE.matches(dt) && ct != null && ct in SCAN_TYPES && sh != null && sz != null) scans += ScanItem(sid, dt, sh, ct, sz)
            }
            items("voice_notes", limits.maxVoiceNotes).forEachIndexed { i, o ->
                val p = "manifest.voice_notes[$i]."
                (o.keys - VOICE_KEYS).forEach { errors += "${p}unknown_field" to "not_allowed" }
                val vid = uuid(o, "id", p, v7 = false); val dur = num(o, "duration_s", p, 0.0, 3600.0)
                val sh = sha(o, p); val sz = size(o, p, limits.maxVoiceBytes)
                val lang = str(o, "language_hint", p, required = false)?.also { if (!LANG.matches(it)) errors += "${p}language_hint" to "invalid_language" }
                val ct = str(o, "content_type", p, required = false) ?: DEFAULT_AUDIO_TYPE
                if (ct !in AUDIO_TYPES) errors += "${p}content_type" to "unsupported_content_type"
                if (vid != null && dur != null && sh != null && sz != null && ct in AUDIO_TYPES && (lang == null || LANG.matches(lang))) voices += VoiceItem(vid, dur, sh, ct, sz, lang)
            }
            items("fields", limits.maxFields).forEachIndexed { i, o ->
                val p = "manifest.fields[$i]."
                (o.keys - FIELD_KEYS).forEach { errors += "${p}unknown_field" to "not_allowed" }
                val key = str(o, "field_key", p)?.also { if (!FieldKeys.PATTERN.matches(it)) errors += "${p}field_key" to "invalid_field_key" }
                val value = str(o, "value", p)?.also { if (it.length > FieldKeys.MAX_VALUE_LENGTH) errors += "${p}value" to "too_long" }
                val source = str(o, "source", p)?.also { if (it != "typed" && it != "corrected") errors += "${p}source" to "invalid_source" }
                if (key != null && FieldKeys.PATTERN.matches(key) && value != null && value.length <= FieldKeys.MAX_VALUE_LENGTH && (source == "typed" || source == "corrected")) fields += TypedField(key, value, source)
            }
            if (scans.size + voices.size + fields.size == 0 && errors.isEmpty()) errors += "manifest" to "empty_bundle"
            val ids = scans.map { it.id } + voices.map { it.id }
            if (ids.size != ids.toSet().size) errors += "manifest" to "duplicate_file_id"
            if (fields.map { it.fieldKey to it.source }.let { it.size != it.toSet().size }) errors += "manifest.fields" to "duplicate_field"
        }
        if (errors.isNotEmpty() || id == null || capturedAt == null || lat == null || lng == null || acc == null || hash == null || sig == null) {
            throw BundleValidationException(errors.distinct())
        }
        val canonical = CanonicalJson.write(Json.Obj(f - "payload_hash" - "signature"))
        return ParsedBundle(id, shiftId, workerId, capturedAt, lat, lng, acc, hexToBytes(hash), sig, scans, voices, fields, canonical)
    }

    fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}
