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
    val emulation: Emulation = Emulation(),
    /**
     * Whether an admin alone may erase a captured form that was never linked to a worker. Off: deleting for good takes the worker, a field
     * tech and an admin, and such a form has no worker to ask.
     */
    val unlinkedBundleErasure: Boolean = false,
) {
    data class Jwt(
        val issuer: String = "bocw-platform",
        /**
         * ES256 signing key: PKCS#8 PEM of an EC P-256 private key (env BOCW_JWT_PRIVATE_KEY_PEM; literal `\n` accepted).
         * Blank = generate an EPHEMERAL key at startup (dev/test only, tokens die with the process; refused under the profiles `prod` and `beta`).
         */
        val privateKeyPem: String = "",
        val accessTtlMinutes: Long = 15,
    )

    data class Identity(
        val otpTtlSeconds: Long = 300,
        val otpMaxAttempts: Int = 5,
        /** Beta server only (no real SMS there): one 6-digit code every sample worker can sign in with. Blank = random codes. Refused outside profile `beta`. */
        val testerOtp: String = "",
        val otpPerPhonePerHour: Int = 5,
        /** High on purpose: a labour camp often shares one address. Messages go to known numbers only, and wrong codes have their own limit below. */
        val otpPerIpPerHour: Int = 600,
        /** Wrong codes from one address (an hour, a day) and from everybody (an hour) before verifying pauses. */
        val otpFailuresPerIpPerHour: Int = 100,
        val otpFailuresPerIpPerDay: Int = 400,
        val otpFailuresPerHour: Int = 3000,
        /** Wrong PINs from one address (an hour, a day) and from everybody (an hour) before the PIN way in pauses. The SMS way in stays open. */
        val pinFailuresPerIpPerHour: Int = 30,
        val pinFailuresPerIpPerDay: Int = 100,
        val pinFailuresPerHour: Int = 500,
        val pinMaxFailures: Int = 5,
        val pinBcryptStrength: Int = 12,
        /** How long a member of staff has to make their PIN after an admin added them or opened the set-up again. */
        val staffSetupDays: Long = 7,
        val workerRefreshTtlDays: Long = 30,
        val techRefreshTtlDays: Long = 7,
        val adminRefreshTtlHours: Long = 12,
        val enrollmentCodeTtlHours: Long = 24,
        val loginChallengeTtlSeconds: Long = 120,
        val devAdminLogin: DevAdminLogin = DevAdminLogin(),
        /** Base of the invite deep link sent by SMS (`<base>?e=<employee_code>`); Android App Links on the domain open the Field app. */
        val inviteLinkBase: String = "https://ankita.support/join",
        /** The nightly purge deletes expired codes, challenges, OTPs, refresh tokens and unaccepted invites this long after expiry. */
        val purgeGraceHours: Long = 24,
        /** Admin sign-in through the NGO's identity provider (OIDC). Blank issuer = not configured (the stub answers 501). */
        val oidc: Oidc = Oidc(),
    )

    data class Oidc(
        /** Exact `iss` of the IdP, e.g. https://login.example.org/realms/ngo. */
        val issuer: String = "",
        /** JWKS URL of the IdP (from its discovery document). Required when [issuer] is set. */
        val jwksUri: String = "",
        /** Accepted `aud` values: the client id(s) of the Field app / admin console. */
        val audiences: List<String> = emptyList(),
        /** Token signature algorithms accepted. */
        val algorithms: List<String> = listOf("RS256", "ES256", "PS256"),
        /** The id_token must carry a nonce this server issued (/v1/auth/admin/oidc/start), consumed on use. */
        val requireNonce: Boolean = true,
        val clockSkewSeconds: Long = 60,
        /** JWKS cache: keys are re-fetched after this long, or at once (rate limited) when a token names an unknown key id. */
        val jwksCacheMinutes: Long = 15,
    )

    /** Admin "view as tech" sessions. The session lives as long as its single token (no refresh); capped at 10 minutes. */
    data class Emulation(
        val tokenTtlMinutes: Long = 10,
    )

    /** Test-only admin password login (profiles `dev` and `beta` set enabled=true; refused under `prod`) plus the demo admins seeded at startup. */
    data class DevAdminLogin(
        val enabled: Boolean = false,
        val admins: List<DevAdmin> = emptyList(),
        /** The sample staff numbers sign in with this PIN after the code. Blank: each makes one at the first sign-in. */
        val staffPin: String = "",
        /** One sample field tech gets this mobile. Blank: none. */
        val techPhone: String = "",
    )

    data class DevAdmin(
        val email: String = "",
        val password: String = "",
        val role: String = "district_coordinator",
        /** District names (demo regions are created on demand); a state_admin gets the whole demo state. */
        val districts: List<String> = emptyList(),
        /** Sample mobile for the sign-in everybody uses. Blank: none. */
        val phone: String = "",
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
