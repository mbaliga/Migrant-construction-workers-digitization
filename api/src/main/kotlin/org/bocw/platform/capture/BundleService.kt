package org.bocw.platform.capture

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.capture.storage.EncryptedObjects
import org.bocw.platform.capture.storage.ObjectDeletions
import org.bocw.platform.capture.storage.ObjectOwner
import org.bocw.platform.capture.storage.S3Storage
import org.bocw.platform.capture.storage.SealOutcome
import org.bocw.platform.enrollment.PiiAccess
import org.bocw.platform.enrollment.PiiLevel
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.KeyService
import org.bocw.platform.fieldops.identity.DeviceSignatureVerifier
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.shared.id.Uuid7
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

private val ADMIN_ROLES = arrayOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)

/**
 * Capture bundles: signed create (idempotent on the client UUIDv7), upload completion, reads, field confirmation/correction
 * and worker attachment. Order of checks in [create] (each failure is audited, none echoes request values):
 * shape (400/422) -> existing id (200 replay / 409) -> payload hash = SHA-256(canonical envelope) (422) -> device of the JWT is
 * the tech's active device -> signature over the raw hash bytes (422, nothing stored) -> shift / worker exist (422) -> insert.
 */
@Service
class BundleService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
    private val verifier: DeviceSignatureVerifier,
    private val storage: S3Storage,
    private val queue: JobQueue,
    private val crypto: BundleCrypto,
    private val keys: KeyService,
    private val templates: OcrTemplates,
    private val review: BundleReview,
    private val props: CaptureProperties,
    private val app: AppProperties,
    private val objects: EncryptedObjects,
    private val deletions: ObjectDeletions,
) {
    private val json = ObjectMapper()
    private fun presignTtl() = Duration.ofSeconds(app.storage.presignTtlSeconds)

    private class DeviceRow(val techId: UUID?, val publicKey: ByteArray, val revoked: Boolean)
    private class Existing(val techId: UUID, val payloadHash: ByteArray)
    private class FileRow(val kind: String, val id: UUID, val key: String, val contentType: String?, val size: Long?, val sha256: String?, val uploaded: Boolean, val docType: String?, val languageHint: String?)

    // ================================================================== create

    /** @return the response and whether the bundle was newly created (201) or already existed (200). */
    fun create(raw: String): Pair<BundleCreatedResponse, Boolean> {
        val actor = CurrentActor.require(Role.FIELD_TECH).also { CurrentActor.requireNotEmulated() }
        val p = try {
            BundleRequestParser.parse(raw, props)
        } catch (e: BundleValidationException) {
            auditReject(actor, null, "validation_failed")
            throw validation(e.errors)
        } catch (e: ApiException) {
            auditReject(actor, null, e.code)
            throw e
        }
        val deviceId = actor.deviceId ?: throw reject(actor, p.id, HttpStatus.FORBIDDEN, "device_required", "A device-bound session is required to upload bundles")

        existing(p.id)?.let { return replay(it, p, actor) to false }

        if (!java.security.MessageDigest.isEqual(p.computedHash, p.payloadHash)) {
            throw reject(actor, p.id, HttpStatus.UNPROCESSABLE_ENTITY, "payload_hash_invalid", "payload_hash is not the SHA-256 of the canonical bundle payload")
        }
        // device and field_tech are behind RLS (V70): read them inside the tech's own RLS transaction
        val device = tx.runAsCurrent {
            named.query(
                "SELECT tech_id, public_key, revoked_at IS NOT NULL FROM device WHERE id = :id AND deleted_at IS NULL", mapOf("id" to deviceId),
            ) { rs, _ -> DeviceRow(rs.getObject(1, UUID::class.java), rs.getBytes(2), rs.getBoolean(3)) }.firstOrNull()
        }
        if (device == null || device.techId != actor.subject) throw reject(actor, p.id, HttpStatus.FORBIDDEN, "device_not_owned", "Device does not belong to this technician")
        if (device.revoked) throw reject(actor, p.id, HttpStatus.FORBIDDEN, "device_revoked", "Device has been revoked")
        val signedOn = if (verifier.verify(device.publicKey, p.payloadHash, p.signature)) deviceId else signedOnEarlierKey(p, actor, deviceId)
        if (signedOn == null) {
            throw reject(actor, p.id, HttpStatus.UNPROCESSABLE_ENTITY, "invalid_signature", "Signature does not verify against the device key")
        }
        val region = tx.runAsCurrent {
            named.query("SELECT assigned_region_id FROM field_tech WHERE id = :id AND deleted_at IS NULL", mapOf("id" to actor.subject)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
        }
        if (region == null || region !in actor.regionIds) throw reject(actor, p.id, HttpStatus.FORBIDDEN, "no_region_assigned", "The technician has no region assigned")

        val created = try {
            tx.runAsCurrent { insert(p, actor, signedOn, region) }
        } catch (e: DuplicateKeyException) {
            val msg = e.message ?: ""
            if (msg.contains("capture_bundle_pkey")) {
                // lost a race against an identical concurrent request: treat as the replay it is
                val ex = existing(p.id) ?: throw e
                return replay(ex, p, actor) to false
            }
            throw reject(actor, p.id, HttpStatus.CONFLICT, "file_id_in_use", "A file id of this bundle already belongs to another bundle")
        }
        audit.record("bundle.create", "capture_bundle", p.id, detail = mapOf("tech_id" to actor.subject.toString(), "scans" to p.scans.size.toString(), "voice_notes" to p.voiceNotes.size.toString(), "fields" to p.fields.size.toString()))
        return created to true
    }

    /**
     * A phone makes a new key each time its tech signs in with their number. A form signed before that is still theirs: the key that signed it
     * counts as long as nobody has revoked it (a lost phone).
     */
    private fun signedOnEarlierKey(p: ParsedBundle, actor: AuthenticatedPrincipal, session: UUID): UUID? = tx.runAsCurrent {
        named.query(
            "SELECT id, public_key FROM device WHERE tech_id = :t AND id <> :d AND revoked_at IS NULL AND deleted_at IS NULL ORDER BY created_at DESC LIMIT 50",
            mapOf("t" to actor.subject, "d" to session),
        ) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getBytes(2) }
    }.firstOrNull { (_, key) -> verifier.verify(key, p.payloadHash, p.signature) }?.first

    private fun insert(p: ParsedBundle, actor: AuthenticatedPrincipal, deviceId: UUID, region: UUID): BundleCreatedResponse {
        val errors = mutableListOf<Pair<String, String>>()
        if (p.shiftId != null && named.queryForObject("SELECT count(*) FROM shift WHERE id = :s AND tech_id = :t", mapOf("s" to p.shiftId, "t" to actor.subject), Int::class.java) == 0) errors += "shift_id" to "not_found"
        if (p.workerId != null && named.queryForObject("SELECT count(*) FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to p.workerId), Int::class.java) == 0) errors += "worker_id" to "not_found"
        if (errors.isNotEmpty()) throw validation(errors)

        val now = Instant.now(clock)
        val manifest = mapOf(
            "scans" to p.scans.map { mapOf("id" to it.id.toString(), "doc_type" to it.docType, "sha256" to it.sha256, "content_type" to it.contentType, "size" to it.size) },
            "voice_notes" to p.voiceNotes.map { mapOf("id" to it.id.toString(), "duration_s" to it.durationS, "sha256" to it.sha256, "content_type" to it.contentType, "size" to it.size) },
        )
        named.update(
            """INSERT INTO capture_bundle (id, tech_id, device_id, shift_id, worker_id, region_id, captured_at, received_at, lat, lng, gps_accuracy_m,
                      payload_hash, signature, sig_verified, review_status, processing_status, manifest, signed_payload_enc, created_by)
               VALUES (:id, :tech, :device, :shift, :worker, :region, :captured, :received, :lat, :lng, :acc, :hash, :sig, true, 'pending', 'pending',
                       CAST(:manifest AS jsonb), :payload, :tech)""",
            MapSqlParameterSource().addValue("id", p.id).addValue("tech", actor.subject).addValue("device", deviceId).addValue("shift", p.shiftId)
                .addValue("worker", p.workerId).addValue("region", region).addValue("captured", Timestamp.from(p.capturedAt)).addValue("received", Timestamp.from(now))
                .addValue("lat", p.lat).addValue("lng", p.lng).addValue("acc", p.gpsAccuracyM).addValue("hash", p.payloadHash).addValue("sig", p.signature)
                .addValue("manifest", json.writeValueAsString(manifest))
                .addValue("payload", crypto.enc(p.workerId, p.id, "capture_bundle", "signed_payload_enc", p.id, p.canonicalPayload)),
        )
        p.scans.forEach { s ->
            val plan = templates.planFor(s.docType)
            named.update(
                """INSERT INTO document_scan (id, bundle_id, doc_type, page, template, object_key, content_sha256, ocr_status, upload_status, content_type, size_bytes, created_by)
                   VALUES (:id, :b, :doc, :page, :tpl, :key, :sha, :ocr, 'awaiting_upload', :ct, :size, :tech)""",
                MapSqlParameterSource().addValue("id", s.id).addValue("b", p.id).addValue("doc", s.docType).addValue("page", plan?.page).addValue("tpl", plan?.template)
                    .addValue("key", S3Storage.bundleKey(p.id, "scan", s.id)).addValue("sha", BundleRequestParser.hexToBytes(s.sha256))
                    .addValue("ocr", if (plan != null) "pending" else "skipped").addValue("ct", s.contentType).addValue("size", s.size).addValue("tech", actor.subject),
            )
        }
        p.voiceNotes.forEach { v ->
            named.update(
                """INSERT INTO voice_note (id, bundle_id, audio_object_key, content_sha256, duration_s, asr_status, upload_status, content_type, size_bytes, language_hint, created_by)
                   VALUES (:id, :b, :key, :sha, :dur, 'pending', 'awaiting_upload', :ct, :size, :lang, :tech)""",
                MapSqlParameterSource().addValue("id", v.id).addValue("b", p.id).addValue("key", S3Storage.bundleKey(p.id, "voice", v.id))
                    .addValue("sha", BundleRequestParser.hexToBytes(v.sha256)).addValue("dur", v.durationS).addValue("ct", v.contentType).addValue("size", v.size)
                    .addValue("lang", v.languageHint).addValue("tech", actor.subject),
            )
        }
        p.fields.forEach { f ->
            val rowId = UUID.fromString(Uuid7.generate())
            named.update(
                """INSERT INTO field_value (id, bundle_id, field_key, value_enc, source, confirmed_by, confirmed_at, created_by)
                   VALUES (:id, :b, :key, :val, :src, :tech, :now, :tech)""",
                MapSqlParameterSource().addValue("id", rowId).addValue("b", p.id).addValue("key", f.fieldKey).addValue("src", f.source).addValue("tech", actor.subject)
                    .addValue("now", Timestamp.from(now))
                    .addValue("val", crypto.enc(p.workerId, p.id, "field_value", "value_enc", rowId, f.value, f.fieldKey)),
            )
        }
        review.refresh(p.id)   // a bundle without files is complete immediately
        return BundleCreatedResponse(summary(p.id), uploadTargets(p.id))
    }

    private fun existing(id: UUID): Existing? = tx.run(RlsContext.system()) {
        named.query("SELECT tech_id, payload_hash FROM capture_bundle WHERE id = :id", mapOf("id" to id)) { rs, _ -> Existing(rs.getObject(1, UUID::class.java), rs.getBytes(2)) }.firstOrNull()
    }

    private fun replay(ex: Existing, p: ParsedBundle, actor: AuthenticatedPrincipal): BundleCreatedResponse {
        if (ex.techId != actor.subject) throw reject(actor, p.id, HttpStatus.CONFLICT, "bundle_id_in_use", "This bundle id belongs to another technician")
        if (!java.security.MessageDigest.isEqual(ex.payloadHash, p.payloadHash)) {
            throw reject(actor, p.id, HttpStatus.CONFLICT, "payload_hash_mismatch", "A bundle with this id exists with a different payload_hash")
        }
        return tx.run(RlsContext.system()) { BundleCreatedResponse(summary(p.id), uploadTargets(p.id)) }
    }

    // ================================================================== uploads

    private fun files(bundleId: UUID): List<FileRow> =
        named.query(
            "SELECT 'scan', id, object_key, content_type, size_bytes, content_sha256, upload_status = 'uploaded', doc_type, NULL FROM document_scan WHERE bundle_id = :b AND deleted_at IS NULL " +
                "UNION ALL SELECT 'voice_note', id, audio_object_key, content_type, size_bytes, content_sha256, upload_status = 'uploaded', NULL, language_hint FROM voice_note WHERE bundle_id = :b AND deleted_at IS NULL ORDER BY 1, 2",
            mapOf("b" to bundleId),
        ) { rs, _ -> FileRow(rs.getString(1), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getString(4), rs.getObject(5) as Long?, rs.getBytes(6)?.let(BundleRequestParser::bytesToHex), rs.getBoolean(7), rs.getString(8), rs.getString(9)) }

    /** Phones upload plaintext to the STAGING key only; [completeUploads] seals it under the final key (docs/crypto.md "Objects"). */
    private fun uploadTargets(bundleId: UUID): List<UploadTarget> = files(bundleId).filter { !it.uploaded }.map {
        val up = storage.presignPut(S3Storage.stagingKey(it.key), it.contentType ?: "application/octet-stream", it.size ?: 0, it.sha256 ?: "", presignTtl())
        UploadTarget(it.kind, it.id, "PUT", up.url, up.headers, up.expiresAt)
    }

    private fun tableOf(kind: String) = if (kind == "scan") "document_scan" else "voice_note"

    /** Owner of a bundle file's object key: the worker's worker_data key, or the bundle's own key while no worker is attached. */
    private fun objectOwner(workerId: UUID?, bundleId: UUID, kind: String, fileId: UUID) =
        ObjectOwner(crypto.owner(workerId, bundleId), crypto.purpose(workerId, null), tableOf(kind), fileId)

    fun completeUploads(bundleId: UUID): UploadsCompleteResponse {
        val actor = CurrentActor.require(Role.FIELD_TECH)
        val (pending, workerAtSeal) = tx.runAsCurrent {
            val b = ownBundleOrThrow(bundleId, actor)
            files(bundleId) to b.workerId
        }
        // storage calls happen outside the transaction (network calls must not hold row locks): HEAD the staged upload, then read,
        // verify (size + SHA-256 of the actual bytes), encrypt and write it under the final key
        val verdict = HashMap<UUID, String>()
        val sealed = HashMap<UUID, SealOutcome.Sealed>()
        for (f in pending.filter { !it.uploaded }) {
            val state = classify(f)
            if (state != "uploaded") { verdict[f.id] = state; continue }
            when (val o = objects.sealStaged(f.key, f.size, f.sha256, objectOwner(workerAtSeal, bundleId, f.kind, f.id))) {
                is SealOutcome.Sealed -> { sealed[f.id] = o; verdict[f.id] = "uploaded" }
                is SealOutcome.Rejected -> verdict[f.id] = o.state
            }
        }
        val committed = HashSet<UUID>()
        val response = try { tx.runAsCurrent {
            ownBundleOrThrow(bundleId, actor)
            // serialise concurrent completions, and see a worker attached meanwhile (the object key was wrapped for the old owner)
            val workerNow = named.query("SELECT worker_id FROM capture_bundle WHERE id = :b FOR UPDATE", mapOf("b" to bundleId)) { rs, _ -> listOf(rs.getObject(1, UUID::class.java)) }.first().single()
            var enqueued = 0
            for (f in pending.filter { !it.uploaded && verdict[it.id] == "uploaded" }) {
                val s = sealed.getValue(f.id)
                if (workerNow != workerAtSeal) { verdict[f.id] = "retry"; continue }   // staged copy kept: the next call seals again
                val keyCol = if (f.kind == "scan") "object_key" else "audio_object_key"
                val moved = named.update(
                    "UPDATE ${tableOf(f.kind)} SET upload_status = 'uploaded', $keyCol = :key, content_dek_enc = :dek, updated_at = now(), version = version + 1 WHERE id = :id AND bundle_id = :b AND upload_status = 'awaiting_upload'",
                    mapOf("id" to f.id, "b" to bundleId, "key" to s.storageKey, "dek" to s.dekEnc),
                )
                if (moved == 1) { enqueued += enqueueJob(bundleId, f); committed += f.id } else verdict[f.id] = "uploaded"   // a concurrent call won
            }
            if (enqueued > 0) named.update("UPDATE capture_bundle SET processing_status = 'processing' WHERE id = :b AND review_status <> 'accepted'", mapOf("b" to bundleId))
            review.touch(bundleId)
            review.refresh(bundleId)
            val now = files(bundleId)
            val summary = summary(bundleId)
            UploadsCompleteResponse(
                bundleId, summary.status, now.all { it.uploaded },
                now.map { UploadFileState(it.kind, it.id, if (it.uploaded) "uploaded" else verdict[it.id]?.takeIf { v -> v != "uploaded" } ?: "missing") }, enqueued,
            )
        } } catch (e: Exception) {
            committed.clear()
            sealed.values.forEach { objects.discardSealed(it.storageKey) }
            throw e
        }
        // sealed objects no committed row references are removed; the plaintext staging copies go only once a committed row holds the
        // encrypted object
        sealed.filterKeys { it !in committed }.values.forEach { objects.discardSealed(it.storageKey) }
        pending.filter { it.id in committed }.forEach { objects.discardStaging(it.key, "upload_sealed") }
        audit.record("bundle.uploads_complete", "capture_bundle", bundleId, detail = mapOf("jobs_enqueued" to response.jobsEnqueued.toString(), "all_uploaded" to response.allUploaded.toString()))
        return response
    }

    private fun classify(f: FileRow): String {
        val o = storage.head(S3Storage.stagingKey(f.key)) ?: return "missing"
        if (o.size != f.size) return "size_mismatch"
        if (f.contentType != null && !o.contentType.equals(f.contentType, ignoreCase = true)) return "content_type_mismatch"
        // the digest is re-computed from the bytes when sealing; a store-reported digest that disagrees is rejected early
        val actual = o.sha256Hex ?: return "uploaded"
        return if (actual.equals(f.sha256, ignoreCase = true)) "uploaded" else "hash_mismatch"
    }

    /** Enqueues the OCR/ASR job of a file that just became uploaded. Returns the number of jobs created (0 or 1). */
    private fun enqueueJob(bundleId: UUID, f: FileRow): Int {
        if (f.kind == "scan") {
            val plan = templates.planFor(f.docType ?: return 0) ?: return 0
            queue.enqueue(
                JobKind.OCR,
                mapOf("scan_id" to f.id.toString(), "doc_type" to f.docType, "template" to plan.template, "page" to plan.page, "script_hints" to plan.scriptHints),
                dedupeKey = "ocr:${f.id}", bundleId = bundleId,
            )
        } else {
            queue.enqueue(
                JobKind.ASR,
                mapOf("voice_note_id" to f.id.toString(), "language_hint" to f.languageHint),
                dedupeKey = "asr:${f.id}", bundleId = bundleId,
            )
        }
        return 1
    }

    // ================================================================== reads

    private class BundleRow(
        val id: UUID, val techId: UUID, val workerId: UUID?, val shiftId: UUID?, val capturedAt: Instant, val receivedAt: Instant?,
        val reviewStatus: String, val processingStatus: String, val version: Int, val sigVerified: Boolean?, val awaiting: Boolean, val scans: Int, val voices: Int,
        val recordProblem: String?, val techCode: String?, val district: String?,
    ) {
        val status get() = BundleReview.status(reviewStatus, processingStatus, awaiting)
    }

    private val bundleSelect = """SELECT b.id, b.tech_id, b.worker_id, b.shift_id, b.captured_at, b.received_at, b.review_status, b.processing_status, b.version, b.sig_verified,
        b.record_problem, (SELECT t.employee_code FROM field_tech t WHERE t.id = b.tech_id) AS tech_code, (SELECT coalesce(r.district, r.state) FROM region r WHERE r.id = b.region_id) AS district,
        (EXISTS (SELECT 1 FROM document_scan s WHERE s.bundle_id = b.id AND s.deleted_at IS NULL AND s.upload_status = 'awaiting_upload')
         OR EXISTS (SELECT 1 FROM voice_note v WHERE v.bundle_id = b.id AND v.deleted_at IS NULL AND v.upload_status = 'awaiting_upload')) AS awaiting,
        (SELECT count(*) FROM document_scan s WHERE s.bundle_id = b.id AND s.deleted_at IS NULL) AS scans,
        (SELECT count(*) FROM voice_note v WHERE v.bundle_id = b.id AND v.deleted_at IS NULL) AS voices
        FROM capture_bundle b"""

    private fun bundleRow(rs: ResultSet) = BundleRow(
        rs.getObject("id", UUID::class.java), rs.getObject("tech_id", UUID::class.java), rs.getObject("worker_id", UUID::class.java), rs.getObject("shift_id", UUID::class.java),
        rs.getTimestamp("captured_at").toInstant(), rs.getTimestamp("received_at")?.toInstant(), rs.getString("review_status"), rs.getString("processing_status"),
        rs.getInt("version"), rs.getObject("sig_verified") as Boolean?, rs.getBoolean("awaiting"), rs.getInt("scans"), rs.getInt("voices"),
        rs.getString("record_problem"), rs.getString("tech_code"), rs.getString("district"),
    )

    private fun summary(id: UUID): BundleSummary = named.query("$bundleSelect WHERE b.id = :id", mapOf("id" to id)) { rs, _ -> bundleRow(rs) }.first().toSummary()

    private fun BundleRow.toSummary() = BundleSummary(id, status, reviewStatus, version, capturedAt, receivedAt, workerId, shiftId, sigVerified, scans, voices, recordProblem, techCode, district)

    /** The bundle as seen by [actor]: RLS scopes admins to their regions, a tech only ever sees their own. */
    private fun visibleBundle(id: UUID, actor: AuthenticatedPrincipal): BundleRow? =
        named.query("$bundleSelect WHERE b.id = :id AND b.deleted_at IS NULL AND (CAST(:tech AS uuid) IS NULL OR b.tech_id = CAST(:tech AS uuid))", MapSqlParameterSource().addValue("id", id).addValue("tech", if (actor.role == Role.FIELD_TECH) actor.subject else null, java.sql.Types.OTHER)) { rs, _ -> bundleRow(rs) }.firstOrNull()

    private fun ownBundleOrThrow(id: UUID, actor: AuthenticatedPrincipal): BundleRow = visibleBundle(id, actor) ?: throw NotFoundException("Bundle not found", "bundle_not_found")

    private fun requireReader(): AuthenticatedPrincipal = CurrentActor.require(Role.FIELD_TECH, *ADMIN_ROLES)

    /** Whoever changes a form, or opens one that is nobody's record yet, has to be allowed to work on cases. */
    private fun requireCaseWorker(): AuthenticatedPrincipal = CurrentActor.requireStaffPerm(Perms.WORK_CASES, Role.FIELD_TECH, *ADMIN_ROLES)

    /** Paginated, newest first; never contains field values. A tech sees their own bundles, an admin the bundles of their regions (RLS). */
    fun list(status: String?, limit: Int, offset: Int, open: Boolean = false): BundlePage {
        val actor = requireReader()
        val rows = tx.runAsCurrent {
            named.query(
                "$bundleSelect WHERE b.deleted_at IS NULL ${if (open) "AND b.worker_id IS NULL " else ""}AND (CAST(:tech AS uuid) IS NULL OR b.tech_id = CAST(:tech AS uuid)) ORDER BY b.captured_at DESC, b.id LIMIT :lim OFFSET :off",
                MapSqlParameterSource().addValue("tech", if (actor.role == Role.FIELD_TECH) actor.subject else null, java.sql.Types.OTHER).addValue("lim", limit + 1).addValue("off", offset),
            ) { rs, _ -> bundleRow(rs) }
        }
        val filtered = if (status == null) rows else rows.filter { it.status == status }
        return BundlePage(filtered.take(limit).map { it.toSummary() }, limit, offset, rows.size > limit)
    }

    private class FieldRow(
        val id: UUID, val key: String, val source: String, val valueEnc: ByteArray?, val valueEnEnc: ByteArray?, val script: String?,
        val bbox: String?, val confidence: Double?, val confirmedBy: UUID?,
    )

    private class VoiceRow(
        val id: UUID, val duration: Double?, val upload: String, val asr: String, val engine: String?, val lang: String?, val conf: Double?,
        val origEnc: ByteArray?, val enEnc: ByteArray?, val factsEnc: ByteArray?,
    )

    /** Status, scans, voice notes and extracted fields (decrypted). Every call is audit logged before anything is disclosed. */
    fun get(id: UUID, reason: String? = null): BundleDetail {
        val actor = requireReader()
        val loaded = tx.runAsCurrent {
            val b = visibleBundle(id, actor) ?: throw NotFoundException("Bundle not found", "bundle_not_found")
            val scans = named.query("SELECT id, doc_type, page, upload_status, ocr_status, ocr_engine FROM document_scan WHERE bundle_id = :b AND deleted_at IS NULL ORDER BY created_at, id", mapOf("b" to id)) { rs, _ ->
                ScanDto(rs.getObject(1, UUID::class.java), rs.getString(2), (rs.getObject(3) as Number?)?.toInt(), rs.getString(4), rs.getString(5), rs.getString(6))
            }
            val voices = named.query(
                "SELECT id, duration_s, upload_status, asr_status, asr_engine, detected_language, asr_confidence, transcript_orig_enc, transcript_en_enc, extracted_facts_enc FROM voice_note WHERE bundle_id = :b AND deleted_at IS NULL ORDER BY created_at, id",
                mapOf("b" to id),
            ) { rs, _ -> VoiceRow(rs.getObject(1, UUID::class.java), (rs.getObject(2) as Number?)?.toDouble(), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), (rs.getObject(7) as Number?)?.toDouble(), rs.getBytes(8), rs.getBytes(9), rs.getBytes(10)) }
            val fields = named.query(
                "SELECT id, field_key, source, value_enc, value_en_enc, script, bbox::text, confidence, confirmed_by FROM field_value WHERE bundle_id = :b AND deleted_at IS NULL AND source IN ('ocr', 'typed', 'corrected') ORDER BY field_key, source",
                mapOf("b" to id),
            ) { rs, _ -> FieldRow(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getBytes(4), rs.getBytes(5), rs.getString(6), rs.getString(7), (rs.getObject(8) as Number?)?.toDouble(), rs.getObject(9, UUID::class.java)) }
            Triple(b, scans to voices, fields)
        }
        val (b, sv, allFields) = loaded
        val (scans, voices) = sv
        // A waiting form is open to those who can finish it. Once it is somebody's, the office reads it like the record itself: with a reason, or without the values
        if (b.workerId == null) requireCaseWorker()
        val closed = b.workerId != null && PiiAccess.level(actor, reason) == PiiLevel.MASKED
        val chosen = allFields.groupBy { it.key }.map { (_, rows) -> rows.maxBy { rank(it.source) } }
        val restrictedKeys = chosen.map { it.key }.filter(BundleCrypto::isRestricted)
        val disclosed = if (closed) emptyList() else restrictedKeys.filter { BundleCrypto.permissionFor(it) in actor.perms }
        audit.record(
            "bundle.read", "capture_bundle", id, reason?.trim()?.takeIf { !closed && it.isNotEmpty() },
            detail = mapOf("fields" to chosen.size.toString(), "voice_notes" to voices.size.toString(), "restricted_hidden" to (restrictedKeys.size - disclosed.size).toString(), "restricted_disclosed" to disclosed.size.toString()),
        )
        disclosed.forEach { audit.record("bundle.read.restricted_field", "capture_bundle", id, detail = mapOf("field_key" to it)) }

        val threshold = props.confidenceThreshold
        val fieldDtos = chosen.map { f ->
            val restricted = closed || BundleCrypto.permissionFor(f.key)?.let { it !in actor.perms } == true
            var erased = false
            fun dec(column: String, blob: ByteArray?): String? {
                if (blob == null || restricted) return null
                return try { crypto.dec(b.workerId, id, "field_value", column, f.id, blob, f.key) } catch (e: CryptoException) { erased = true; null }
            }
            val value = dec("value_enc", f.valueEnc); val valueEn = dec("value_en_enc", f.valueEnEnc)
            FieldDto(
                f.key, value, valueEn, f.source, f.confidence,
                needsConfirmation = f.source == "ocr" && f.confidence != null && f.confidence < threshold && f.confirmedBy == null,
                confirmedBy = f.confirmedBy, script = f.script, bbox = f.bbox?.let { parseBbox(it) },
                restricted = if (restricted) true else null, erased = if (erased) true else null,
            )
        }
        val suggestions = mutableListOf<SuggestionDto>()
        val voiceDtos = voices.map { v ->
            fun dec(column: String, blob: ByteArray?): String? = blob?.takeIf { !closed }?.let { try { crypto.dec(b.workerId, id, "voice_note", column, v.id, it) } catch (e: CryptoException) { null } }
            dec("extracted_facts_enc", v.factsEnc)?.let { text ->
                json.readTree(text).forEach { fact ->
                    val type = fact.path("type").asText()
                    suggestions += SuggestionDto(v.id, type, fact.get("value"), fact.get("confidence")?.takeIf { it.isNumber }?.asDouble(), MlJobService.VOICE_FIELD_KEYS[type])
                }
            }
            // free text can carry what the restricted fields protect: callers without both permissions get digit runs (Aadhaar-like) masked
            val unrestricted = RESTRICTED_PERMS.all { it in actor.perms }
            fun scrub(t: String?): String? = if (unrestricted) t else t?.replace(DIGIT_RUN, "[redacted]")
            VoiceNoteDto(v.id, v.duration, v.upload, v.asr, v.engine, v.lang, v.conf, scrub(dec("transcript_orig_enc", v.origEnc)), scrub(dec("transcript_en_enc", v.enEnc)))
        }
        return BundleDetail(
            b.id, b.status, b.reviewStatus, b.version, b.techId, b.workerId, b.shiftId, b.capturedAt, b.receivedAt, b.sigVerified, threshold,
            scans, voiceDtos, fieldDtos, suggestions,
        )
    }

    private val RESTRICTED_PERMS = listOf(Perms.VIEW_SOCIAL_CATEGORY, Perms.VIEW_AADHAAR_REF)
    private val DIGIT_RUN = Regex("\\d(?:[\\s-]?\\d){7,}")

    private fun rank(source: String) = when (source) { "corrected" -> 3; "typed" -> 2; else -> 1 }

    private fun parseBbox(text: String): List<Double>? = runCatching { json.readTree(text).map { it.asDouble() } }.getOrNull()

    // ================================================================== field confirmation

    fun patchFields(id: UUID, req: FieldsPatchRequest): FieldsPatchResponse {
        val actor = requireCaseWorker()
        // the worker said yes to the person in front of them; nobody can say it for them from a desk
        if (actor.role != Role.FIELD_TECH && req.fields.any { it.fieldKey.startsWith("consent.") }) {
            throw ApiException(HttpStatus.FORBIDDEN, "consent_from_worker_only", "Consent is taken with the worker, by the field tech")
        }
        val errors = mutableListOf<Pair<String, String>>()
        req.fields.forEachIndexed { i, f ->
            if (!FieldKeys.PATTERN.matches(f.fieldKey)) errors += "fields[$i].field_key" to "invalid_field_key"
            if (f.value == null && f.confirm != true) errors += "fields[$i]" to "value_or_confirm_required"
            if (f.value != null && f.value.length > FieldKeys.MAX_VALUE_LENGTH) errors += "fields[$i].value" to "too_long"
        }
        if (req.fields.map { it.fieldKey }.let { it.size != it.toSet().size }) errors += "fields" to "duplicate_field_key"
        if (req.fields.isEmpty() && req.accept != true) errors += "fields" to "nothing_to_update"
        if (req.fields.size > props.maxFields) errors += "fields" to "too_many"
        if (errors.isNotEmpty()) throw validation(errors)

        val result = tx.runAsCurrent {
            ownBundleOrThrow(id, actor)
            val lock = named.query("SELECT worker_id, version FROM capture_bundle WHERE id = :b FOR UPDATE", mapOf("b" to id)) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getInt(2) }.first()
            val (workerId, version) = lock
            if (version != req.version) throw ConflictException("The bundle changed since version ${req.version}", "version_conflict", mapOf("current_version" to version))
            val now = Timestamp.from(Instant.now(clock))
            val updated = mutableListOf<String>()
            for (item in req.fields) {
                if (item.value != null) {
                    val existing = named.query("SELECT id FROM field_value WHERE bundle_id = :b AND field_key = :k AND source = 'corrected'", mapOf("b" to id, "k" to item.fieldKey)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
                    val rowId = existing ?: UUID.fromString(Uuid7.generate())
                    val enc = crypto.enc(workerId, id, "field_value", "value_enc", rowId, item.value, item.fieldKey)
                    if (existing == null) {
                        named.update(
                            "INSERT INTO field_value (id, bundle_id, field_key, value_enc, source, confirmed_by, confirmed_at, created_by) VALUES (:id, :b, :k, :v, 'corrected', :a, :now, :a)",
                            mapOf("id" to rowId, "b" to id, "k" to item.fieldKey, "v" to enc, "a" to actor.subject, "now" to now),
                        )
                    } else {
                        named.update("UPDATE field_value SET value_enc = :v, confirmed_by = :a, confirmed_at = :now, updated_at = now(), version = version + 1 WHERE id = :id", mapOf("id" to rowId, "v" to enc, "a" to actor.subject, "now" to now))
                    }
                } else {
                    val target = named.query(
                        "SELECT id FROM field_value WHERE bundle_id = :b AND field_key = :k AND deleted_at IS NULL AND source IN ('ocr', 'typed', 'corrected') ORDER BY CASE source WHEN 'corrected' THEN 3 WHEN 'typed' THEN 2 ELSE 1 END DESC LIMIT 1",
                        mapOf("b" to id, "k" to item.fieldKey),
                    ) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull() ?: throw validation(listOf("fields[${req.fields.indexOf(item)}].field_key" to "field_not_found"))
                    named.update("UPDATE field_value SET confirmed_by = :a, confirmed_at = :now, updated_at = now(), version = version + 1 WHERE id = :id", mapOf("id" to target, "a" to actor.subject, "now" to now))
                }
                updated += item.fieldKey
            }
            review.touch(id)
            review.refresh(id)
            if (req.accept == true) {
                val p = review.progress(id)
                if (p.awaitingUploads > 0 || p.pendingJobs > 0 || p.lowConfidence > 0) {
                    throw ConflictException("The bundle is not ready for acceptance", "not_ready_for_acceptance", mapOf("awaiting_uploads" to p.awaitingUploads, "pending_jobs" to p.pendingJobs, "unconfirmed_fields" to p.lowConfidence))
                }
                // a form is accepted by turning it into somebody's record (FormIntake); marking it alone would leave the worker without one
                if (workerId == null) throw ConflictException("The form is nobody's record yet", "no_record_yet")
                named.update("UPDATE capture_bundle SET review_status = 'accepted', updated_at = now(), version = version + 1 WHERE id = :b", mapOf("b" to id))
            }
            val b = visibleBundle(id, actor)!!
            FieldsPatchResponse(id, b.version, b.status, b.reviewStatus, updated, review.progress(id).lowConfidence)
        }
        audit.record("bundle.fields.update", "capture_bundle", id, detail = mapOf("field_keys" to result.updatedFieldKeys.joinToString(","), "accept" to (req.accept == true).toString()))
        return result
    }

    // ================================================================== attach worker (re-keying)

    /**
     * Attaches the (now known) worker to a bundle captured without one and RE-ENCRYPTS everything stored under the bundle key
     * (field values, voice transcripts/facts, OCR raw, signed payload, the object keys of scans and audio) under the worker's keys, then crypto-shreds the bundle
     * key. Idempotent for the same worker; a different worker is 409. One transaction: either all values move or none.
     */
    fun attachWorker(id: UUID, workerId: UUID): BundleSummary {
        val actor = requireCaseWorker()
        val result = tx.runAsCurrent {
            ownBundleOrThrow(id, actor)
            val current = named.query("SELECT worker_id FROM capture_bundle WHERE id = :b FOR UPDATE", mapOf("b" to id)) { rs, _ -> rs.getObject(1, UUID::class.java) }.first()
            if (current == workerId) return@runAsCurrent summary(id)
            if (current != null) throw ConflictException("A different worker is already attached", "worker_already_attached")
            if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to workerId), Int::class.java) == 0) throw validation(listOf("worker_id" to "not_found"))
            rekey(id, workerId)
            named.update("UPDATE capture_bundle SET worker_id = :w, updated_at = now(), version = version + 1 WHERE id = :b", mapOf("w" to workerId, "b" to id))
            summary(id)
        }
        audit.record("bundle.attach_worker", "capture_bundle", id, detail = mapOf("worker_id" to workerId.toString()))
        // the bundle key is only needed to decrypt what was just moved; destroying it makes any stray copy unreadable
        keys.destroyKeys(id)
        return result
    }

    // ================================================================== for FormIntake: the form as values, and its link to a worker

    /** What a person or the reader wrote, best source first. Restricted values are in here for the record only and are never sent to the caller. */
    internal class Form(
        val id: UUID, val workerId: UUID?, val regionId: UUID?, val capturedAt: Instant, val ready: Boolean, val fields: Map<String, String>,
        /** When a value was corrected after the form was filled in. */
        val correctedAt: Map<String, Instant>, val version: Int,
    )

    /** In the caller's transaction; locks the form. */
    internal fun form(id: UUID): Form {
        val actor = requireReader()
        ownBundleOrThrow(id, actor)
        class Head(val worker: UUID?, val region: UUID?, val at: Instant, val version: Int)
        val head = named.query("SELECT worker_id, region_id, captured_at, version FROM capture_bundle WHERE id = :b FOR UPDATE", mapOf("b" to id)) { rs, _ ->
            Head(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getTimestamp(3).toInstant(), rs.getInt(4))
        }.first()
        val best = named.query(
            "SELECT id, field_key, source, value_enc FROM field_value WHERE bundle_id = :b AND deleted_at IS NULL AND source IN ('ocr', 'typed', 'corrected') AND value_enc IS NOT NULL", mapOf("b" to id),
        ) { rs, _ -> FieldRow(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getBytes(4), null, null, null, null, null) }
            .groupBy { it.key }.mapValues { (_, rows) -> rows.maxBy { rank(it.source) } }
        val corrected = named.query(
            "SELECT field_key, confirmed_at FROM field_value WHERE bundle_id = :b AND deleted_at IS NULL AND source = 'corrected' AND confirmed_at IS NOT NULL", mapOf("b" to id),
        ) { rs, _ -> rs.getString(1) to rs.getTimestamp(2).toInstant() }.toMap()
        val p = review.progress(id)
        return Form(id, head.worker, head.region, head.at, p.awaitingUploads == 0 && p.pendingJobs == 0 && p.lowConfidence == 0,
            best.mapValues { (key, f) -> crypto.dec(head.worker, id, "field_value", "value_enc", f.id, f.valueEnc!!, key) }, corrected, head.version)
    }

    /** In the caller's transaction: the form's values move under the worker's keys and the form is done. Destroy the old key with [forgetFormKey] after the commit. */
    internal fun link(id: UUID, workerId: UUID): BundleSummary {
        rekey(id, workerId)
        named.update(
            "UPDATE capture_bundle SET worker_id = :w, review_status = 'accepted', record_problem = NULL, updated_at = now(), version = version + 1 WHERE id = :b",
            mapOf("w" to workerId, "b" to id),
        )
        return summary(id)
    }

    internal fun summaryOf(id: UUID): BundleSummary = summary(id)

    internal fun forgetFormKey(id: UUID) { keys.destroyKeys(id) }

    internal fun problem(id: UUID, code: String): BundleSummary = tx.runAsCurrent {
        named.update("UPDATE capture_bundle SET record_problem = :c WHERE id = :b AND worker_id IS NULL", mapOf("c" to code.take(60), "b" to id))
        summary(id)
    }

    private fun rekey(bundleId: UUID, workerId: UUID) {
        fun move(table: String, column: String, rowId: UUID, blob: ByteArray?, fieldKey: String? = null): ByteArray? =
            blob?.let { crypto.enc(workerId, bundleId, table, column, rowId, crypto.dec(null, bundleId, table, column, rowId, it, fieldKey), fieldKey) }
        named.query("SELECT id, field_key, value_enc, value_en_enc FROM field_value WHERE bundle_id = :b", mapOf("b" to bundleId)) { rs, _ ->
            arrayOf(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getBytes(3), rs.getBytes(4))
        }.forEach { (id, key, v, ve) ->
            key as String
            named.update(
                "UPDATE field_value SET value_enc = :v, value_en_enc = :ve WHERE id = :id",
                mapOf("id" to id, "v" to move("field_value", "value_enc", id as UUID, v as ByteArray?, key), "ve" to move("field_value", "value_en_enc", id, ve as ByteArray?, key)),
            )
        }
        named.query("SELECT id, transcript_orig_enc, transcript_en_enc, extracted_facts_enc FROM voice_note WHERE bundle_id = :b", mapOf("b" to bundleId)) { rs, _ ->
            arrayOf(rs.getObject(1, UUID::class.java), rs.getBytes(2), rs.getBytes(3), rs.getBytes(4))
        }.forEach { (id, o, e, f) ->
            id as UUID
            named.update(
                "UPDATE voice_note SET transcript_orig_enc = :o, transcript_en_enc = :e, extracted_facts_enc = :f WHERE id = :id",
                mapOf("id" to id, "o" to move("voice_note", "transcript_orig_enc", id, o as ByteArray?), "e" to move("voice_note", "transcript_en_enc", id, e as ByteArray?), "f" to move("voice_note", "extracted_facts_enc", id, f as ByteArray?)),
            )
        }
        named.query("SELECT id, ocr_raw_enc FROM document_scan WHERE bundle_id = :b AND ocr_raw_enc IS NOT NULL", mapOf("b" to bundleId)) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getBytes(2) }.forEach { (id, blob) ->
            named.update("UPDATE document_scan SET ocr_raw_enc = :x WHERE id = :id", mapOf("id" to id, "x" to move("document_scan", "ocr_raw_enc", id, blob)))
        }
        // stored objects: only their object keys move to the worker (the encrypted objects are not rewritten)
        for (kind in listOf("scan", "voice_note")) {
            val table = tableOf(kind)
            named.query("SELECT id, content_dek_enc FROM $table WHERE bundle_id = :b AND content_dek_enc IS NOT NULL", mapOf("b" to bundleId)) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getBytes(2) }.forEach { (id, dek) ->
                named.update(
                    "UPDATE $table SET content_dek_enc = :x WHERE id = :id",
                    mapOf("id" to id, "x" to objects.rewrap(dek, objectOwner(null, bundleId, kind, id), objectOwner(workerId, bundleId, kind, id))),
                )
            }
        }
        named.query("SELECT signed_payload_enc FROM capture_bundle WHERE id = :b AND signed_payload_enc IS NOT NULL", mapOf("b" to bundleId)) { rs, _ -> rs.getBytes(1) }.forEach { blob ->
            named.update("UPDATE capture_bundle SET signed_payload_enc = :x WHERE id = :b", mapOf("b" to bundleId, "x" to move("capture_bundle", "signed_payload_enc", bundleId, blob)))
        }
    }

    // ================================================================== erase (bundle never linked to a worker)

    /**
     * Erases a bundle that has NO worker (super_admin): its values, scans and audio are under the bundle's own keys, which worker
     * erasure cannot reach. Order: audit, crypto-shred the bundle keys (every value and stored object becomes unreadable at once), then
     * one transaction soft-deletes the rows, drops the object keys, closes open jobs and queues the object deletion (retried job).
     * 409 `bundle_linked_to_worker` when a worker is attached (erase the worker instead). Idempotent.
     */
    fun erase(id: UUID, reason: String?): BundleEraseResponse {
        CurrentActor.require(Role.SUPER_ADMIN)
        val why = PiiAccess.requireReason(reason)
        val worker = tx.run(RlsContext.system()) {
            named.query("SELECT worker_id FROM capture_bundle WHERE id = :b", mapOf("b" to id)) { rs, _ -> listOf(rs.getObject(1, UUID::class.java)) }.firstOrNull()
        } ?: throw NotFoundException("Bundle not found", "bundle_not_found")
        if (worker.single() != null) throw ConflictException("The bundle belongs to a worker: erase the worker", "bundle_linked_to_worker")
        // no worker can agree here, and deleting for good takes three checks: off until the owner of the rule has decided about this case
        if (!app.unlinkedBundleErasure) throw ConflictException("Nobody can give the worker's check for a form without a worker", "checks_missing", mapOf("missing" to listOf("worker", "field_tech")))
        audit.record("bundle.erase", "capture_bundle", id, why)
        val destroyed = keys.destroyKeys(id)
        var objectsQueued = 0
        tx.run(RlsContext.system()) {
            if (named.query("SELECT 1 FROM capture_bundle WHERE id = :b AND worker_id IS NULL FOR UPDATE", mapOf("b" to id)) { _, _ -> 1 }.isEmpty()) {
                throw ConflictException("The bundle belongs to a worker: erase the worker", "bundle_linked_to_worker")
            }
            val objectKeys = bundleObjectKeys(listOf(id))
            named.update(
                """UPDATE capture_bundle SET deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), signed_payload_enc = NULL,
                          updated_at = now(), version = version + 1 WHERE id = :b""", mapOf("b" to id),
            )
            for (t in listOf("document_scan", "voice_note")) {
                named.update(
                    "UPDATE $t SET deleted_at = coalesce(deleted_at, now()), deleted_reason = coalesce(deleted_reason, 'erasure'), content_dek_enc = NULL, updated_at = now(), version = version + 1 WHERE bundle_id = :b",
                    mapOf("b" to id),
                )
            }
            named.update("UPDATE job SET status = 'dead', last_error = 'bundle erased', locked_by = NULL, locked_until = NULL, updated_at = now() WHERE bundle_id = :b AND status IN ('queued', 'running')", mapOf("b" to id))
            deletions.enqueue(objectKeys, "bundle_erasure")
            objectsQueued = objectKeys.size
        }
        audit.record("bundle.erase.objects_queued", "capture_bundle", id, detail = mapOf("objects" to objectsQueued.toString(), "keys_destroyed" to destroyed.toString()))
        return BundleEraseResponse(id, destroyed, objectsQueued)
    }

    /** Storage keys (sealed objects and the base keys their uploads were staged under) of the given bundles' scans and audio. */
    fun bundleObjectKeys(bundleIds: Collection<UUID>): List<String> {
        if (bundleIds.isEmpty()) return emptyList()
        return named.query(
            "SELECT bundle_id, 'scan', id, object_key FROM document_scan WHERE bundle_id IN (:b) UNION ALL SELECT bundle_id, 'voice', id, audio_object_key FROM voice_note WHERE bundle_id IN (:b)",
            mapOf("b" to bundleIds),
        ) { rs, _ -> listOfNotNull(rs.getString(4), S3Storage.bundleKey(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3, UUID::class.java))) }
            .flatten().filter { it.isNotBlank() }.distinct()
    }

    // ================================================================== errors

    private fun validation(errors: List<Pair<String, String>>): ApiException =
        ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))

    private fun reject(actor: AuthenticatedPrincipal, bundleId: UUID?, status: HttpStatus, code: String, message: String): ApiException {
        auditReject(actor, bundleId, code)
        return ApiException(status, code, message)
    }

    /** Failed attempts are audited (own transaction, survives rollback); detail holds ids and reason codes only. */
    private fun auditReject(actor: AuthenticatedPrincipal, bundleId: UUID?, code: String) {
        audit.record("bundle.create.rejected", "capture_bundle", bundleId, reason = code, detail = mapOf("tech_id" to actor.subject.toString()))
    }
}
