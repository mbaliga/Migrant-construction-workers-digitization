package org.bocw.platform.capture

import java.util.UUID
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/** Counters that decide a bundle's status. */
data class BundleProgress(val awaitingUploads: Int, val pendingJobs: Int, val failedJobs: Int, val lowConfidence: Int, val fieldCount: Int)

/**
 * Derives `processing_status` and `review_status` of a bundle from the state of its files and fields. Every caller changes
 * data first and then calls [refresh] inside the same transaction, holding the bundle row lock, so the outcome is a pure
 * function of the stored state (idempotent: running it twice, or after a redelivered result, changes nothing).
 *
 *  - uploads still awaited -> nothing changes (status shows `awaiting_upload`)
 *  - OCR/ASR still pending -> processing_status `processing`
 *  - all finished: `auto_ok` when at least one field exists, none failed and every extracted field is >= the confidence
 *    threshold (or confirmed/corrected/typed), otherwise `needs_review`
 *  - `accepted` is only ever set by a human (PATCH accept) and is never overwritten
 */
@Component
class BundleReview(private val named: NamedParameterJdbcTemplate, private val props: CaptureProperties) {

    fun progress(bundleId: UUID): BundleProgress = named.queryForObject(
        """SELECT
             (SELECT count(*) FROM document_scan WHERE bundle_id = :b AND deleted_at IS NULL AND upload_status = 'awaiting_upload')
           + (SELECT count(*) FROM voice_note WHERE bundle_id = :b AND deleted_at IS NULL AND upload_status = 'awaiting_upload') AS awaiting,
             (SELECT count(*) FROM document_scan WHERE bundle_id = :b AND deleted_at IS NULL AND upload_status = 'uploaded' AND ocr_status = 'pending')
           + (SELECT count(*) FROM voice_note WHERE bundle_id = :b AND deleted_at IS NULL AND upload_status = 'uploaded' AND asr_status = 'pending') AS pending,
             (SELECT count(*) FROM document_scan WHERE bundle_id = :b AND deleted_at IS NULL AND ocr_status = 'failed')
           + (SELECT count(*) FROM voice_note WHERE bundle_id = :b AND deleted_at IS NULL AND asr_status = 'failed') AS failed,
             (SELECT count(*) FROM field_value o WHERE o.bundle_id = :b AND o.deleted_at IS NULL AND o.source = 'ocr' AND o.confirmed_by IS NULL
                AND o.confidence < :thr
                AND NOT EXISTS (SELECT 1 FROM field_value x WHERE x.bundle_id = o.bundle_id AND x.field_key = o.field_key
                                AND x.source IN ('corrected', 'typed') AND x.deleted_at IS NULL)) AS low,
             (SELECT count(DISTINCT field_key) FROM field_value WHERE bundle_id = :b AND deleted_at IS NULL AND source IN ('ocr', 'typed', 'corrected')) AS fields""",
        mapOf("b" to bundleId, "thr" to props.confidenceThreshold),
    ) { rs, _ -> BundleProgress(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5)) }!!

    /** Recomputes the statuses; returns true when something changed. */
    fun refresh(bundleId: UUID): Boolean {
        val current = named.queryForMap("SELECT review_status, processing_status FROM capture_bundle WHERE id = :b", mapOf("b" to bundleId))
        val review = current["review_status"] as String
        val processing = current["processing_status"] as String
        if (review == "accepted") return false
        val p = progress(bundleId)
        if (p.awaitingUploads > 0) return false
        val newProcessing = when {
            p.pendingJobs > 0 -> "processing"
            p.failedJobs > 0 -> "failed"
            else -> "done"
        }
        val newReview = when {
            p.pendingJobs > 0 -> review
            p.failedJobs > 0 || p.lowConfidence > 0 || p.fieldCount == 0 -> "needs_review"
            else -> "auto_ok"
        }
        if (newReview == review && newProcessing == processing) return false
        named.update(
            "UPDATE capture_bundle SET review_status = :r, processing_status = :p, updated_at = now(), version = version + 1 WHERE id = :b",
            mapOf("r" to newReview, "p" to newProcessing, "b" to bundleId),
        )
        return true
    }

    fun touch(bundleId: UUID) {
        named.update("UPDATE capture_bundle SET updated_at = now(), version = version + 1 WHERE id = :b", mapOf("b" to bundleId))
    }

    companion object {
        /** The public status vocabulary of GET /v1/bundles. */
        fun status(review: String, processing: String, awaitingUploads: Boolean): String = when {
            review == "accepted" -> "accepted"
            awaitingUploads -> "awaiting_upload"
            processing == "processing" -> "processing"
            review == "needs_review" -> "needs_review"
            review == "auto_ok" -> "extracted"
            else -> "received"
        }
    }
}
