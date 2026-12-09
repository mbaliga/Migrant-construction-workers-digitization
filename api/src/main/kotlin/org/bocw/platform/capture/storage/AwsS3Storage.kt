package org.bocw.platform.capture.storage

import java.net.URI
import java.time.Clock
import java.time.Duration
import java.util.Base64
import org.bocw.platform.common.AppProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.ChecksumMode
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest

/**
 * S3 API implementation (AWS in production, MinIO locally through [AppProperties.Storage.endpoint] + path-style access).
 *
 * Presigned PUT URLs sign `content-type`, `content-length` and `x-amz-checksum-sha256` (S3 itself rejects an upload whose
 * bytes do not hash to the declared digest), plus `x-amz-meta-sha256` (hex) as a fallback readable from HEAD on stores that
 * do not return checksums. The URL host is [AppProperties.Storage.publicEndpoint] (what phones can reach); GET URLs for the
 * ml-worker use the internal endpoint; HEAD/DELETE go through the internal client.
 */
class AwsS3Storage(
    private val client: S3Client,
    private val publicPresigner: S3Presigner,
    private val internalPresigner: S3Presigner,
    private val bucket: String,
    private val clock: Clock = Clock.systemUTC(),
) : S3Storage {

    override fun presignPut(key: String, contentType: String, contentLength: Long, sha256Hex: String, expiry: Duration): PresignedUpload {
        val checksum = Base64.getEncoder().encodeToString(hexToBytes(sha256Hex))
        val put = PutObjectRequest.builder().bucket(bucket).key(key)
            .contentType(contentType).contentLength(contentLength)
            .checksumSHA256(checksum).metadata(mapOf(META_SHA256 to sha256Hex))
            .build()
        val presigned = publicPresigner.presignPutObject(PutObjectPresignRequest.builder().signatureDuration(expiry).putObjectRequest(put).build())
        // every signed header except host must be sent by the client verbatim
        val headers = presigned.signedHeaders().filterKeys { !it.equals("host", ignoreCase = true) }.mapValues { it.value.joinToString(",") }
        return PresignedUpload(presigned.url().toString(), headers, clock.instant().plus(expiry))
    }

    override fun presignInternalPut(key: String, contentType: String, expiry: Duration): PresignedUpload {
        val put = PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).build()
        val presigned = internalPresigner.presignPutObject(PutObjectPresignRequest.builder().signatureDuration(expiry).putObjectRequest(put).build())
        val headers = presigned.signedHeaders().filterKeys { !it.equals("host", ignoreCase = true) }.mapValues { it.value.joinToString(",") }
        return PresignedUpload(presigned.url().toString(), headers, clock.instant().plus(expiry))
    }

    override fun presignPublicGet(key: String, expiry: Duration): String =
        publicPresigner.presignGetObject(
            GetObjectPresignRequest.builder().signatureDuration(expiry)
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key).build()).build(),
        ).url().toString()

    override fun presignGet(key: String, expiry: Duration): String =
        internalPresigner.presignGetObject(
            GetObjectPresignRequest.builder().signatureDuration(expiry)
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key).build()).build(),
        ).url().toString()

    override fun head(key: String): StoredObject? = try {
        val h = client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).checksumMode(ChecksumMode.ENABLED).build())
        val checksum = h.checksumSHA256()?.let { runCatching { bytesToHex(Base64.getDecoder().decode(it)) }.getOrNull() }
        StoredObject(h.contentLength() ?: 0L, h.contentType(), checksum ?: h.metadata()[META_SHA256]?.lowercase(), sha256Verified = checksum != null)
    } catch (e: NoSuchKeyException) {
        null
    } catch (e: S3Exception) {
        if (e.statusCode() == 404) null else throw e
    }

    override fun delete(key: String) {
        client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build())
    }

    override fun get(key: String): ByteArray? = try {
        client.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build()).asByteArray()
    } catch (e: NoSuchKeyException) {
        null
    } catch (e: S3Exception) {
        if (e.statusCode() == 404) null else throw e
    }

    override fun put(key: String, bytes: ByteArray, contentType: String) {
        client.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).contentLength(bytes.size.toLong()).build(), RequestBody.fromBytes(bytes))
    }

    companion object {
        const val META_SHA256 = "sha256"

        fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "bad hex" }
            return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}

@Configuration
class S3Config {
    private fun creds(s: AppProperties.Storage): AwsCredentialsProvider =
        if (!s.accessKey.isNullOrBlank() && !s.secretKey.isNullOrBlank()) StaticCredentialsProvider.create(AwsBasicCredentials.create(s.accessKey, s.secretKey))
        else DefaultCredentialsProvider.create()

    private fun presigner(s: AppProperties.Storage, endpoint: String?): S3Presigner = S3Presigner.builder()
        .region(Region.of(s.region)).credentialsProvider(creds(s))
        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(s.pathStyleAccess).checksumValidationEnabled(false).build())
        .apply { if (!endpoint.isNullOrBlank()) endpointOverride(URI.create(endpoint)) }
        .build()

    @Bean(destroyMethod = "close")
    fun s3Client(props: AppProperties): S3Client {
        val s = props.storage
        return S3Client.builder().region(Region.of(s.region)).credentialsProvider(creds(s))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(s.pathStyleAccess).build())
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .apply { if (!s.endpoint.isNullOrBlank()) endpointOverride(URI.create(s.endpoint)) }
            .build()
    }

    @Bean(destroyMethod = "close")
    fun publicS3Presigner(props: AppProperties): PublicPresigner =
        PublicPresigner(presigner(props.storage, props.storage.publicEndpoint?.takeIf { it.isNotBlank() } ?: props.storage.endpoint))

    @Bean(destroyMethod = "close")
    fun internalS3Presigner(props: AppProperties): InternalPresigner = InternalPresigner(presigner(props.storage, props.storage.endpoint))

    @Bean
    fun s3Storage(client: S3Client, pub: PublicPresigner, internal: InternalPresigner, props: AppProperties, clock: Clock): S3Storage =
        AwsS3Storage(client, pub.delegate, internal.delegate, props.storage.bucket, clock)
}

/** Distinct bean types so the two presigners (public host for phones, internal host for the ml-worker) cannot be mixed up. */
class PublicPresigner(val delegate: S3Presigner) : AutoCloseable { override fun close() = delegate.close() }
class InternalPresigner(val delegate: S3Presigner) : AutoCloseable { override fun close() = delegate.close() }
