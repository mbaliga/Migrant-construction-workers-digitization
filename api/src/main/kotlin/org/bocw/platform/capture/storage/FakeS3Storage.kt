package org.bocw.platform.capture.storage

import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [S3Storage] for unit tests and the seed script (never wired in production). [put] plays the part of the phone
 * uploading to a presigned URL; like S3 with a signed checksum it records the digest of the bytes actually stored.
 */
class FakeS3Storage(private val clock: Clock = Clock.systemUTC()) : S3Storage {
    class Obj(val bytes: ByteArray, val contentType: String?, val sha256Hex: String)

    private val objects = ConcurrentHashMap<String, Obj>()
    val presignedPuts = ConcurrentHashMap<String, PresignedUpload>()

    fun put(key: String, bytes: ByteArray, contentType: String?) {
        objects[key] = Obj(bytes, contentType, AwsS3Storage.bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
    }

    fun get(key: String): ByteArray? = objects[key]?.bytes
    fun keys(): Set<String> = objects.keys.toSet()

    override fun presignPut(key: String, contentType: String, contentLength: Long, sha256Hex: String, expiry: Duration): PresignedUpload =
        PresignedUpload(
            url = "https://fake-s3.example.test/$key?X-Amz-Expires=${expiry.seconds}",
            headers = mapOf("content-type" to contentType, "content-length" to contentLength.toString(), "x-amz-checksum-sha256" to sha256Hex),
            expiresAt = clock.instant().plus(expiry),
        ).also { presignedPuts[key] = it }

    override fun presignInternalPut(key: String, contentType: String, expiry: Duration): PresignedUpload =
        PresignedUpload(
            url = "https://fake-s3.internal.test/$key?X-Amz-Expires=${expiry.seconds}&X-Amz-Signature=fake",
            headers = mapOf("content-type" to contentType),
            expiresAt = clock.instant().plus(expiry),
        ).also { presignedPuts[key] = it }

    override fun presignPublicGet(key: String, expiry: Duration): String = "https://fake-s3.example.test/$key?X-Amz-Expires=${expiry.seconds}&X-Amz-Signature=fake"

    override fun presignGet(key: String, expiry: Duration): String = "https://fake-s3.internal.test/$key?X-Amz-Expires=${expiry.seconds}&X-Amz-Signature=fake"

    override fun head(key: String): StoredObject? = objects[key]?.let { StoredObject(it.bytes.size.toLong(), it.contentType, it.sha256Hex, sha256Verified = true) }

    override fun delete(key: String) {
        objects.remove(key)
    }
}
