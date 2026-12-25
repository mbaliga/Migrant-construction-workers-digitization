package org.bocw.platform.identity

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.UnauthorizedException
import org.bocw.platform.crypto.BlindIndex
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The six-digit PIN that goes with a staff mobile (V86). A code to the phone is not enough for people who can open other people's records, so
 * the PIN is the second half. It can be made only while the set-up is open, which an admin does when adding somebody or when a PIN is lost.
 */
@Component
class StaffPins(private val jdbc: JdbcTemplate, private val encoder: PasswordEncoder, private val clock: Clock, props: AppProperties) {
    private val maxFailures = props.identity.pinMaxFailures
    private val setupTtl = Duration.ofDays(props.identity.staffSetupDays)

    enum class State { READY, OPEN, CLOSED }

    fun state(bidx: ByteArray): State = jdbc.query(
        "SELECT pin_hash IS NOT NULL, setup_until FROM staff_login WHERE phone_bidx = ?",
        { rs, _ ->
            val open = rs.getTimestamp(2)?.toInstant()?.isAfter(clock.instant()) == true
            if (open) State.OPEN else if (rs.getBoolean(1)) State.READY else State.CLOSED
        }, bidx,
    ).firstOrNull() ?: State.CLOSED

    /** Lets the owner of the number make a PIN. With [replace] also when there is one already (a lost PIN): the old one stops working at once. */
    fun open(bidx: ByteArray, by: UUID?, replace: Boolean): Instant? {
        val now = clock.instant()
        val until = now.plus(setupTtl)
        val n = jdbc.update(
            """INSERT INTO staff_login (phone_bidx, setup_until, opened_by) VALUES (?, ?, ?)
               ON CONFLICT (phone_bidx) DO UPDATE SET setup_until = excluded.setup_until, opened_by = excluded.opened_by, updated_at = ?,
                   pin_hash = NULL, failed_attempts = 0, locked_until = NULL
                 WHERE ? OR staff_login.pin_hash IS NULL""",
            bidx, ts(until), by, ts(now), replace,
        )
        return until.takeIf { n == 1 }
    }

    /** A number that nobody on the staff uses any more keeps no PIN. */
    fun forget(bidx: ByteArray) { jdbc.update("DELETE FROM staff_login WHERE phone_bidx = ?", bidx) }

    /** @return false when the set-up is closed (used already, or too late). */
    fun make(bidx: ByteArray, pin: String): Boolean {
        val now = ts(clock.instant())
        return jdbc.update(
            """UPDATE staff_login SET pin_hash = ?, setup_until = NULL, failed_attempts = 0, locked_until = NULL, set_at = ?, updated_at = ?
                WHERE phone_bidx = ? AND setup_until > ?""", encoder.encode(pin), now, now, bidx, now,
        ) == 1
    }

    /** One statement counts the try and locks after [maxFailures], so guesses made at the same time cannot all slip through. */
    fun check(bidx: ByteArray, pin: String) {
        class Try(val hash: String, val failed: Int)
        val now = clock.instant()
        val t = jdbc.query(
            """UPDATE staff_login SET failed_attempts = failed_attempts + 1, updated_at = ?,
                      locked_until = CASE WHEN failed_attempts + 1 >= ? THEN ?::timestamptz + make_interval(mins => LEAST(60, 1 << LEAST(failed_attempts + 1 - ?, 6))) ELSE locked_until END
                WHERE phone_bidx = ? AND pin_hash IS NOT NULL AND failed_attempts < ? AND (locked_until IS NULL OR locked_until <= ?)
                RETURNING pin_hash, failed_attempts""",
            { rs, _ -> Try(rs.getString(1), rs.getInt(2)) }, ts(now), maxFailures, ts(now), maxFailures, bidx, HARD_CAP, ts(now),
        ).firstOrNull() ?: throw ApiException(HttpStatus.FORBIDDEN, "pin_locked", "Too many wrong PINs: wait, or ask an admin to open the set-up again")
        if (!encoder.matches(pin, t.hash)) throw UnauthorizedException("Wrong PIN", "wrong_pin")
        jdbc.update("UPDATE staff_login SET failed_attempts = 0, locked_until = NULL WHERE phone_bidx = ? AND failed_attempts = ?", bidx, t.failed)
    }

