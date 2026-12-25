package org.bocw.platform.capture

import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import org.bocw.platform.capture.storage.FakeS3Storage
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.fieldops.FieldopsTestBase
import org.bocw.shared.canonical.CanonicalJson
import org.bocw.shared.id.Uuid7
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put

@TestConfiguration
class FakeS3Config {
    @Bean @Primary
    fun fakeS3(clock: Clock) = FakeS3Storage(clock)
}

class TestFile(val id: UUID, val bytes: ByteArray, val contentType: String, val docType: String? = null, val lang: String? = null) {
    val sha: String get() = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

class BundleSpec(
    val id: UUID = UUID.fromString(Uuid7.generate()),
    val scans: List<TestFile> = emptyList(),
    val voices: List<TestFile> = emptyList(),
    val fields: List<Triple<String, String, String>> = emptyList(),
    val workerId: UUID? = null,
    val shiftId: UUID? = null,
    val lat: Double = 17.385044,
    val lng: Double = 78.486671,
)

/** Helpers: signed bundle bodies, uploads into the fake S3, calls to the public and internal endpoints, contract fixtures. */
@Import(FakeS3Config::class)
abstract class CaptureTestBase : FieldopsTestBase() {
    @Autowired lateinit var s3: FakeS3Storage

    /** Jobs of earlier tests must not be claimed by this one: retire everything still open. */
    @org.junit.jupiter.api.BeforeEach
    fun retireOpenMlJobs() {
        owner.update("UPDATE job SET status = 'dead', locked_by = NULL, locked_until = NULL WHERE kind IN ('ocr', 'asr') AND status IN ('queued', 'running')")
    }

    companion object {
        const val SERVICE_TOKEN = "dev-ml-service-token"
        private val contractDir: Path = listOf("../docs/contracts", "docs/contracts").map { Path.of(it) }.first { Files.isDirectory(it) }
        fun fixture(name: String): String = Files.readString(contractDir.resolve(name))
    }

    fun scan(docType: String = "bocw_form_page1") = TestFile(UUID.randomUUID(), ("scan-" + UUID.randomUUID()).toByteArray(), "image/png", docType)
    fun voice(lang: String? = "bho") = TestFile(UUID.randomUUID(), ("audio-" + UUID.randomUUID()).toByteArray(), "audio/mp4", lang = lang)

    fun envelope(spec: BundleSpec): MutableMap<String, Any?> {
        val manifest = linkedMapOf<String, Any?>()
        if (spec.scans.isNotEmpty()) manifest["scans"] = spec.scans.map { mapOf("id" to it.id.toString(), "doc_type" to it.docType, "sha256" to it.sha, "content_type" to it.contentType, "size" to it.bytes.size) }
        if (spec.voices.isNotEmpty()) manifest["voice_notes"] = spec.voices.map { v ->
            linkedMapOf<String, Any?>("id" to v.id.toString(), "duration_s" to 12.5, "sha256" to v.sha, "size" to v.bytes.size).also { m -> v.lang?.let { m["language_hint"] = it } }
        }
        if (spec.fields.isNotEmpty()) manifest["fields"] = spec.fields.map { mapOf("field_key" to it.first, "value" to it.second, "source" to it.third) }
        return linkedMapOf<String, Any?>(
            "id" to spec.id.toString(), "captured_at" to clock.now.toString(), "lat" to spec.lat, "lng" to spec.lng, "gps_accuracy_m" to 8.5, "manifest" to manifest,
        ).also { e -> spec.shiftId?.let { e["shift_id"] = it.toString() }; spec.workerId?.let { e["worker_id"] = it.toString() } }
    }

    fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    /** Signs like the Android app: canonical JSON of the envelope -> SHA-256 -> ECDSA over the raw 32 hash bytes. */
    fun signedBody(env: Map<String, Any?>, kp: KeyPair, hashOverride: String? = null): String {
        val canonical = CanonicalJson.canonicalize(mapper.writeValueAsString(env))
        val hash = sha256(canonical.toByteArray())
        return mapper.writeValueAsString(env + mapOf("payload_hash" to (hashOverride ?: hex(hash)), "signature" to sign(kp, hash)))
    }

    fun bundleBody(spec: BundleSpec, kp: KeyPair): String = signedBody(envelope(spec), kp)

    fun postBundle(fx: Fx, body: String, token: String = techToken(fx.techId, fx.deviceId, fx.region)): MvcResult =
        mvc.perform(post("/v1/bundles").contentType(MediaType.APPLICATION_JSON).content(body).header("Authorization", "Bearer $token")).andReturn()

    fun createBundle(fx: Fx, spec: BundleSpec): MvcResult = postBundle(fx, bundleBody(spec, fx.kp)).also { check(it.response.status == 201) { "create failed ${it.response.status} ${it.response.contentAsString}" } }

