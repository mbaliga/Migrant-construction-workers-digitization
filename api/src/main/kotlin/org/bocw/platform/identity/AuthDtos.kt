package org.bocw.platform.identity

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size


@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class OtpRequestBody(
    @field:NotBlank @field:Size(max = 20) @field:Schema(example = "+919876543210", description = "Indian mobile number; any common format is normalised")
    val phone: String = "",
    @field:Schema(allowableValues = ["login", "pin_reset"], defaultValue = "login")
    val purpose: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class OtpAccepted(val status: String = "accepted", val expiresInSeconds: Long)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class OtpVerifyBody(
    @field:NotBlank @field:Size(max = 20) val phone: String = "",
    @field:NotBlank @field:Size(min = 6, max = 6) @field:Schema(example = "123456") val code: String = "",
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerChoiceBody(
    @field:NotBlank @field:Size(max = 100) @field:Schema(description = "`choice_ticket` from the 409 `worker_choice_needed`") val choiceTicket: String = "",
    @field:Size(max = 40) @field:Schema(example = "1234", description = "The last four or more digits of the worker's registration or receipt number") val lastDigits: String = "",
    @field:Size(max = 12) @field:Schema(description = "Instead of `last_digits`: the worker's PIN") val pin: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class WorkerCodeLoginBody(
    @field:NotBlank @field:Size(max = 32) @field:Schema(example = "K7M2Q-9XH4P") val code: String = "",
    @field:Size(min = 16, max = 64) @field:Schema(description = "Made up by the app, the same for every try from one screen. When the answer to a right code gets lost, the same code with the same `attempt` works once more within ten minutes")
    val attempt: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PinSetBody(
    @field:NotBlank @field:Size(min = 4, max = 4) @field:Schema(example = "4821") val pin: String = "",
    @field:Size(max = 200) @field:Schema(description = "The refresh token of this phone: every other phone is signed out then") val refreshToken: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PinLoginBody(
    @field:Size(max = 20) @field:Schema(description = "The worker's own mobile. Leave out when `registration_no` is given.") val phone: String? = null,
    @field:Size(max = 40) @field:Schema(example = "ALOABC/2025/01234", description = "Instead of `phone`: for a worker who shares a mobile or has none")
    val registrationNo: String? = null,
    @field:NotBlank @field:Size(min = 4, max = 4) val pin: String = "",
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class PinResetBody(
    @field:NotBlank @field:Size(max = 20) val phone: String = "",
    @field:NotBlank @field:Size(min = 6, max = 6) val code: String = "",
    @field:NotBlank @field:Size(min = 4, max = 4) val newPin: String = "",
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class RefreshBody(@field:NotBlank @field:Size(max = 200) val refreshToken: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class MeResponse(
    val sub: String,
    val role: String,
    val regionIds: List<String>,
    val perms: List<String>,
    val deviceId: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TechChallengeBody(@field:NotBlank @field:Size(max = 64) val employeeCode: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TechChallengeResponse(val challengeId: String, val nonce: String, val expiresInSeconds: Long)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TechLoginBody(
    @field:NotBlank @field:Size(max = 64) val employeeCode: String = "",
    @field:NotBlank @field:Size(max = 64) val deviceId: String = "",
    @field:NotBlank @field:Size(max = 64) val challengeId: String = "",
    @field:NotBlank @field:Size(max = 200) @field:Schema(description = "base64 of the ASN.1 DER SHA256withECDSA signature")
    val signature: String = "",
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EnrollDeviceBody(
    @field:NotBlank @field:Size(max = 64) val employeeCode: String = "",
    @field:NotBlank @field:Size(max = 32) @field:Schema(example = "K7M2Q-9XH4P") val enrollmentCode: String = "",
    @field:NotBlank @field:Size(max = 400) @field:Schema(description = "base64 X.509 SubjectPublicKeyInfo of an ECDSA P-256 key")
    val publicKey: String = "",
    @field:Size(max = 100) val model: String? = null,
    @field:Size(max = 20) val androidVersion: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EnrollDeviceResponse(val deviceId: String, val techId: String)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class EnrollmentCodeResponse(val code: String, val expiresAt: java.time.Instant, val techId: String)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class DeviceRevokedResponse(val deviceId: String, val revokedAt: java.time.Instant, val tokensRevoked: Int)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AdminLoginBody(@field:NotBlank @field:Size(max = 200) val username: String = "", @field:NotBlank @field:Size(max = 200) val password: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class OidcLoginBody(
    @field:NotBlank @field:Size(max = 8000) val idToken: String = "",
    @field:Size(max = 200) @field:Schema(description = "The nonce from POST /v1/auth/admin/oidc/start that went into the authorization request; required when the server enforces nonces (default)")
    val nonce: String? = null,
    @field:Size(max = 200) @field:Schema(description = "The login_binding from POST /v1/auth/admin/oidc/start (never sent to the IdP); required with the nonce")
    val loginBinding: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class OidcStartResponse(
    @field:Schema(description = "Random, single use: put it in the authorization request's `nonce` parameter") val nonce: String,
    @field:Schema(description = "Random secret kept by the client; send it back with the id_token") val loginBinding: String,
    @field:Schema(description = "Seconds until the nonce expires") val expiresIn: Long,
)
