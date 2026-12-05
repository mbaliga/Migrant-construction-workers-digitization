package org.bocw.platform.identity

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.Role
import org.bocw.platform.common.UnauthorizedException
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/v1/auth/worker")
@Tag(name = "Auth: worker", description = "Phone OTP login with a 4-digit PIN fallback. Workers must already exist (created by field techs during enrollment).")
class WorkerAuthController(
    private val otp: OtpService,
    private val pins: WorkerAuthService,
    private val subjects: SubjectLookup,
    private val tokens: TokenService,
    private val audit: AuditService,
    props: AppProperties,
) {
    private val ttl = props.identity.otpTtlSeconds

    @PostMapping("/otp/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(
        summary = "Request a login OTP by SMS",
        description = "Always answers 202 for a well-formed phone, whether or not a worker is registered (no enumeration). " +
            "Limits: 5 requests per phone and 30 per IP per hour (429). Code: 6 digits, valid 5 minutes, 5 verification attempts. " +
            "`purpose=pin_reset` issues a code usable only at /pin/reset.",
    )
    fun requestOtp(@Valid @RequestBody body: OtpRequestBody, req: HttpServletRequest): OtpAccepted {
        val purpose = when (body.purpose) {
            null, "login" -> OtpPurpose.LOGIN
            "pin_reset" -> OtpPurpose.PIN_RESET
            else -> throw BadRequestException("Unknown purpose", "invalid_purpose")
        }
        otp.request(body.phone, ip(req), purpose)
        return OtpAccepted(expiresInSeconds = ttl)
    }

    @PostMapping("/otp/verify")
    @Operation(summary = "Verify the OTP and receive tokens", description = "Wrong, expired, exhausted or unknown-phone attempts are all 401 `invalid_otp`.")
    fun verifyOtp(@Valid @RequestBody body: OtpVerifyBody): AuthTokens =
        login(otp.verify(body.phone, body.code, OtpPurpose.LOGIN), "otp")

    @PostMapping("/pin/set")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Set or change the 4-digit PIN (authenticated worker)")
    fun setPin(@Valid @RequestBody body: PinSetBody) {
        val actor = CurrentActor.require(Role.WORKER)
        pins.setPin(actor.subject, body.pin)
        audit.record("pin_set", "worker", actor.subject)
    }

    @PostMapping("/pin/login")
    @Operation(
        summary = "PIN login (fallback when SMS is unavailable)",
        description = "5 consecutive failures lock the PIN with doubling backoff (1, 2, 4 ... 60 min). Bad PIN, locked, no PIN set and unknown phone are all 401 `invalid_credentials`.",
    )
    fun pinLogin(@Valid @RequestBody body: PinLoginBody): AuthTokens = login(pins.login(body.phone, body.pin), "pin")

    @PostMapping("/pin/reset")
    @Operation(summary = "Reset the PIN with an OTP", description = "Request an OTP with purpose=pin_reset first. Clears any lock and revokes existing sessions.")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun resetPin(@Valid @RequestBody body: PinResetBody) {
        WorkerAuthService.validatePin(body.newPin)
        val workerId = otp.verify(body.phone, body.code, OtpPurpose.PIN_RESET)
        pins.setPin(workerId, body.newPin)
        tokens.revokeForSubject("worker", workerId, "pin_reset")
        audit.recordAs(AuditActor("worker", workerId, Role.WORKER.wire), "pin_reset", "worker", workerId)
    }

    private fun login(workerId: java.util.UUID, method: String): AuthTokens {
        val p = subjects.load("worker", workerId, null) ?: throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        audit.recordAs(AuditActor.of(p), "login", "worker", workerId, detail = mapOf("method" to method))
        return tokens.issueNewSession(p)
    }

    private fun ip(req: HttpServletRequest): String? = AuditService.normaliseIp(req.remoteAddr ?: "")
}