    fun techTok(fx: Fx) = techToken(fx.techId, fx.deviceId, fx.region)

    /** Plays the phone: PUTs the bytes into the fake S3 under the key of each presigned URL (the staging key `incoming/bundles/...`). */
    fun uploadAll(spec: BundleSpec, vararg skip: UUID) {
        (spec.scans + spec.voices).filter { it.id !in skip }.forEach { f ->
            val kind = if (f in spec.scans) "scan" else "voice"
            s3.put(staged(spec.id, kind, f.id), f.bytes, f.contentType)
        }
    }

    fun staged(bundleId: UUID, kind: String, fileId: UUID) = "incoming/bundles/$bundleId/$kind/$fileId"

    /** The ml-worker's download of a job's decrypted input. */
    fun content(jobId: String, worker: String? = "ml-test", token: String? = SERVICE_TOKEN): MvcResult =
        mvc.perform(get("/internal/v1/jobs/$jobId/content").apply { token?.let { header("X-Service-Token", it) }; worker?.let { header("X-Ml-Worker-Id", it) } }).andReturn()

    fun completeUploads(fx: Fx, id: UUID, token: String = techTok(fx)): MvcResult =
        mvc.perform(post("/v1/bundles/$id/uploads/complete").header("Authorization", "Bearer $token")).andReturn()

    fun getBundle(id: UUID, token: String, reason: String? = null): MvcResult = mvc.perform(get("/v1/bundles/$id").apply { if (reason != null) param("reason", reason) }.header("Authorization", "Bearer $token")).andReturn()

    fun patchFields(id: UUID, token: String, body: Map<String, Any?>): MvcResult =
        mvc.perform(patch("/v1/bundles/$id/fields").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)).header("Authorization", "Bearer $token")).andReturn()

    fun attach(id: UUID, token: String, worker: UUID, sure: Boolean = false): MvcResult =
        mvc.perform(put("/v1/bundles/$id/worker").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(mapOf("worker_id" to worker, "same_person" to sure))).header("Authorization", "Bearer $token")).andReturn()

    // ---- internal (ml-worker) endpoints

    fun claim(kinds: List<String> = listOf("ocr", "asr"), max: Int = 50, token: String? = SERVICE_TOKEN, worker: String = "ml-test"): MvcResult =
        mvc.perform(post("/internal/v1/jobs/claim").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(mapOf("worker_id" to worker, "kinds" to kinds, "max" to max))).apply { token?.let { header("X-Service-Token", it) } }).andReturn()

    fun result(jobId: String, body: String, token: String? = SERVICE_TOKEN): MvcResult =
        mvc.perform(post("/internal/v1/jobs/$jobId/result").contentType(MediaType.APPLICATION_JSON).content(body).apply { token?.let { header("X-Service-Token", it) } }).andReturn()

    /** Claims everything due for this bundle's jobs (other tests' jobs are returned too: filter by bundle). */
    fun claimFor(bundleId: UUID, kinds: List<String> = listOf("ocr", "asr")): List<JsonNode> {
        val r = claim(kinds)
        check(r.response.status == 200) { "claim failed ${r.response.status}" }
        return json(r).filter { it["bundle_id"].asText() == bundleId.toString() }
    }

    fun ocrResultBody(fields: List<Triple<String, String, Double>>, engine: String = "mock-ocr"): String = mapper.writeValueAsString(
        mapOf("status" to "done", "error" to null, "asr" to null, "ocr" to mapOf("engine" to engine, "fields" to fields.map { (k, v, c) ->
            mapOf("field_key" to k, "value" to v, "value_en" to null, "script" to "en", "confidence" to c, "bbox" to listOf(0.1, 0.1, 0.5, 0.2))
        })),
    )

    fun keyOf(url: String): String = url.substringAfter("example.test/").substringBefore('?')

    /** Staging-aware: the key a presigned PUT targets without the `incoming/` prefix. */
    fun baseKeyOf(url: String): String = keyOf(url).removePrefix("incoming/")

    fun bundleAudit(action: String, entityId: UUID, reason: String? = null): Int = owner.queryForObject(
        "SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ? AND (?::text IS NULL OR reason = ?)", Int::class.java, action, entityId, reason, reason,
    )!!

    fun keyInfoOf(blob: ByteArray): Pair<String, String> = owner.queryForMap("SELECT owner_type, purpose FROM data_key WHERE id = ?", FieldCipher.keyIdOf(blob)).let { it["owner_type"] as String to it["purpose"] as String }

    fun field(detail: JsonNode, key: String): JsonNode? = detail["fields"].firstOrNull { it["field_key"].asText() == key }
}
