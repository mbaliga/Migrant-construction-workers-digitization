package org.bocw.platform.identity

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.TooManyRequestsException
import org.bocw.platform.common.UnauthorizedException
import org.bocw.platform.crypto.BlindIndex
import org.bocw.shared.id.Uuid7
import org.bocw.shared.validation.Phone
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

enum class OtpPurpose(val wire: String) { LOGIN("login"), PIN_RESET("pin_reset") }

/**
 * Phone OTP: 6 digits, keyed-hash at rest, 5 minute expiry, 5 attempts, constant-time compare, per-phone and per-IP
 * request limits (counted from otp_challenge itself, so limits hold across nodes). Unknown phones go through exactly
 * the same steps (a challenge row is stored, no SMS is sent) so neither responses nor limits reveal registration.
 * Statements are deliberately NOT wrapped in one transaction: attempt counters must persist when verification fails.
 */
@Service
class OtpService(
    private val jdbc: JdbcTemplate,
    private val blind: BlindIndex,
    private val sender: OtpSender,
    private val subjects: SubjectLookup,
    private val clock: Clock,
    private val guard: SignInGuard,
    props: AppProperties,
) {
    private val cfg = props.identity
    private val random = SecureRandom()

    /** @return the validated E.164 phone. Throws 400 only for malformed numbers, 429 when limits are hit. */
    fun request(rawPhone: String, ip: String?, purpose: OtpPurpose) {
        val phone = Phone.normaliseE164(rawPhone) ?: throw BadRequestException("Invalid phone number", "invalid_phone")
        val bidx = blind.phone(phone)!!
        val since = ts(clock.instant().minus(Duration.ofHours(1)))
        val perPhone = jdbc.queryForObject("SELECT count(*) FROM otp_challenge WHERE phone_bidx = ? AND created_at > ?", Int::class.java, bidx, since)!!
        if (perPhone >= cfg.otpPerPhonePerHour) throw TooManyRequestsException("Too many OTP requests", "otp_rate_limited", 3600)
        if (ip != null) {
            val perIp = jdbc.queryForObject("SELECT count(*) FROM otp_challenge WHERE ip = ?::inet AND created_at > ?", Int::class.java, ip, since)!!
            if (perIp >= cfg.otpPerIpPerHour) throw TooManyRequestsException("Too many OTP requests", "otp_rate_limited", 3600)
        }
        val code = cfg.testerOtp.ifEmpty { "%06d".format(random.nextInt(1_000_000)) }   // testerOtp: beta server only, enforced by ProdSecretsGuard
        val id = UUID.fromString(Uuid7.generate())
        val now = clock.instant()
        jdbc.update(
            """INSERT INTO otp_challenge (id, phone_bidx, purpose, code_hash, expires_at, max_attempts, ip, created_at)
               VALUES (?, ?, ?, ?, ?, ?, ?::inet, ?)""",
            id, bidx, purpose.wire, codeHash(id, code), ts(now.plus(Duration.ofSeconds(cfg.otpTtlSeconds))), cfg.otpMaxAttempts, ip, ts(now),
        )
        if (subjects.workersByPhone(phone).isNotEmpty() || subjects.staffOnPhone(bidx) != null) {
            sender.send(phone, "Your BOCW verification code is $code. It is valid for ${cfg.otpTtlSeconds / 60} minutes. Do not share it.")
        }
    }

    /**
     * Verifies [code] against the newest open challenge for the phone and consumes it. Returns the workers on that phone: usually one,
     * several when a family or a gang shares the number (the caller then asks which one, see [WorkerRecordSignIn]).
     * Every failure (no challenge, expired, wrong code, unknown phone, attempts exhausted) is the same 401 `invalid_otp`. Only a member of
     * staff who has just proved that the number is theirs is told that no worker's record goes with it (403 `no_worker_record`).
     */
    fun verify(rawPhone: String, code: String, purpose: OtpPurpose, ip: String?): List<UUID> {
        val phone = verifyCode(rawPhone, code, purpose, ip)
        return subjects.workersByPhone(phone).ifEmpty {
            throw if (subjects.staffOnPhone(blind.phone(phone)!!) != null) ForbiddenException("No worker's record goes with this number", "no_worker_record") else invalid()
        }
    }

    /** The code alone, whoever the number belongs to. Wrong codes also count for the address they come from. @return the number as E.164. */
    fun verifyCode(rawPhone: String, code: String, purpose: OtpPurpose, ip: String?): String = guard.watch(SignInGuard.Kind.CODE, ip) { checkCode(rawPhone, code, purpose) }

    private fun checkCode(rawPhone: String, code: String, purpose: OtpPurpose): String {
        val phone = Phone.normaliseE164(rawPhone) ?: throw invalid()
        val bidx = blind.phone(phone)!!
        val now = clock.instant()
        class Ch(val id: UUID, val hash: ByteArray)
        val ch = jdbc.query(
            """SELECT id, code_hash FROM otp_challenge
               WHERE phone_bidx = ? AND purpose = ? AND consumed_at IS NULL AND expires_at > ?
               ORDER BY created_at DESC LIMIT 1""",
            { rs, _ -> Ch(rs.getObject(1, UUID::class.java), rs.getBytes(2)) }, bidx, purpose.wire, ts(now),
        ).firstOrNull() ?: throw invalid()
        // count the attempt first (atomic); if the budget is exhausted the challenge is dead
        val counted = jdbc.update("UPDATE otp_challenge SET attempts = attempts + 1 WHERE id = ? AND attempts < max_attempts AND consumed_at IS NULL", ch.id)
        if (counted != 1) throw invalid()
        val ok = MessageDigest.isEqual(ch.hash, codeHash(ch.id, code.trim()))
        if (!ok) throw invalid()
        val consumed = jdbc.update("UPDATE otp_challenge SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL", ts(now), ch.id)
        if (consumed != 1) throw invalid()
        jdbc.update("UPDATE otp_challenge SET consumed_at = ? WHERE phone_bidx = ? AND purpose = ? AND consumed_at IS NULL", ts(now), bidx, purpose.wire)
        return phone
    }

    private fun codeHash(challengeId: UUID, code: String): ByteArray = blind.hash("otp|$challengeId", code)

    private fun invalid() = UnauthorizedException("Invalid or expired code", "invalid_otp")
}
