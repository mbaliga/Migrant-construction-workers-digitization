package org.bocw.platform.identity

import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.TooManyRequestsException
import org.bocw.platform.common.UnauthorizedException
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.records.Registration
import org.bocw.shared.id.Uuid7
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

/**
 * Sign-in for workers whose mobile is not theirs alone, or who have none (V85).
 *
 *  * Several workers on one mobile: a right code only proves that the caller holds the phone. The server then hands out a ticket and asks for
 *    the last digits of the worker's own registration or receipt number, or for their PIN. It never says who else uses the number, or how many there are.
 *  * No usable mobile: a member of staff, with the worker in front of them, makes a one-time code. The worker types it once, sets a PIN, and
 *    from then on signs in with registration number and PIN.
 */
@Service
class WorkerRecordSignIn(
    private val jdbc: JdbcTemplate,
    private val rls: RlsTransactions,
    private val blind: BlindIndex,
    private val columns: EncryptedColumns,
    private val pins: WorkerPins,
    private val clock: Clock,
) {
    private val random = SecureRandom()

    // ------------------------------------------------------------------ one mobile, several workers

    /** 409 `worker_choice_needed` with the ticket: the code was right, the record is still to be named. */
    fun choiceNeeded(e164: String): ConflictException {
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        jdbc.update(
            "INSERT INTO worker_choice (ticket_hash, phone_bidx, expires_at) VALUES (?, ?, ?)",
            sha256(raw.toByteArray()), blind.phone(e164), ts(clock.instant().plus(CHOICE_TTL)),
        )
        return ConflictException(
            "Several workers use this number: ask for the last digits of the registration or receipt number", "worker_choice_needed",
            mapOf("choice_ticket" to raw, "expires_in" to CHOICE_TTL.seconds),
        )
    }

    /**
     * The worker on the ticket's mobile whose registration or receipt number ends in [typed], or whose [pin] it is: somebody who has just been
     * enrolled has no number yet, but made a PIN with the code from staff. Five tries for each ticket, and a ticket takes a right code by SMS.
     */
    fun choose(ticket: String, typed: String, pin: String? = null): UUID {
        val hash = sha256(ticket.toByteArray())
        val bidx = jdbc.query(
            "UPDATE worker_choice SET attempts = attempts + 1 WHERE ticket_hash = ? AND attempts < ? AND expires_at > ? RETURNING phone_bidx",
            { rs, _ -> rs.getBytes(1) }, hash, CHOICE_ATTEMPTS, ts(clock.instant()),
        ).firstOrNull() ?: throw UnauthorizedException("This sign-in has run out; ask for a new code", "invalid_choice_ticket")
        // a new code by SMS gives a new ticket, but not more tries: they count for the mobile over a whole day
        val today = jdbc.queryForObject("SELECT coalesce(sum(attempts), 0) FROM worker_choice WHERE phone_bidx = ? AND expires_at > ?", Int::class.java, bidx, ts(clock.instant().plus(CHOICE_TTL).minus(Duration.ofDays(1))))!!
        if (today > CHOICES_A_DAY) throw TooManyRequestsException("Too many tries on this number today; a code from staff still works", "too_many_tries")
        val digits = typed.filter { it in '0'..'9' }
        if (digits.length < 4 && pin == null) throw wrongDigits()
        class Candidate(val id: UUID, val name: ByteArray?, val approved: Boolean)
        val fits = rls.run(RlsContext.system()) {
            jdbc.query(
                """SELECT w.id, w.name_bidx, r.id, r.registration_no_enc, r.receipt_no_enc, coalesce(r.card_status = 'approved', false),
                          (SELECT string_agg(concat_ws(' ', e.registration_no, e.application_no), ' ') FROM enrollment e WHERE e.worker_id = w.id AND e.deleted_at IS NULL)
                     FROM worker w LEFT JOIN camp_record r ON r.worker_id = w.id AND r.deleted_at IS NULL
                    WHERE w.phone_bidx = ? AND w.deleted_at IS NULL AND w.status <> 'deceased' ORDER BY w.id""",
                { rs, _ ->
                    val id = rs.getObject(1, UUID::class.java)
                    val rc = rs.getObject(3, UUID::class.java)?.let { columns.forRow("camp_record", it, id) }
                    val numbers = listOfNotNull(rc?.dec("registration_no_enc", rs.getBytes(4)), rc?.dec("receipt_no_enc", rs.getBytes(5))) + rs.getString(7).orEmpty().split(' ')
                    Candidate(id, rs.getBytes(2), rs.getBoolean(6)) to numbers.map { n -> n.filter { it in '0'..'9' } }
                }, bidx,
            )
        }.let { all ->
            if (pin == null) all.filter { (_, numbers) -> numbers.any { it.length >= 4 && it.endsWith(digits) } }.map { it.first }
            else pins.whose(all.map { it.first.id }.take(MOST_ON_ONE_MOBILE), pin).let { who -> all.map { it.first }.filter { it.id == who } }      // a wrong one counts like on the PIN screen
        }
        // the same person listed twice: either line is theirs, the approved one tells them more
        val same = fits.isNotEmpty() && fits.all { BlindIndex.equal(it.name, fits[0].name) }
        val chosen = when {
            fits.size == 1 -> fits[0]
            same -> fits.sortedWith(compareBy({ !it.approved }, { it.id })).first()
            fits.size > 1 -> throw ConflictException("More than one number ends like that: type the whole number", "more_digits_needed")
            else -> throw wrongDigits()
        }
        // the ticket is used up; its wrong tries stay counted
        jdbc.update("UPDATE worker_choice SET expires_at = least(expires_at, ?), attempts = attempts - 1 WHERE ticket_hash = ?", ts(clock.instant()), hash)
        return chosen.id
    }

    private fun wrongDigits() = UnauthorizedException("No record on this number ends in those digits", "wrong_digits")

    // ------------------------------------------------------------------ registration number (with a PIN)

    /** From the NGO's list or from an enrolment. Nobody when two workers have the same number: then one of the two was typed wrong, and guessing would open a stranger's record. */
    fun workerIdByRegistration(raw: String): UUID? = workersByRegistration(raw).singleOrNull()

    fun workersByRegistration(raw: String): List<UUID> {
        val typed = Registration.signInKey(raw) ?: return emptyList()
        val listed = registrationIndex(blind, typed)
        return rls.run(RlsContext.system()) {
            jdbc.query(
                """SELECT w.id FROM worker w WHERE w.deleted_at IS NULL AND w.status <> 'deceased' AND w.id IN (
                       SELECT r.worker_id FROM camp_record r WHERE r.registration_bidx = ? AND r.deleted_at IS NULL
                       UNION SELECT e.worker_id FROM enrollment e WHERE e.registration_key = ? AND e.deleted_at IS NULL AND e.status <> 'rejected')""",
                { rs, _ -> rs.getObject(1, UUID::class.java) }, listed, typed,
            )
        }
    }

    /**
     * The number that staff read off the card, also on the worker's line from the NGO's list: sign-in looks there too, and the next import leaves
     * it alone. In the caller's transaction, and as the caller again afterwards. False for somebody who is not on the list.
     */
    fun writeOnList(workerId: UUID, number: String): Boolean {
        val line = jdbc.query("SELECT id FROM camp_record WHERE worker_id = ? AND deleted_at IS NULL FOR UPDATE", { rs, _ -> rs.getObject(1, UUID::class.java) }, workerId).firstOrNull() ?: return false
        val index = Registration.signInKey(number)?.let { registrationIndex(blind, it) } ?: return false
        rls.run(RlsContext.system()) {
            // a hidden record gives the number up, like its mobile; when it is brought back, somebody has to look at it
            jdbc.update(
                """UPDATE camp_record r SET registration_bidx = NULL, needs_check = array_append(array_remove(r.needs_check, 'registration_clash'), 'registration_clash'), version = r.version + 1
                     FROM worker w WHERE w.id = r.worker_id AND w.deleted_at IS NOT NULL AND r.registration_bidx = ? AND r.worker_id <> ?""", index, workerId,
            )
            // somebody who has died keeps theirs: the family's claim is on it
            if (jdbc.queryForObject("SELECT count(*) FROM camp_record WHERE registration_bidx = ? AND worker_id <> ? AND deleted_at IS NULL", Int::class.java, index, workerId)!! > 0) {
                throw ConflictException("Somebody else has this card number", "registration_no_in_use")
            }
        }
        rls.runAsCurrent {
            jdbc.update(
                """UPDATE camp_record SET registration_no_enc = ?, registration_bidx = ?, number_by_staff = true, version = version + 1,
                          needs_check = array_remove(array_remove(needs_check, 'registration_clash'), 'registration_odd') WHERE id = ?""",
                columns.forRow("camp_record", line, workerId).enc("registration_no_enc", number), index, line,
            )
        }
        return true
    }

    // ------------------------------------------------------------------ a one-time code handed over by staff

    class IssuedCode(val display: String, val expiresAt: Instant)

    /** In the caller's transaction, so row security decides whether this member of staff may see the worker at all. */
    fun issueCode(staff: UUID, workerId: UUID): IssuedCode {
        val visible = jdbc.queryForObject("SELECT count(*) FROM worker WHERE id = ? AND deleted_at IS NULL AND status <> 'deceased'", Int::class.java, workerId)!!
        if (visible == 0) throw NotFoundException("Worker not found", "worker_not_found")
        val raw = (1..10).map { TechDeviceService.CODE_ALPHABET[random.nextInt(TechDeviceService.CODE_ALPHABET.length)] }.joinToString("")
        val now = clock.instant()
        val expires = now.plus(CODE_TTL)
        jdbc.update("UPDATE worker_signin_code SET revoked_at = ? WHERE worker_id = ? AND used_at IS NULL AND revoked_at IS NULL", ts(now), workerId)
        jdbc.update(
            "INSERT INTO worker_signin_code (id, worker_id, code_hash, expires_at, created_by) VALUES (?, ?, ?, ?, ?)",
            UUID.fromString(Uuid7.generate()), workerId, codeHash(raw), ts(expires), staff,
        )
        return IssuedCode(raw.chunked(5).joinToString("-"), expires)
    }

    /**
     * Single use. The code names the worker by itself: ten letters and digits from an alphabet of 31, stored as a keyed hash.
     * [attempt]: a secret of the screen that sends it. On a weak network the answer can get lost after the code was used, and the worker has no other one.
     */
    fun redeem(typed: String, attempt: String? = null): UUID {
        val now = ts(clock.instant())
        val code = typed.uppercase().filter { it.isLetterOrDigit() }
        val screen = attempt?.let { blind.hash("worker_signin_screen", it) }
        return rls.run(RlsContext.system()) {
            jdbc.query(
                """UPDATE worker_signin_code SET used_at = coalesce(used_at, ?), used_by_hash = ? WHERE code_hash = ? AND revoked_at IS NULL AND expires_at > ?
                      AND (used_at IS NULL OR (used_by_hash = ? AND used_at > ?)) RETURNING worker_id""",
                { rs, _ -> rs.getObject(1, UUID::class.java) }, now, screen, codeHash(code), now, screen, ts(clock.instant().minus(SAME_SCREEN)),
            ).firstOrNull()
        } ?: throw UnauthorizedException("Invalid or expired code", "invalid_code")
    }

    private fun codeHash(raw: String) = blind.hash("worker_signin", raw)

    companion object {
        val CHOICE_TTL: Duration = Duration.ofMinutes(10)
        const val CHOICE_ATTEMPTS = 5
        /** Wrong tries on one mobile in 24 hours, over all its tickets. */
        const val CHOICES_A_DAY = 15
        /** How many people's PINs one try is compared with; checking a PIN is slow on purpose. */
        private const val MOST_ON_ONE_MOBILE = 10
        val CODE_TTL: Duration = Duration.ofHours(24)
        val SAME_SCREEN: Duration = Duration.ofMinutes(10)

        /** The importer and the sign-in must index a registration number the same way. */
        fun registrationIndex(blind: BlindIndex, key: String): ByteArray = blind.hash("registration", key)
    }
}
