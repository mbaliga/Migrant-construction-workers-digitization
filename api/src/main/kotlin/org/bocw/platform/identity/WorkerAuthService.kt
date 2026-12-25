package org.bocw.platform.identity

import java.time.Clock
import java.util.UUID
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.UnauthorizedException
import org.bocw.shared.id.Uuid7
import org.bocw.shared.validation.Phone
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service

/**
 * 4-digit PIN fallback for workers. The PIN is stored as a bcrypt hash; after `pinMaxFailures`
 * consecutive failures the account locks with doubling backoff (1, 2, 4 ... 60 minutes). Failures, locks, unknown phones
 * and "no PIN set" are all the same 401 so nothing reveals whether a phone is registered or locked.
 * The PIN can only be (re)set by an authenticated worker, or through an OTP-verified reset.
 */
@Service
class WorkerAuthService(
    private val jdbc: JdbcTemplate,
    private val encoder: PasswordEncoder,
    private val subjects: SubjectLookup,
    private val records: WorkerRecordSignIn,
    private val clock: Clock,
    private val guard: SignInGuard,
    private val pins: WorkerPins,
) {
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

    /** @return worker id on success. Failures count for the worker and, whoever they were for, for the address they came from ([SignInGuard]). */
    fun login(rawPhone: String?, registrationNo: String?, pin: String, ip: String?): UUID = guard.watch(SignInGuard.Kind.PIN, ip) { check(rawPhone, registrationNo, pin) }

    private fun check(rawPhone: String?, registrationNo: String?, pin: String): UUID {
        // a shared mobile does not say whose PIN this is: those workers use their registration number, and get the same 401 here
        val workerId = if (!registrationNo.isNullOrBlank()) records.workerIdByRegistration(registrationNo)
        else Phone.normaliseE164(rawPhone)?.let(subjects::workersByPhone)?.singleOrNull()
        val whose = workerId?.let { pins.whose(listOf(it), pin) }
        if (whose == null) {
            if (workerId == null || !hasPin(workerId)) encoder.matches(pin, dummyHash)   // equalise timing
            throw bad()
        }
        return whose
    }

    /** Whether a check took place that costs time. */
    private fun hasPin(worker: UUID): Boolean =
        jdbc.queryForObject("SELECT count(*) FROM worker_pin WHERE worker_id = ? AND deleted_at IS NULL AND (locked_until IS NULL OR locked_until <= ?)", Int::class.java, worker, ts(clock.instant()))!! > 0

    private fun bad() = UnauthorizedException("Invalid credentials", "invalid_credentials")

    companion object {
        /** Cumulative failed attempts after which only an OTP-verified PIN reset unlocks the account. */
        const val PIN_HARD_CAP = WorkerPins.HARD_CAP
        private val WEAK = setOf("0000", "1111", "2222", "3333", "4444", "5555", "6666", "7777", "8888", "9999", "1234", "4321", "0123", "3210",
            // the ones people choose most after those
            "1212", "1122", "1313", "2000", "2580", "0852", "6969", "1010", "2345", "5678", "6789", "9876", "1004", "1947")

        fun validatePin(pin: String) {
            if (pin.length != 4 || !pin.all { it in '0'..'9' }) throw BadRequestException("PIN must be exactly 4 digits", "invalid_pin")
            if (pin in WEAK) throw BadRequestException("PIN is too easy to guess", "weak_pin")
        }
    }
}
