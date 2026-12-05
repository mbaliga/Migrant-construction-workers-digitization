package org.bocw.platform.capture

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.UUID
import org.bocw.platform.capture.storage.AwsS3Storage
import org.bocw.platform.capture.storage.FakeS3Storage
import org.bocw.platform.capture.storage.S3Config
import org.bocw.platform.capture.storage.S3Storage
import org.bocw.platform.common.AppProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.testcontainers.containers.MinIOContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.services.s3.model.CreateBucketRequest

class S3StorageTest {
    private val log = LoggerFactory.getLogger(javaClass)
    private fun sha(b: ByteArray) = AwsS3Storage.bytesToHex(MessageDigest.getInstance("SHA-256").digest(b))

    private fun awsStorage(endpoint: String = "http://minio.internal:9000", publicEndpoint: String? = "https://files.example.test"): AwsS3Storage {
        val props = AppProperties(storage = AppProperties.Storage(endpoint = endpoint, publicEndpoint = publicEndpoint, accessKey = "AKIDEXAMPLE", secretKey = "secretexample", bucket = "bocw-capture"))
        val cfg = S3Config()
        return cfg.s3Storage(cfg.s3Client(props), cfg.publicS3Presigner(props), cfg.internalS3Presigner(props), props, Clock.systemUTC()) as AwsS3Storage
    }

    @Test
    fun `presigned PUT signs content type, length and sha256, uses path style on the public endpoint and carries an expiry`() {
        val body = "scan-bytes".toByteArray()
        val key = S3Storage.bundleKey(UUID.randomUUID(), "scan", UUID.randomUUID())
        val up = awsStorage().presignPut(key, "image/jpeg", body.size.toLong(), sha(body), Duration.ofMinutes(10))
        val uri = URI.create(up.url)
        assertEquals("files.example.test", uri.host, "phones get the public host")
        assertTrue(uri.path.startsWith("/bocw-capture/bundles/"), "path style: ${uri.path}")
        assertTrue(uri.path.endsWith(key.substringAfter("bundles/")))
        val q = uri.query.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
        assertEquals("600", q["X-Amz-Expires"])
        assertEquals("AWS4-HMAC-SHA256", q["X-Amz-Algorithm"])
        assertNotNull(q["X-Amz-Signature"])
        val signed = q["X-Amz-SignedHeaders"]!!.replace("%3B", ";").split(";")
        assertTrue(signed.containsAll(listOf("content-type", "content-length", "host", "x-amz-checksum-sha256")), "signed headers: $signed")
        assertEquals("image/jpeg", up.headers["Content-Type"] ?: up.headers["content-type"])
        assertEquals(body.size.toString(), up.headers["Content-Length"] ?: up.headers["content-length"])
        val checksum = up.headers.entries.first { it.key.equals("x-amz-checksum-sha256", true) }.value
        assertEquals(java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body)), checksum)
        assertFalse(up.headers.keys.any { it.equals("host", true) })
        assertTrue(up.expiresAt.isAfter(java.time.Instant.now().plusSeconds(500)))
    }

    @Test
    fun `presigned GET for the ml-worker uses the internal endpoint`() {
        val url = awsStorage().presignGet("bundles/b/scan/s", Duration.ofMinutes(5))
        assertEquals("minio.internal", URI.create(url).host)
        assertTrue(url.contains("X-Amz-Signature=") && url.contains("X-Amz-Expires=300"))
    }

    @Test
    fun `without a public endpoint PUT URLs use the main endpoint`() {
        val up = awsStorage(publicEndpoint = null).presignPut("bundles/b/voice/v", "audio/mp4", 3, sha(byteArrayOf(1, 2, 3)), Duration.ofMinutes(1))
        assertEquals("minio.internal", URI.create(up.url).host)
    }

    @Test
    fun `fake storage records what was actually stored`() {
        val s3 = FakeS3Storage()
        assertNull(s3.head("k"))
        s3.put("k", byteArrayOf(1, 2, 3), "image/png")
        val o = s3.head("k")!!
        assertEquals(3, o.size); assertEquals("image/png", o.contentType); assertEquals(sha(byteArrayOf(1, 2, 3)), o.sha256Hex); assertTrue(o.sha256Verified)
        s3.delete("k")
        assertNull(s3.head("k"))
    }

    /** Real S3 API against MinIO. Skipped (and logged) when the image cannot be pulled, e.g. in a sandbox without registry access. */
    @Test
    fun `MinIO round trip - presigned PUT with signed checksum, HEAD verification and presigned GET`() {
        val minio = try {
            MinIOContainer(DockerImageName.parse("minio/minio:RELEASE.2024-12-18T13-15-44Z")).also { it.start() }
        } catch (e: Throwable) {
            log.warn("SKIPPED MinIO test: container could not be started ({})", e.javaClass.simpleName)
            assumeTrue(false, "MinIO image not available")
            return
        }
        try {
            val props = AppProperties(storage = AppProperties.Storage(endpoint = minio.s3URL, accessKey = minio.userName, secretKey = minio.password, bucket = "bocw-capture"))
            val cfg = S3Config()
            val client = cfg.s3Client(props)
            client.createBucket(CreateBucketRequest.builder().bucket("bocw-capture").build())
            val storage = cfg.s3Storage(client, cfg.publicS3Presigner(props), cfg.internalS3Presigner(props), props, Clock.systemUTC())
            val data = ByteArray(2048) { (it % 251).toByte() }
            val key = S3Storage.bundleKey(UUID.randomUUID(), "scan", UUID.randomUUID())
            val up = storage.presignPut(key, "image/png", data.size.toLong(), sha(data), Duration.ofMinutes(5))
            val http = HttpClient.newHttpClient()
            fun put(bytes: ByteArray, hdr: Map<String, String>): Int {
                val b = HttpRequest.newBuilder(URI.create(up.url)).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                hdr.filterKeys { !it.equals("content-length", true) }.forEach { (k, v) -> b.header(k, v) }
                return http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            }
            assertTrue(put(data.copyOf().also { it[0] = 9 }, up.headers) >= 400, "tampered bytes are rejected by the signed checksum")
            assertNull(storage.head(key))
            assertEquals(200, put(data, up.headers))
            val head = storage.head(key)!!
            assertEquals(data.size.toLong(), head.size); assertEquals("image/png", head.contentType); assertEquals(sha(data), head.sha256Hex)
            val got = http.send(HttpRequest.newBuilder(URI.create(storage.presignGet(key, Duration.ofMinutes(1)))).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
            assertEquals(200, got.statusCode()); assertTrue(got.body().contentEquals(data))
        } finally {
            minio.stop()
        }
    }
}
