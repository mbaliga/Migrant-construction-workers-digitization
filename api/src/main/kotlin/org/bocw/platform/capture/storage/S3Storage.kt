package org.bocw.platform.capture.storage

import java.time.Duration
import java.time.Instant

/**
 * A presigned upload: the client must send a PUT to [url] with exactly [headers] (they are part of the signature, so the
 * object is bound to the declared content type, length and SHA-256) before [expiresAt].
 */
data class PresignedUpload(val url: String, val headers: Map<String, String>, val expiresAt: Instant)

/** What HEAD reports about a stored object. [sha256Hex] comes from the store's checksum (verified by S3 on upload) or, failing that, from object metadata. */
data class StoredObject(val size: Long, val contentType: String?, val sha256Hex: String?, val sha256Verified: Boolean)

/** Object storage port (S3 API; MinIO in local dev). Keys look like `bundles/{bundle_id}/{kind}/{uuid}`. */
interface S3Storage {
    /** Presigned PUT bound to [contentType], [contentLength] and [sha256Hex] (lowercase hex). */
    fun presignPut(key: String, contentType: String, contentLength: Long, sha256Hex: String, expiry: Duration): PresignedUpload

    /** Presigned GET for the ml-worker, reachable from inside the cluster (internal endpoint). */
    fun presignGet(key: String, expiry: Duration): String

    /**
     * Presigned PUT for the ml-worker (internal endpoint), bound to [contentType] only: the worker produces the bytes (TTS audio), so their
     * length and digest are not known in advance. The api checks size (and digest where the store reports one) on the result.
     */
    fun presignInternalPut(key: String, contentType: String, expiry: Duration): PresignedUpload

    /** Presigned GET for phones (public endpoint), e.g. TTS clips. */
    fun presignPublicGet(key: String, expiry: Duration): String

    /** HEAD; null when the object does not exist. */
    fun head(key: String): StoredObject?

    fun delete(key: String)

    companion object {
        fun bundleKey(bundleId: java.util.UUID, kind: String, id: java.util.UUID) = "bundles/$bundleId/$kind/$id"
    }
}
