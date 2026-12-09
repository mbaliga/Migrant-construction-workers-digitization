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

    /** Reads a whole object (internal client); null when it does not exist. Objects are capped by the upload limits (<= 25 MB). */
    fun get(key: String): ByteArray?

    /** Writes a whole object (internal client). Used by the api for the encrypted copy of an upload ([EncryptedObjects]). */
    fun put(key: String, bytes: ByteArray, contentType: String)

    companion object {
        /**
         * Phones and the ml-worker upload PLAINTEXT to `incoming/<base key>` only; the api reads it, writes the encrypted object under a
         * [sealedKey] and deletes the staging copy (S3 lifecycle on `incoming/` expires leftovers after 1 day, TODO-PRODUCTION).
         */
        const val STAGING_PREFIX = "incoming/"

        fun bundleKey(bundleId: java.util.UUID, kind: String, id: java.util.UUID) = "bundles/$bundleId/$kind/$id"
        fun stagingKey(baseKey: String) = STAGING_PREFIX + baseKey

        /**
         * Encrypted objects live at `<base key>~<seal id>`: every seal writes a NEW key, so two concurrent completions can never overwrite
         * each other's ciphertext (the row stores the key whose object key it committed).
         */
        const val SEAL_SEPARATOR = '~'

        fun sealedKey(baseKey: String, sealId: String) = "$baseKey$SEAL_SEPARATOR$sealId"
        fun baseKey(key: String) = key.substringBefore(SEAL_SEPARATOR)
    }
}
