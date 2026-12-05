package org.bocw.platform.identity

import java.time.Clock
import java.time.Duration
import java.util.UUID
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.UnauthorizedException
import org.bocw.shared.id.Uuid7
import org.bocw.shared.validation.Phone
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service

/**
 * 4-digit PIN fallback for workers. The PIN is stored as a bcrypt hash; after [AppProperties.Identity.pinMaxFailures]
 * consecutive failures the account locks with doubling backoff (1, 2, 4 ... 60 minutes). Failures, locks, unknown phones
 * and "no PIN set" are all the same 401 so nothing reveals whether a phone is registered or locked.
 * The PIN can only be (re)set by an authenticated worker, or through an OTP-verified reset.
 */
@Service
class WorkerAuthService(
    private val jdbc: JdbcTemplate,
    private val encoder: PasswordEncoder,
    private val subjects: SubjectLookup,
    private val clock: Clock,
    props: AppProperties,
) {
    private val cfg = props.identity
    private val dummyHash: String = encoder.encode("0000-dummy")

    fun setPin(workerId: UUID, pin: String) {
        validatePin(pin)
        val hash = encoder.encode(pin)
        val now = ts(clock.instant())
        jdbc.update(
            """INSERT INTO worker_pin (id, worker_id, pin_hash, failed_attempts, locked_until, set_at, created_by)
               VALUES (?, ?, ?, 0, NULL, ?, ?)
               ON CONFLICT (worker_id) DO UPDATE
                 SET pin_hash = EXCLUDED.pin_hash, failed_attempts = 0, locked_until = NULL, set_at = EXCLUDED.set_at,
                     updated_at = EXCLUDED.set_at, version = worker_pin.version + 1""",
            UUID.fromString(Uuid7.generate()), workerId, hash, now, workerId,
        )
    }

    /** @return worker id on success. */
    fun login(rawPhone: String, pin: String): UUID {
        val phone = Phone.normaliseE164(rawPhone)
        val workerId = phone?.let(subjects::workerIdByPhone)
        class Row(val hash: String, val lockedUntil: java.time.Instant?)
        val row = workerId?.let {
            jdbc.query("SELECT pin_hash, locked_until FROM worker_pin WHERE worker_id = ? AND deleted_at IS NULL",
                { rs, _ -> Row(rs.getString(1), rs.getTimestamp(2)?.toInstant()) }, it).firstOrNull()
        }
        if (workerId == null || row == null) {
            encoder.matches(pin, dummyHash)   // equalise timing
            throw bad()
        }
        val now = clock.instant()
        val locked = row.lockedUntil != null && row.lockedUntil.isAfter(now)
        val matches = encoder.matches(pin, row.hash)
        if (locked) throw bad()
        if (!matches) {
            val failures = jdbc.queryForObject(
                "UPDATE worker_pin SET failed_attempts = failed_attempts + 1, updated_at = ? WHERE worker_id = ? RETURNING failed_attempts",
                Int::class.java, ts(now), workerId,
            )!!
            if (failures >= cfg.pinMaxFailures) {
                val minutes = minOf(60L, 1L shl minOf(failures - cfg.pinMaxFailures, 6))
                jdbc.update("UPDATE worker_pin SET locked_until = ? WHERE worker_id = ?", ts(now.plus(Duration.ofMinutes(minutes))), workerId)
            }
            throw bad()
        }
        jdbc.update("UPDATE worker_pin SET failed_attempts = 0, locked_until = NULL WHERE worker_id = ? AND (failed_attempts <> 0 OR locked_until IS NOT NULL)", workerId)
        return workerId
    }

    private fun bad() = UnauthorizedException("Invalid credentials", "invalid_credentials")

    companion object {
        private val WEAK = setOf("0000", "1111", "2222", "3333", "4444", "5555", "6666", "7777", "8888", "9999", "1234", "4321", "0123", "3210")

        fun validatePin(pin: String) {
            if (pin.length != 4 || !pin.all { it in '0'..'9' }) throw BadRequestException("PIN must be exactly 4 digits", "invalid_pin")
            if (pin in WEAK) throw BadRequestException("PIN is too easy to guess", "weak_pin")
        }
    }
}
