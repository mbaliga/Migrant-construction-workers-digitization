package org.bocw.platform.common

import org.springframework.boot.context.properties.ConfigurationProperties

/** Central typed configuration (prefix `bocw`). Modules add their own nested sections as they are built. */
@ConfigurationProperties(prefix = "bocw")
data class AppProperties(
    val jwt: Jwt = Jwt(),
    val crypto: Crypto = Crypto(),
    val storage: Storage = Storage(),
    val mlWorker: MlWorker = MlWorker(),
) {
    data class Jwt(
        val issuer: String = "bocw-platform",
        /** HS256 signing secret for dev; replaced by an asymmetric key / OIDC in production. PLACEHOLDER. */
        val secret: String = "dev-only-change-me-dev-only-change-me-0123456789",
        val accessTtlMinutes: Long = 30,
    )

    data class Crypto(
        /** `local` (master key from env) or `aws-kms` (stub). */
        val provider: String = "local",
        /** Base64 32-byte master key for the local KeyService. Never log. PLACEHOLDER default for dev/test only. */
        val localMasterKey: String = "ZGV2LW9ubHktbWFzdGVyLWtleS0zMi1ieXRlcy0hISE=",
        /** Key for HMAC-SHA256 blind indexes (base64). PLACEHOLDER default for dev/test only. */
        val blindIndexKey: String = "ZGV2LW9ubHktYmxpbmQtaW5kZXgta2V5LTMyLWJ5dGVz",
        val kmsKeyId: String? = null,
    )

    data class Storage(
        val endpoint: String? = null,
        val region: String = "ap-south-1",
        val bucket: String = "bocw-capture",
        val accessKey: String? = null,
        val secretKey: String? = null,
        val pathStyleAccess: Boolean = true,
        val presignTtlSeconds: Long = 900,
    )

    data class MlWorker(
        val serviceToken: String = "dev-ml-service-token",
    )
}
