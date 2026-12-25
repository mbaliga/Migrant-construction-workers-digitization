package support.ankita.api.model

import kotlinx.serialization.Serializable

@Serializable
data class AuthTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresIn: Long = 900,
    val tokenType: String = "Bearer",
    val role: String,
    /** Whose sign-in this is: the id of the worker or of the member of staff. */
    val subject: String? = null,
)

@Serializable data class OtpRequestBody(val phone: String, val purpose: String? = null)
@Serializable data class OtpAccepted(val status: String, val expiresInSeconds: Long)
@Serializable data class OtpVerifyBody(val phone: String, val code: String)
/** With [refreshToken], this phone's own, every other phone is signed out. */
@Serializable data class PinSetBody(val pin: String, val refreshToken: String? = null)
/** [phone], or [registrationNo] for a worker who shares a phone or has none. */
@Serializable data class PinLoginBody(val phone: String? = null, val registrationNo: String? = null, val pin: String)
@Serializable data class WorkerChoiceBody(val choiceTicket: String, val lastDigits: String = "", val pin: String? = null)
@Serializable data class WorkerCodeLoginBody(val code: String, val attempt: String)
@Serializable data class PinResetBody(val phone: String, val code: String, val newPin: String)
/** Staff: the number and code everybody uses, then a six-digit PIN. [app] `field` is this app. */
@Serializable data class StaffVerifyBody(val phone: String, val code: String, val app: String = "field")
/** [pin] is `create` at the first sign-in, else `enter`. With [needsKey] this phone's own key goes along with the PIN. */
@Serializable data class StaffTicket(val ticket: String, val expiresIn: Long, val pin: String, val needsKey: Boolean)
@Serializable data class StaffLoginBody(val ticket: String, val pin: String, val publicKey: String? = null, val model: String? = null, val androidVersion: String? = null)

@Serializable
data class StaffSession(
    val accessToken: String, val refreshToken: String, val expiresIn: Long, val tokenType: String = "Bearer", val role: String,
    val deviceId: String? = null, val employeeCode: String? = null,
)

@Serializable data class RefreshBody(val refreshToken: String)
@Serializable data class TechChallengeBody(val employeeCode: String)
@Serializable data class TechChallengeResponse(val challengeId: String, val nonce: String, val expiresInSeconds: Long)
@Serializable data class TechLoginBody(val employeeCode: String, val deviceId: String, val challengeId: String, val signature: String)
@Serializable data class OidcLoginBody(val idToken: String, val nonce: String? = null, val loginBinding: String? = null)
/** Server-issued, single-use nonce for one OIDC sign-in; [loginBinding] stays on the phone (never sent to the IdP). */
@Serializable data class OidcStartResponse(val nonce: String, val loginBinding: String, val expiresIn: Long = 600)
@Serializable data class AdminLoginBody(val username: String, val password: String)

@Serializable
data class EnrollDeviceBody(
    val employeeCode: String,
    val enrollmentCode: String,
    val publicKey: String,
    val model: String? = null,
    val androidVersion: String? = null,
)

@Serializable data class EnrollDeviceResponse(val deviceId: String, val techId: String)

@Serializable
data class MeResponse(
    val sub: String,
    val role: String,
    val regionIds: List<String> = emptyList(),
    val perms: List<String> = emptyList(),
    val deviceId: String? = null,
)
