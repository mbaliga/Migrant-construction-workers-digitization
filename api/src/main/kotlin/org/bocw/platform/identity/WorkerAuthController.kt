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
    private val records: WorkerRecordSignIn,
    private val tokens: TokenService,
    private val guard: SignInGuard,
    private val audit: AuditService,
    props: AppProperties,
) {
    private val ttl = props.identity.otpTtlSeconds

    @PostMapping("/otp/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(
        summary = "Request a login OTP by SMS",
        description = "Always answers 202 for a well-formed phone, whether or not a worker is registered (no enumeration). " +
            "Limits: 5 requests per phone and hour, and a much higher one for each address, because a whole camp can share one (429). Code: 6 digits, valid 5 minutes, 5 verification attempts. " +
            "`purpose=pin_reset` issues a code usable only at /pin/reset.",
    )
    fun requestOtp(@Valid @RequestBody body: OtpRequestBody, req: HttpServletRequest): OtpAccepted {
        val purpose = when (body.purpose) {
            null, "login" -> OtpPurpose.LOGIN
            "pin_reset" -> OtpPurpose.PIN_RESET
            else -> throw BadRequestException("Unknown purpose", "invalid_purpose")
        }
        otp.request(body.phone, ip(req), purpose, req.getHeader("Accept-Language"))
        return OtpAccepted(expiresInSeconds = ttl)
    }

    @PostMapping("/otp/verify")
    @Operation(summary = "Verify the OTP and receive tokens", description = "Wrong, expired, exhausted or unknown-phone attempts are all 401 `invalid_otp`. When several workers share the number, a right code " +
        "answers 409 `worker_choice_needed` with `choice_ticket` and `expires_in`: ask for the last digits of the worker's card and call /otp/choose.")
    fun verifyOtp(@Valid @RequestBody body: OtpVerifyBody, req: HttpServletRequest): AuthTokens =
        login(only(body.phone, otp.verify(body.phone, body.code, OtpPurpose.LOGIN, ip(req))), "otp")

    @PostMapping("/otp/choose")
    @Operation(
        summary = "Say which worker on a shared number is signing in",
        description = "`last_digits`: the last four or more digits of the worker's registration or receipt number, or `pin` instead, the worker's PIN; a wrong PIN counts as on /pin/login. 401 `wrong_digits` (five tries for each ticket), " +
            "401 `invalid_choice_ticket` when it ran out, 409 `more_digits_needed` when two numbers end alike. The answer never says who else uses the number. " +
            "After a `pin_reset` code this signs the worker in too: set the new PIN with /pin/set.",
    )
    fun choose(@Valid @RequestBody body: WorkerChoiceBody, req: HttpServletRequest): AuthTokens =
        login(guard.watch(SignInGuard.Kind.CODE, ip(req)) { records.choose(body.choiceTicket, body.lastDigits, body.pin?.trim()?.ifEmpty { null }) }, "otp_and_card")

    @PostMapping("/code/login")
    @Operation(
        summary = "Sign in with a one-time code from Ankita's staff",
        description = "For a worker without a usable mobile. The code (POST /v1/workers/{id}/sign-in-code) works once, for 24 hours; 401 `invalid_code` otherwise. `attempt` lets the same screen ask again when the answer got lost. " +
            "Staff give it after a phone is lost too, so every earlier sign-in of the worker ends. Offer to set a PIN straight away: from then on the worker signs in with registration number and PIN.",
    )
    fun codeLogin(@Valid @RequestBody body: WorkerCodeLoginBody): AuthTokens {
        val worker = records.redeem(body.code, body.attempt)
        tokens.revokeForSubject("worker", worker, "staff_code")
        return login(worker, "staff_code")
    }

    private fun only(phone: String, workers: List<java.util.UUID>): java.util.UUID =
        workers.singleOrNull() ?: throw records.choiceNeeded(org.bocw.shared.validation.Phone.normaliseE164(phone)!!)

    @PostMapping("/pin/set")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Set or change the 4-digit PIN (authenticated worker)", description = "With `refresh_token`, the one of this phone, every other phone of the worker is signed out.")
    fun setPin(@Valid @RequestBody body: PinSetBody) {
        val actor = CurrentActor.require(Role.WORKER)
        pins.setPin(actor.subject, body.pin)
        body.refreshToken?.let { tokens.revokeOthers("worker", actor.subject, it, "pin_set") }
        audit.record("pin_set", "worker", actor.subject)
    }

    @PostMapping("/pin/login")
    @Operation(
        summary = "PIN login (fallback when SMS is unavailable)",
        description = "With `phone`, or with `registration_no` for a worker who shares a mobile or has none (a shared number is answered like an unknown one). 5 consecutive failures lock the PIN with doubling backoff (1, 2, 4 ... 60 min). Bad PIN, locked, no PIN set and unknown phone are all 401 `invalid_credentials`. " +
            "Failures also count for the address: 429 `sign_in_paused` then, and the way in by SMS code stays open.",
    )
    fun pinLogin(@Valid @RequestBody body: PinLoginBody, req: HttpServletRequest): AuthTokens = login(pins.login(body.phone, body.registrationNo, body.pin, ip(req)), "pin")

    @PostMapping("/pin/reset")
    @Operation(summary = "Reset the PIN with an OTP", description = "Request an OTP with purpose=pin_reset first. Clears any lock and revokes existing sessions. " +
        "A shared number answers 409 `worker_choice_needed` like /otp/verify.")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun resetPin(@Valid @RequestBody body: PinResetBody, req: HttpServletRequest) {
        WorkerAuthService.validatePin(body.newPin)
        val workerId = only(body.phone, otp.verify(body.phone, body.code, OtpPurpose.PIN_RESET, ip(req)))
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