    companion object {
        /** Wrong PINs in all, after which only an admin can help. */
        const val HARD_CAP = 30

        fun validate(pin: String) {
            if (!Regex("[0-9]{6}").matches(pin)) throw BadRequestException("The PIN must be six digits", "invalid_pin")
            val steps = pin.zipWithNext { a, b -> b - a }.toSet()
            if (steps.size == 1 && steps.first() in -1..1 || pin.chunked(2).toSet().size == 1 || pin.chunked(3).toSet().size == 1) {
                throw BadRequestException("This PIN is too easy to guess", "weak_pin")
            }
        }
    }
}

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class StaffVerifyBody(
    @field:NotBlank @field:Size(max = 20) val phone: String = "",
    @field:NotBlank @field:Size(min = 6, max = 6) val code: String = "",
    @field:Pattern(regexp = "field|office") @field:Schema(allowableValues = ["field", "office"], description = "`field`: the Field app and the field page. `office`: the office page.")
    val app: String = "field",
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class StaffTicket(
    val ticket: String, val expiresIn: Long,
    @field:Schema(allowableValues = ["enter", "create"], description = "`create`: first sign-in, ask for a new six-digit PIN twice. `enter`: ask for the PIN.") val pin: String,
    @field:Schema(description = "Send `public_key` with /login: this person works in the field") val needsKey: Boolean,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class StaffLoginBody(
    @field:NotBlank @field:Size(max = 100) val ticket: String = "",
    @field:NotBlank @field:Size(max = 6) @field:Schema(example = "482150") val pin: String = "",
    @field:Size(max = 400) @field:Schema(description = "When `needs_key`: base64 X.509 SubjectPublicKeyInfo of this phone's or browser's own ECDSA P-256 key") val publicKey: String? = null,
    @field:Size(max = 100) val model: String? = null,
    @field:Size(max = 20) val androidVersion: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class StaffSession(
    val accessToken: String, val expiresIn: Long, val refreshToken: String, val tokenType: String = "Bearer", val role: String,
    @field:Schema(description = "Field work only: keep it with the key and the employee code, for signing in with the key from now on") val deviceId: String? = null,
    val employeeCode: String? = null,
)

/**
 * The same sign-in as a worker's, for people an admin has given access: the mobile number, the code sent to it, then their PIN. What opens
 * depends only on what the admin granted; a right code for a number without access gets 403 `no_access`.
 */
@Service
class StaffSignInService(
    private val jdbc: JdbcTemplate,
    private val otp: OtpService,
    private val blind: BlindIndex,
    private val subjects: SubjectLookup,
    private val pins: StaffPins,
    private val devices: TechDeviceService,
    private val admins: AdminAuthService,
    private val tokens: TokenService,
    private val rls: org.bocw.platform.common.RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
) {
    private val random = SecureRandom()

    private fun SubjectLookup.Staff?.opens(app: String) = this != null && (adminId != null || (app == "field" && techId != null))

    fun verify(body: StaffVerifyBody, ip: String?): StaffTicket {
        val bidx = blind.phone(otp.verifyCode(body.phone, body.code, OtpPurpose.LOGIN, ip))!!
        val who = subjects.staffOnPhone(bidx)
        if (!who.opens(body.app)) throw noAccess()
        val state = pins.state(bidx)
        if (state == StaffPins.State.CLOSED) throw ForbiddenException("An admin has to open the set-up for this number", "setup_closed")
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        jdbc.update(
            "INSERT INTO staff_ticket (ticket_hash, phone_bidx, app, makes_pin, expires_at) VALUES (?, ?, ?, ?, ?)",
            sha256(raw.toByteArray()), bidx, body.app, state == StaffPins.State.OPEN, ts(clock.instant().plus(TICKET_TTL)),
        )
        return StaffTicket(raw, TICKET_TTL.seconds, if (state == StaffPins.State.OPEN) "create" else "enter", needsKey = body.app == "field" && who!!.techId != null)
    }

    fun login(body: StaffLoginBody): StaffSession {
        class Ticket(val bidx: ByteArray, val app: String, val makes: Boolean)
        val hash = sha256(body.ticket.toByteArray())
        val t = jdbc.query(
            "UPDATE staff_ticket SET attempts = attempts + 1 WHERE ticket_hash = ? AND attempts < ? AND expires_at > ? RETURNING phone_bidx, app, makes_pin",
            { rs, _ -> Ticket(rs.getBytes(1), rs.getString(2), rs.getBoolean(3)) }, hash, TICKET_TRIES, ts(clock.instant()),
        ).firstOrNull() ?: throw UnauthorizedException("This sign-in has run out; ask for a new code", "invalid_ticket")
        val who = subjects.staffOnPhone(t.bidx).takeIf { it.opens(t.app) } ?: throw noAccess()
        val tech = who.techId.takeIf { t.app == "field" }
        if (tech != null && body.publicKey.isNullOrBlank()) throw BadRequestException("This phone's own key is needed", "key_needed")
        if (t.makes) {
            StaffPins.validate(body.pin)
            if (!pins.make(t.bidx, body.pin)) throw ForbiddenException("An admin has to open the set-up for this number", "setup_closed")
        } else pins.check(t.bidx, body.pin)
        val (session, device) = if (tech != null) {
            val device = devices.registerSignedIn(tech, body.publicKey!!, body.model, body.androidVersion)
            val p = subjects.load("field_tech", tech, device) ?: throw noAccess()
            audit.recordAs(AuditActor.of(p), "login", "field_tech", tech, detail = mapOf("method" to "phone_pin"))
            tokens.issueNewSession(p) to device
        } else admins.issue(who.adminId!!, "phone_pin") to null
        if (t.makes) audit.recordAs(AuditActor(if (tech != null) "field_tech" else "admin", tech ?: who.adminId, session.role), "staff_pin_set", "identity")
        jdbc.update("DELETE FROM staff_ticket WHERE ticket_hash = ?", hash)
        val code = tech?.let { id ->
            rls.run(org.bocw.platform.common.RlsContext.system()) { jdbc.queryForObject("SELECT employee_code FROM field_tech WHERE id = ?", String::class.java, id) }
        }
        return StaffSession(session.accessToken, session.expiresIn, session.refreshToken, role = session.role, deviceId = device?.toString(), employeeCode = code)
    }

    private fun noAccess() = ForbiddenException("This number has not been given access here", "no_access")

    companion object {
        val TICKET_TTL: Duration = Duration.ofMinutes(10)
        const val TICKET_TRIES = 6
    }
}

@RestController
@RequestMapping("/v1/auth/staff")
@Tag(name = "Auth: staff", description = "Field techs and office staff: mobile number, code by SMS, then a six-digit PIN. Access and role are what an admin granted.")
class StaffSignInController(private val signIn: StaffSignInService) {
    @PostMapping("/verify")
    @Operation(
        summary = "Check the code sent to a staff mobile",
        description = "Ask for the code with POST /v1/auth/worker/otp/request, the same for everybody. 401 `invalid_otp`. After a right code: 403 `no_access` when no admin gave this number " +
            "access to that app, 403 `setup_closed` when there is no PIN yet and an admin has to open the set-up again. Otherwise a `ticket` for /login.",
    )
    fun verify(@Valid @RequestBody body: StaffVerifyBody, req: jakarta.servlet.http.HttpServletRequest): StaffTicket =
        signIn.verify(body, AuditService.normaliseIp(req.remoteAddr ?: ""))

    @PostMapping("/login")
    @Operation(
        summary = "PIN, and for field work this phone's own key: receive tokens",
        description = "400 `invalid_pin` or `weak_pin` (a new PIN), 401 `wrong_pin`, 403 `pin_locked` (5 wrong ones, then 1, 2, 4 ... 60 minutes), 401 `invalid_ticket` after ten minutes or six tries. " +
            "For field work the phone or browser is enrolled here, and signs in with its key (/v1/auth/tech/challenge) from then on.",
    )
    fun login(@Valid @RequestBody body: StaffLoginBody): StaffSession = signIn.login(body)
}
