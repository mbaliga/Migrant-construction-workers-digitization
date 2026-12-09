package org.bocw.platform.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.capture.storage.EncryptedObjects
import org.bocw.platform.capture.storage.ObjectOwner
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.jobs.ClaimedJob
import org.bocw.platform.jobs.DeadJob
import org.bocw.platform.jobs.DeadJobListener
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * The api side of the ml-worker contract: hands out ocr/asr jobs, serves their DECRYPTED input through [content] (the scan or audio is
 * stored encrypted; the ml-worker never gets keys or storage URLs for it) and ingests results. The ml-worker never touches Postgres or
 * keys; this service encrypts and writes `field_value` / `document_scan` / `voice_note` as the SYSTEM actor.
 *
 * Results are idempotent: a redelivered result rewrites the same rows (OCR values a human already confirmed are kept), a result
 * for a finished job is a no-op, and bundle status is recomputed from stored state, never incrementally.
 */
@Service
class MlJobService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val queue: JobQueue,
    private val objects: EncryptedObjects,
    private val crypto: BundleCrypto,
    private val review: BundleReview,
    private val audit: AuditService,
    private val app: AppProperties,
    private val clock: Clock,
    extensionProvider: org.springframework.beans.factory.ObjectProvider<MlJobExtension>,
) : DeadJobListener {
    private val json = ObjectMapper()
    private val ML_KINDS = setOf(JobKind.OCR, JobKind.ASR)
    private val extensions: Map<JobKind, MlJobExtension> by lazy { extensionProvider.orderedStream().toList().flatMap { e -> e.kinds.map { it to e } }.toMap() }
    private val claimableKinds: Set<JobKind> get() = ML_KINDS + extensions.keys

    // ------------------------------------------------------------------ claim

    fun claim(req: ClaimRequest): List<ClaimedJobDto> {
        val errors = mutableListOf<Pair<String, String>>()
        val kinds = req.kinds.mapNotNull { k -> JobKind.entries.firstOrNull { it.wire == k }?.takeIf { it in claimableKinds } ?: run { errors += "kinds" to "unsupported_kind"; null } }.toSet()
        if (req.workerId.isBlank() || req.workerId.length > 100) errors += "worker_id" to "invalid"
        if (req.max !in 1..50) errors += "max" to "out_of_range"
        if (kinds.isEmpty() && errors.isEmpty()) errors += "kinds" to "required"
        if (errors.isNotEmpty()) throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))
        val ttl = Duration.ofSeconds(app.storage.presignTtlSeconds)
        // jobs whose lease expired on their last attempt die inside recovery: close their bundles here, not only in the in-process poller
        queue.recoverExpired().forEach { onDead(it) }
        return queue.claim(kinds, req.workerId, req.max).mapNotNull { job ->
            val p = job.payload
            val out = json.createObjectNode()
            extensions[job.kind]?.let { ext ->
                val payload = ext.claimPayload(job, ttl)
                if (payload == null) { queue.complete(job.id); return@mapNotNull null }
                return@mapNotNull ClaimedJobDto(job.id, job.kind.wire, job.bundleId, job.attempt, payload)
            }
            when (job.kind) {
                JobKind.OCR -> {
                    out.put("scan_id", p.path("scan_id").asText()).put("doc_type", p.path("doc_type").asText()).put("template", p.path("template").asText())
                        .put("page", p.path("page").asInt()).put("content_path", contentPath(job.id))
                    out.set<com.fasterxml.jackson.databind.JsonNode>("script_hints", p.path("script_hints"))
                }
                else -> {
                    out.put("voice_note_id", p.path("voice_note_id").asText()).put("content_path", contentPath(job.id))
                    if (p.path("language_hint").isTextual) out.put("language_hint", p.path("language_hint").asText()) else out.putNull("language_hint")
                }
            }
            ClaimedJobDto(job.id, job.kind.wire, job.bundleId, job.attempt, out)
        }
    }

    // ------------------------------------------------------------------ content (decrypted input of a leased job)

    private class LeasedJob(val status: String, val kind: JobKind, val bundleId: UUID?, val payload: com.fasterxml.jackson.databind.JsonNode, val lockedBy: String?)

    /**
     * The decrypted scan / audio of a job, for the ml-worker that holds its lease (`X-Ml-Worker-Id` = the `worker_id` it claimed with).
     * The ml-worker never receives keys or storage URLs for personal objects: the api decrypts and streams. 404 unknown job, 409
     * `job_not_running` (finished, dead or re-queued), 403 `job_not_leased` (another worker's lease), 410 `content_unavailable` (object
     * gone, never encrypted, or the owner was erased). Every read is audited (`job.content_read`, ids only).
     */
    fun content(jobId: UUID, mlWorkerId: String?): JobContent {
        val job = named.query("SELECT status, kind, bundle_id, payload::text, locked_by FROM job WHERE id = :id AND kind IN (:kinds)", mapOf("id" to jobId, "kinds" to claimableKinds.map { it.wire })) { rs, _ ->
            LeasedJob(rs.getString(1), JobKind.fromWire(rs.getString(2)), rs.getObject(3, UUID::class.java), json.readTree(rs.getString(4)), rs.getString(5))
        }.firstOrNull() ?: throw NotFoundException("Job not found", "job_not_found")
        if (job.status != "running") throw ApiException(HttpStatus.CONFLICT, "job_not_running", "Job is not running")
        if (mlWorkerId.isNullOrBlank() || mlWorkerId != job.lockedBy) throw ApiException(HttpStatus.FORBIDDEN, "job_not_leased", "Job is leased to another worker")
        val out = try {
            extensions[job.kind]?.let { it.content(jobId, job.payload) } ?: when (job.kind) {
                JobKind.OCR -> fileContent(job.bundleId, "scan", job.payload.path("scan_id").asText())
                JobKind.ASR -> fileContent(job.bundleId, "voice_note", job.payload.path("voice_note_id").asText())
                else -> null
            }
        } catch (e: CryptoException) {
            null   // crypto-shredded owner, or a tampered/moved object: never served
        } ?: throw ApiException(HttpStatus.GONE, "content_unavailable", "The job's content is no longer available")
        audit.recordAs(AuditActor.SYSTEM, "job.content_read", "job", jobId, detail = mapOf("kind" to job.kind.wire, "ml_worker" to mlWorkerId.take(100)))
        return out
    }

    private fun fileContent(bundleId: UUID?, kind: String, idText: String): JobContent? {
        val b = bundleId ?: return null
        val id = runCatching { UUID.fromString(idText) }.getOrNull() ?: return null
        val table = if (kind == "scan") "document_scan" else "voice_note"
        val keyCol = if (kind == "scan") "object_key" else "audio_object_key"
        val row = tx.run(RlsContext.system()) {
            named.query(
                """SELECT f.$keyCol, f.content_dek_enc, f.content_type, c.worker_id FROM $table f JOIN capture_bundle c ON c.id = f.bundle_id
                   WHERE f.id = :id AND f.bundle_id = :b AND f.deleted_at IS NULL AND f.upload_status = 'uploaded'""",
                mapOf("id" to id, "b" to b),
            ) { rs, _ -> listOf(rs.getString(1), rs.getBytes(2), rs.getString(3), rs.getObject(4, UUID::class.java)) }.firstOrNull()
        } ?: return null
        val dek = row[1] as ByteArray? ?: return null   // uploaded before V82 (plaintext object): refused, see TODO-PRODUCTION
        val workerId = row[3] as UUID?
        val owner = ObjectOwner(crypto.owner(workerId, b), crypto.purpose(workerId, null), table, id)
        val bytes = objects.open(row[0] as String, dek, owner) ?: return null
        return JobContent(bytes, (row[2] as String?) ?: "application/octet-stream")
    }

    // ------------------------------------------------------------------ result

    private class JobRow(val status: String, val kind: JobKind, val bundleId: UUID?, val payload: com.fasterxml.jackson.databind.JsonNode)

    fun result(jobId: UUID, req: MlResultRequest) {
        val job = named.query("SELECT status, kind, bundle_id, payload::text FROM job WHERE id = :id AND kind IN (:kinds)", mapOf("id" to jobId, "kinds" to claimableKinds.map { it.wire })) { rs, _ ->
            JobRow(rs.getString(1), JobKind.fromWire(rs.getString(2)), rs.getObject(3, UUID::class.java), json.readTree(rs.getString(4)))
        }.firstOrNull() ?: throw NotFoundException("Job not found", "job_not_found")
        if (job.status == "done") return
        if (job.status == "dead") throw ApiException(HttpStatus.CONFLICT, "job_dead", "Job has exhausted its attempts")
        extensions[job.kind]?.let { ext ->
            when (req.status) {
                "failed" -> {
                    val outcome = queue.fail(jobId, (req.error ?: "worker reported failure").take(300))
                    if (outcome?.dead == true) ext.onDead(DeadJob(jobId, job.kind, null, job.payload, req.error))
                }
                "done" -> ext.applyResult(jobId, job.payload, req)
                else -> throw invalid("status" to "must_be_done_or_failed")
            }
            return
        }
        val bundleId = job.bundleId ?: throw ApiException(HttpStatus.CONFLICT, "job_without_bundle", "Job has no bundle")

        when (req.status) {
            "failed" -> {
                val outcome = queue.fail(jobId, (req.error ?: "worker reported failure").take(300))
                if (outcome?.dead == true) onDead(DeadJob(jobId, job.kind, bundleId, job.payload, req.error))
                return
            }
            "done" -> Unit
            else -> throw invalid("status" to "must_be_done_or_failed")
        }
        when (job.kind) {
            JobKind.OCR -> applyOcr(jobId, bundleId, job.payload.path("scan_id").asText(), req.ocr ?: throw invalid("ocr" to "required_for_ocr_job"))
            else -> applyAsr(jobId, bundleId, job.payload.path("voice_note_id").asText(), req.asr ?: throw invalid("asr" to "required_for_asr_job"))
        }
    }

    private fun invalid(vararg errors: Pair<String, String>) =
        ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))

    /** Locks the bundle row (serialises concurrent results) and returns its worker id, null when the worker is not known yet. */
    private fun lockBundle(bundleId: UUID): UUID? {
        val rows = named.query("SELECT worker_id FROM capture_bundle WHERE id = :b FOR UPDATE", mapOf("b" to bundleId)) { rs, _ -> listOf(rs.getObject(1, UUID::class.java)) }
        return (rows.firstOrNull() ?: throw ApiException(HttpStatus.CONFLICT, "bundle_missing", "Bundle no longer exists")).single()
    }

    private fun applyOcr(jobId: UUID, bundleId: UUID, scanIdText: String, ocr: OcrResultDto) {
        val errors = mutableListOf<Pair<String, String>>()
        if (ocr.engine.isBlank() || ocr.engine.length > 100) errors += "ocr.engine" to "invalid"
        if (ocr.fields.size > 500) errors += "ocr.fields" to "too_many"
        ocr.fields.forEachIndexed { i, f ->
            if (!FieldKeys.PATTERN.matches(f.fieldKey)) errors += "ocr.fields[$i].field_key" to "invalid_field_key"
            if (f.value.length > FieldKeys.MAX_VALUE_LENGTH || (f.valueEn?.length ?: 0) > FieldKeys.MAX_VALUE_LENGTH) errors += "ocr.fields[$i].value" to "too_long"
            if (!f.confidence.isFinite() || f.confidence < 0.0 || f.confidence > 1.0) errors += "ocr.fields[$i].confidence" to "out_of_range"
            if (f.script != null && f.script !in setOf("te", "en", "mixed")) errors += "ocr.fields[$i].script" to "invalid"
            if (f.bbox != null && (f.bbox.size != 4 || f.bbox.any { !it.isFinite() })) errors += "ocr.fields[$i].bbox" to "invalid"
        }
        val scanId = runCatching { UUID.fromString(scanIdText) }.getOrNull() ?: throw invalid("job" to "bad_payload")
        if (errors.isNotEmpty()) throw invalid(*errors.toTypedArray())

        val fields = LinkedHashMap<String, OcrFieldDto>()
        ocr.fields.filter { it.value.isNotBlank() }.forEach { fields[it.fieldKey] = it }   // blank cells carry nothing; last duplicate wins
        tx.run(RlsContext.system()) {
            val workerId = lockBundle(bundleId)
            if (named.queryForObject("SELECT count(*) FROM document_scan WHERE id = :s AND bundle_id = :b", mapOf("s" to scanId, "b" to bundleId), Int::class.java) == 0) {
                throw ApiException(HttpStatus.CONFLICT, "scan_missing", "Scan no longer exists")
            }
            for (f in fields.values) {
                upsertField(bundleId, workerId, f.fieldKey, f.value, f.valueEn, f.script, f.bbox, f.confidence, "ocr")
            }
            val meta = json.createArrayNode()
            val full = json.createArrayNode()
            for (f in ocr.fields) {
                val social = BundleCrypto.isRestricted(f.fieldKey)
                meta.addObject().put("field_key", f.fieldKey).put("confidence", f.confidence).put("script", f.script).also { n -> n.set<com.fasterxml.jackson.databind.JsonNode>("bbox", f.bbox?.let { b -> json.valueToTree(b) } ?: json.nullNode()) }
                // the full payload keeps values except restricted fields (item 2, Aadhaar number), which only ever live under their own keys
                full.addObject().put("field_key", f.fieldKey).put("value", if (social) null else f.value).put("value_en", if (social) null else f.valueEn).put("confidence", f.confidence)
            }
            named.update(
                """UPDATE document_scan SET ocr_engine = :engine, ocr_status = 'done', ocr_raw = CAST(:meta AS jsonb), ocr_raw_enc = :enc, updated_at = now(), version = version + 1 WHERE id = :s""",
                mapOf("engine" to ocr.engine, "meta" to meta.toString(), "s" to scanId, "enc" to crypto.enc(workerId, bundleId, "document_scan", "ocr_raw_enc", scanId, full.toString())),
            )
            review.touch(bundleId)
            review.refresh(bundleId)
            queue.complete(jobId, evenIfRequeued = true)
        }
        audit.recordAs(AuditActor.SYSTEM, "bundle.ocr_result", "capture_bundle", bundleId, detail = mapOf("job_id" to jobId.toString(), "fields" to fields.size.toString()))
    }

    private fun applyAsr(jobId: UUID, bundleId: UUID, voiceIdText: String, asr: AsrResultDto) {
        val errors = mutableListOf<Pair<String, String>>()
        if (asr.engine.isBlank() || asr.engine.length > 100) errors += "asr.engine" to "invalid"
        if (asr.detectedLanguage.isBlank() || asr.detectedLanguage.length > 16) errors += "asr.detected_language" to "invalid"
        if (asr.transcriptOrig.length > 200_000 || asr.transcriptEn.length > 200_000) errors += "asr.transcript" to "too_long"
        if (!asr.confidence.isFinite() || asr.confidence < 0.0 || asr.confidence > 1.0) errors += "asr.confidence" to "out_of_range"
        if (asr.facts.size > 50) errors += "asr.facts" to "too_many"
        asr.facts.forEachIndexed { i, f ->
            if (f.type.isBlank() || f.type.length > 40) errors += "asr.facts[$i].type" to "invalid"
            if (!f.confidence.isFinite() || f.confidence < 0.0 || f.confidence > 1.0) errors += "asr.facts[$i].confidence" to "out_of_range"
        }
        val voiceId = runCatching { UUID.fromString(voiceIdText) }.getOrNull() ?: throw invalid("job" to "bad_payload")
        if (errors.isNotEmpty()) throw invalid(*errors.toTypedArray())

        tx.run(RlsContext.system()) {
            val workerId = lockBundle(bundleId)
            if (named.queryForObject("SELECT count(*) FROM voice_note WHERE id = :v AND bundle_id = :b", mapOf("v" to voiceId, "b" to bundleId), Int::class.java) == 0) {
                throw ApiException(HttpStatus.CONFLICT, "voice_note_missing", "Voice note no longer exists")
            }
            val factsFull: ArrayNode = json.createArrayNode()
            val factsMeta: ArrayNode = json.createArrayNode()
            asr.facts.forEach { f ->
                factsFull.addObject().put("type", f.type).put("confidence", f.confidence).also { n -> n.set<com.fasterxml.jackson.databind.JsonNode>("value", f.value ?: json.nullNode()) }
                factsMeta.addObject().put("type", f.type).put("confidence", f.confidence)
            }
            named.update(
                """UPDATE voice_note SET asr_engine = :engine, asr_status = 'done', detected_language = :lang, asr_confidence = :conf,
                          transcript_orig_enc = :orig, transcript_en_enc = :en, extracted_facts = CAST(:meta AS jsonb), extracted_facts_enc = :facts,
                          updated_at = now(), version = version + 1 WHERE id = :v""",
                mapOf(
                    "engine" to asr.engine, "lang" to asr.detectedLanguage, "conf" to asr.confidence, "v" to voiceId, "meta" to factsMeta.toString(),
                    "orig" to crypto.enc(workerId, bundleId, "voice_note", "transcript_orig_enc", voiceId, asr.transcriptOrig),
                    "en" to crypto.enc(workerId, bundleId, "voice_note", "transcript_en_enc", voiceId, asr.transcriptEn),
                    "facts" to crypto.enc(workerId, bundleId, "voice_note", "extracted_facts_enc", voiceId, factsFull.toString()),
                ),
            )
            // facts with a canonical field become `voice` field values (suggestions: they never outrank ocr/typed/corrected)
            asr.facts.forEach { f ->
                val key = VOICE_FIELD_KEYS[f.type] ?: return@forEach
                val text = f.value?.path(VOICE_FACT_PROPERTY[f.type] ?: "value")?.takeIf { it.isValueNode && !it.isNull }?.asText()?.takeIf { it.isNotBlank() && it.length <= FieldKeys.MAX_VALUE_LENGTH } ?: return@forEach
                upsertField(bundleId, workerId, key, text, text, null, null, f.confidence, "voice")
            }
            review.touch(bundleId)
            review.refresh(bundleId)
            queue.complete(jobId, evenIfRequeued = true)
        }
        audit.recordAs(AuditActor.SYSTEM, "bundle.asr_result", "capture_bundle", bundleId, detail = mapOf("job_id" to jobId.toString(), "facts" to asr.facts.size.toString()))
    }

    /** Insert or refresh the (bundle, key, source) row. A value somebody already confirmed is never overwritten by a later machine result. */
    private fun upsertField(bundleId: UUID, workerId: UUID?, key: String, value: String, valueEn: String?, script: String?, bbox: List<Double>?, confidence: Double, source: String) {
        val existing = named.query("SELECT id, confirmed_by FROM field_value WHERE bundle_id = :b AND field_key = :k AND source = :s", mapOf("b" to bundleId, "k" to key, "s" to source)) { rs, _ ->
            rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java)
        }.firstOrNull()
        if (existing != null && existing.second != null) return
        val id = existing?.first ?: UUID.fromString(Uuid7.generate())
        val valueEnc = crypto.enc(workerId, bundleId, "field_value", "value_enc", id, value, key)
        val valueEnEnc = valueEn?.let { crypto.enc(workerId, bundleId, "field_value", "value_en_enc", id, it, key) }
        val bboxJson = bbox?.let { json.writeValueAsString(it) }
        if (existing == null) {
            named.update(
                "INSERT INTO field_value (id, bundle_id, field_key, value_enc, value_en_enc, script, bbox, source, confidence) VALUES (:id, :b, :k, :v, :ve, :script, CAST(:bbox AS jsonb), :s, :c)",
                mapOf("id" to id, "b" to bundleId, "k" to key, "v" to valueEnc, "ve" to valueEnEnc, "script" to script, "bbox" to bboxJson, "s" to source, "c" to confidence),
            )
        } else {
            named.update(
                "UPDATE field_value SET value_enc = :v, value_en_enc = :ve, script = :script, bbox = CAST(:bbox AS jsonb), confidence = :c, updated_at = now(), version = version + 1 WHERE id = :id",
                mapOf("id" to id, "v" to valueEnc, "ve" to valueEnEnc, "script" to script, "bbox" to bboxJson, "c" to confidence),
            )
        }
    }

    // ------------------------------------------------------------------ dead jobs

    /** A job ran out of attempts: mark its file failed and send the bundle to a human (needs_review). */
    override fun onDead(job: DeadJob) {
        extensions[job.kind]?.let { return it.onDead(job) }
        val bundleId = job.bundleId ?: return
        if (job.kind !in ML_KINDS) return
        tx.run(RlsContext.system()) {
            if (named.query("SELECT 1 FROM capture_bundle WHERE id = :b FOR UPDATE", mapOf("b" to bundleId)) { _, _ -> 1 }.isEmpty()) return@run
            when (job.kind) {
                JobKind.OCR -> runCatching { UUID.fromString(job.payload.path("scan_id").asText()) }.getOrNull()?.let {
                    named.update("UPDATE document_scan SET ocr_status = 'failed', updated_at = now() WHERE id = :id AND ocr_status = 'pending'", mapOf("id" to it))
                }
                else -> runCatching { UUID.fromString(job.payload.path("voice_note_id").asText()) }.getOrNull()?.let {
                    named.update("UPDATE voice_note SET asr_status = 'failed', updated_at = now() WHERE id = :id AND asr_status = 'pending'", mapOf("id" to it))
                }
            }
            review.touch(bundleId)
            review.refresh(bundleId)
        }
        audit.recordAs(AuditActor.SYSTEM, "bundle.job_dead", "capture_bundle", bundleId, reason = "attempts_exhausted", detail = mapOf("job_id" to job.id.toString(), "kind" to job.kind.wire))
    }

    companion object {
        /** Where the ml-worker fetches a job's decrypted input (relative to the api base URL; sent with the service token). */
        fun contentPath(jobId: UUID) = "/internal/v1/jobs/$jobId/content"

        /** Voice fact types that map onto a canonical form field. */
        val VOICE_FIELD_KEYS: Map<String, String> = mapOf("origin" to "worker.origin_village_town")
        private val VOICE_FACT_PROPERTY: Map<String, String> = mapOf("origin" to "village_town")
    }
}
