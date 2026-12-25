package org.bocw.platform.identity

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.bocw.platform.common.AppProperties
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component

/**
 * The one place where a typed PIN is compared with a worker's. Every wrong one counts, whichever screen it was typed on: after
 * [AppProperties.Identity.pinMaxFailures] in a row the PIN pauses with doubling backoff (1, 2, 4 ... 60 minutes), and after [HARD_CAP] it stays
 * paused until the worker makes a new one.
 */
@Component
class WorkerPins(private val jdbc: JdbcTemplate, private val encoder: PasswordEncoder, private val clock: Clock, props: AppProperties) {
    private val maxFailures = props.identity.pinMaxFailures

    private class Try(val worker: UUID, val hash: String, val failed: Int)

    /**
     * Whose PIN it is, of [workers]; null when it is nobody's, or more than one's. For several people on one mobile a right PIN of one of them
     * leaves the others' counts as they were, and a wrong one counts for all of them.
     */
    fun whose(workers: List<UUID>, pin: String): UUID? {
        val now = clock.instant()
        val tries = workers.mapNotNull { reserve(it, now) }
        val right = tries.filter { encoder.matches(pin, it.hash) }
        if (right.isEmpty()) {
            // locked until the PIN is made anew (setPin clears the lock)
            tries.filter { it.failed >= HARD_CAP }.forEach { jdbc.update("UPDATE worker_pin SET locked_until = ? WHERE worker_id = ?", ts(now.plus(Duration.ofDays(36500))), it.worker) }
            return null
        }
        val one = right.singleOrNull()
        for (t in tries) {
            // back to zero only when no other guess ran at the same moment, so that a burst of guesses cannot be cleared by one right PIN
            if (t === one) jdbc.update("UPDATE worker_pin SET failed_attempts = 0, locked_until = NULL WHERE worker_id = ? AND failed_attempts = ?", t.worker, t.failed)
            else jdbc.update(
                "UPDATE worker_pin SET locked_until = CASE WHEN failed_attempts = ? THEN NULL ELSE locked_until END, failed_attempts = failed_attempts - 1 WHERE worker_id = ? AND failed_attempts > 0",
                t.failed, t.worker,
            )
        }
        return one?.worker
    }

    /** Counts the try before it is checked and gives the hash only when the PIN is not paused: guesses at the same moment cannot all slip through. */
    private fun reserve(worker: UUID, now: Instant): Try? = jdbc.query(
        """UPDATE worker_pin SET failed_attempts = failed_attempts + 1, updated_at = ?,
               locked_until = CASE
                   WHEN failed_attempts + 1 >= ? THEN ?::timestamptz + make_interval(mins => LEAST(60, 1 << LEAST(failed_attempts + 1 - ?, 6)))
                   ELSE locked_until END
           WHERE worker_id = ? AND deleted_at IS NULL AND (locked_until IS NULL OR locked_until <= ?)
           RETURNING pin_hash, failed_attempts""",
        { rs, _ -> Try(worker, rs.getString(1), rs.getInt(2)) }, ts(now), maxFailures, ts(now), maxFailures, worker, ts(now),
    ).firstOrNull()

    companion object {
        /** Wrong tries in all after which only a new PIN opens the account. */
        const val HARD_CAP = 30
    }
}
