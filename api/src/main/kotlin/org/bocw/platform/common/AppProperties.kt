package org.bocw.platform.common

import org.springframework.boot.context.properties.ConfigurationProperties

/** Central typed configuration (prefix `bocw`). Modules add their own nested sections as they are built. */
@ConfigurationProperties(prefix = "bocw")
data class AppProperties(
    val jwt: Jwt = Jwt(),
    val identity: Identity = Identity(),
    val crypto: Crypto = Crypto(),
    val storage: Storage = Storage(),
    val mlWorker: MlWorker = MlWorker(),
) {
    data class Jwt(
        val issuer: String = "bocw-platform",
        /**
         * ES256 signing key: PKCS#8 PEM of an EC P-256 private key (env BOCW_JWT_PRIVATE_KEY_PEM; literal `\n` accepted).
         * Blank = generate an EPHEMERAL key at startup (dev/test only, tokens die with the process; refused under profile `prod`).
         */
        val privateKeyPem: String = "",
        val accessTtlMinutes: Long = 15,
    )

    data class Identity(
        val otpTtlSeconds: Long = 300,
        val otpMaxAttempts: Int = 5,
        val otpPerPhonePerHour: Int = 5,
        val otpPerIpPerHour: Int = 30,
        val pinMaxFailures: Int = 5,
        val pinBcryptStrength: Int = 12,
        val workerRefreshTtlDays: Long = 30,
        val techRefreshTtlDays: Long = 7,
        val adminRefreshTtlHours: Long = 12,
        val enrollmentCodeTtlHours: Long = 24,
        val loginChallengeTtlSeconds: Long = 120,
        val devAdminLogin: DevAdminLogin = DevAdminLogin(),
    )

    /** Dev-only admin password login (profile `dev` sets enabled=true) plus the demo admins seeded at startup. */
    data class DevAdminLogin(
        val enabled: Boolean = false,
        val admins: List<DevAdmin> = emptyList(),
    )

    data class DevAdmin(
        val email: String = "",
        val password: String = "",
        val role: String = "district_coordinator",
        /** District names (demo regions are created on demand); a state_admin gets the whole demo state. */
        val districts: List<String> = emptyList(),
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
        /** Endpoint written into presigned PUT URLs for phones (e.g. the public MinIO/S3 URL); defaults to [endpoint]. */
        val publicEndpoint: String? = null,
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
