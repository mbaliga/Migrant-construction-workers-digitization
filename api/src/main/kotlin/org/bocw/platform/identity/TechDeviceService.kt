package org.bocw.platform.identity

import java.security.MessageDigest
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
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Role
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.UnauthorizedException
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.fieldops.identity.DevicePublicKeys
import org.bocw.platform.fieldops.identity.DeviceSignatureVerifier
import org.bocw.platform.fieldops.identity.InvalidDevicePublicKeyException
import org.bocw.platform.fieldops.identity.TechLoginChallenge
import org.bocw.shared.id.Uuid7
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.PlatformTransactionManager

/**
 * Field-tech device enrolment (one-time admin-issued code), device revocation and challenge-signature login.
 * field_tech, device and tech_enrollment_code are behind RLS: unauthenticated steps (enrol, challenge, login) run under the
 * `system` context, admin steps inside a transaction that carries the admin's own region scope.
 */
@Service
class TechDeviceService(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
    private val rls: RlsTransactions,
    private val blind: BlindIndex,
    private val verifier: DeviceSignatureVerifier,
    private val subjects: SubjectLookup,
    private val tokens: TokenService,
    private val audit: AuditService,
    private val clock: Clock,
    props: AppProperties,
) {
    private val cfg = props.identity
    private val random = SecureRandom()
    private val tx = TransactionTemplate(txManager)

    private class TechRow(val id: UUID, val regionId: UUID?, val status: String) {
        val active get() = status == "active"
    }

    private fun techByCode(code: String): TechRow? = jdbc.query(
        "SELECT id, assigned_region_id, status FROM field_tech WHERE employee_code = ? AND deleted_at IS NULL",
        { rs, _ -> TechRow(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3)) }, code,
    ).firstOrNull()

    private fun techById(id: UUID): TechRow? = jdbc.query(
        "SELECT id, assigned_region_id, status FROM field_tech WHERE id = ? AND deleted_at IS NULL",
        { rs, _ -> TechRow(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3)) }, id,
    ).firstOrNull()

    private fun <T> asSystem(block: () -> T): T = rls.run(RlsContext.system(), block)

    // ------------------------------------------------------------------ enrolment codes

    /** A freshly issued code: [raw] is shown/sent once and never stored. */
    class IssuedCode(val id: UUID, val techId: UUID, val raw: String, val expiresAt: Instant) {
        val display: String get() = raw.chunked(5).joinToString("-")
    }

    fun issueEnrollmentCode(admin: AuthenticatedPrincipal, techId: UUID): EnrollmentCodeResponse {
        val c = issueCode(admin, techId)
        audit.record("tech_enrollment_code_issued", "field_tech", c.techId)
        return EnrollmentCodeResponse(c.display, c.expiresAt, c.techId.toString())
    }

    /**
     * Issues a code for an `active` or `invited` tech visible to [admin] (404 otherwise) and revokes earlier unused codes.
     * Runs in the caller's transaction when there is one (the invite flow links the code to its invite row atomically).
     */
    fun issueCode(admin: AuthenticatedPrincipal, techId: UUID): IssuedCode {
        val raw = (1..10).map { CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)] }.joinToString("")
        val now = clock.instant()
        val expires = now.plus(Duration.ofHours(cfg.enrollmentCodeTtlHours))
        val id = UUID.fromString(Uuid7.generate())
        val tech = tx.execute {
            val tech = techById(techId)?.takeIf { it.status in ENROLLABLE }?.also { requireVisible(admin, it.regionId) } ?: throw NotFoundException()
            jdbc.update("UPDATE tech_enrollment_code SET revoked_at = ? WHERE tech_id = ? AND used_at IS NULL AND revoked_at IS NULL", ts(now), tech.id)
            jdbc.update(
                "INSERT INTO tech_enrollment_code (id, tech_id, code_hash, expires_at, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                id, tech.id, codeHash(tech.id, raw), ts(expires), admin.subject, ts(now),
            )
            tech
        }!!
        return IssuedCode(id, tech.id, raw, expires)
    }

    private fun codeHash(techId: UUID, normalised: String) = blind.hash("tech_enroll|$techId", normalised)

    private fun normaliseCode(s: String) = s.uppercase().filter { it.isLetterOrDigit() }

    // ------------------------------------------------------------------ device enrolment

    fun enroll(body: EnrollDeviceBody): EnrollDeviceResponse {
        val now = clock.instant()
        class Code(val id: UUID, val hash: ByteArray, val used: java.sql.Timestamp?)
        val (tech, code) = asSystem {
            val tech = techByCode(body.employeeCode)
            val code = tech?.takeIf { it.status in ENROLLABLE }?.let { t ->
                jdbc.query(
                    // the answer can be lost on a weak network: until somebody has signed in with it, the same code works again for ten minutes
                    """SELECT c.id, c.code_hash, c.used_at FROM tech_enrollment_code c
                       WHERE c.tech_id = ? AND c.revoked_at IS NULL AND c.expires_at > ? AND c.failed_attempts < c.max_attempts
                         AND (c.used_at IS NULL OR (c.used_at > ? AND NOT EXISTS (SELECT 1 FROM device d WHERE d.tech_id = c.tech_id AND d.enrolled_at >= c.used_at AND d.last_seen_at IS NOT NULL)))
                       ORDER BY c.created_at DESC LIMIT 1""",
                    { rs, _ -> Code(rs.getObject(1, UUID::class.java), rs.getBytes(2), rs.getTimestamp(3)) }, t.id, ts(now), ts(now.minus(AGAIN)),
                ).firstOrNull()
            }
            tech to code
        }
        val presented = blind.hash("tech_enroll|${tech?.id}", normaliseCode(body.enrollmentCode))
        if (tech == null || code == null || !MessageDigest.isEqual(code.hash, presented)) {
            if (code != null) asSystem { jdbc.update("UPDATE tech_enrollment_code SET failed_attempts = failed_attempts + 1 WHERE id = ?", code.id) }
            throw UnauthorizedException("Invalid or expired enrolment code", "invalid_enrollment_code")
        }
        val der = publicKey(body.publicKey)
        val deviceId = UUID.fromString(Uuid7.generate())
        var activated = false
        asSystem {
            val used = jdbc.update("UPDATE tech_enrollment_code SET used_at = ? WHERE id = ? AND used_at IS NOT DISTINCT FROM ?::timestamptz AND revoked_at IS NULL", ts(now), code.id, code.used)
            if (used != 1) throw UnauthorizedException("Invalid or expired enrolment code", "invalid_enrollment_code")
            // the key of the try before, whose answer never arrived, opens nothing
            code.used?.let { jdbc.update("UPDATE device SET revoked_at = ?, version = version + 1 WHERE tech_id = ? AND enrolled_at >= ? AND last_seen_at IS NULL AND revoked_at IS NULL", ts(now), tech.id, it) }
            val dup = jdbc.queryForObject("SELECT count(*) FROM device WHERE public_key = ? AND revoked_at IS NULL", Int::class.java, der)!!
            if (dup > 0) throw ConflictException("This key is already enrolled", "device_key_exists")
            jdbc.update(
                "INSERT INTO device (id, tech_id, model, android_version, public_key, enrolled_at, created_by) VALUES (?, ?, ?, ?, ?, ?, ?)",
                deviceId, tech.id, body.model, body.androidVersion, der, ts(now), tech.id,
            )
            // the first enrolment of an invited tech activates them; the invite that carried this code is accepted
            activated = jdbc.update("UPDATE field_tech SET status = 'active', version = version + 1, updated_at = ? WHERE id = ? AND status = 'invited'", ts(now), tech.id) == 1
            jdbc.update("UPDATE tech_invite SET accepted_at = ?, version = version + 1 WHERE enrollment_code_id = ? AND accepted_at IS NULL", ts(now), code.id)
        }
        val actor = AuditActor("field_tech", tech.id, Role.FIELD_TECH.wire)
        audit.recordAs(actor, "device_enrolled", "device", deviceId)
        if (activated) audit.recordAs(actor, "tech.activated", "field_tech", tech.id)
        return EnrollDeviceResponse(deviceId.toString(), tech.id.toString())
    }

    private fun publicKey(base64: String): ByteArray = try {
        DevicePublicKeys.parse(DevicePublicKeys.decodeBase64(base64)).encoded
    } catch (e: InvalidDevicePublicKeyException) {
        throw BadRequestException("Public key must be a base64 X.509 SubjectPublicKeyInfo of an ECDSA P-256 key", "invalid_public_key")
    }

    /**
     * Registers this phone (or browser) for a tech who has just signed in with number, code and PIN: the same as an enrolment code does, so
     * from the second day on the phone's own key is enough. The same key again gives the same device back.
     */
    fun registerSignedIn(techId: UUID, publicKeyBase64: String, model: String?, osVersion: String?): UUID {
        val der = publicKey(publicKeyBase64)
        val now = clock.instant()
        val deviceId = UUID.fromString(Uuid7.generate())
        class Existing(val id: UUID, val tech: UUID)
        var activated = false
        val known = asSystem {
            val e = jdbc.query("SELECT id, tech_id FROM device WHERE public_key = ? AND revoked_at IS NULL AND deleted_at IS NULL", { rs, _ -> Existing(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java)) }, der).firstOrNull()
            if (e != null && e.tech != techId) throw ConflictException("This key is already enrolled", "device_key_exists")
            if (e == null) {
                jdbc.update(
                    "INSERT INTO device (id, tech_id, model, android_version, public_key, enrolled_at, last_seen_at, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    deviceId, techId, model, osVersion, der, ts(now), ts(now), techId,
                )
            } else jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = ?", ts(now), e.id)
            activated = jdbc.update("UPDATE field_tech SET status = 'active', version = version + 1, updated_at = ? WHERE id = ? AND status = 'invited'", ts(now), techId) == 1
            e?.id
        }
        val actor = AuditActor("field_tech", techId, Role.FIELD_TECH.wire)
        if (known == null) audit.recordAs(actor, "device_enrolled", "device", deviceId, detail = mapOf("method" to "phone_pin"))
        if (activated) audit.recordAs(actor, "tech.activated", "field_tech", techId)
        return known ?: deviceId
    }

    // ------------------------------------------------------------------ revocation

    fun revokeDevice(admin: AuthenticatedPrincipal, deviceId: UUID, reason: String = "admin_revoked"): DeviceRevokedResponse {
        class D(val techId: UUID?, val regionId: UUID?)
        val now = clock.instant()
        var revokedAt = now
        var killed = 0
        tx.executeWithoutResult {
            val d = jdbc.query(
                "SELECT d.tech_id, t.assigned_region_id FROM device d LEFT JOIN field_tech t ON t.id = d.tech_id WHERE d.id = ? AND d.deleted_at IS NULL",
                { rs, _ -> D(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java)) }, deviceId,
            ).firstOrNull() ?: throw NotFoundException()
            requireVisible(admin, d.regionId)
            jdbc.update("UPDATE device SET revoked_at = ?, updated_at = ?, version = version + 1 WHERE id = ? AND revoked_at IS NULL", ts(now), ts(now), deviceId)
            revokedAt = jdbc.queryForObject("SELECT revoked_at FROM device WHERE id = ?", java.sql.Timestamp::class.java, deviceId)!!.toInstant()
            killed = tokens.revokeForDevice(deviceId, reason)
        }
        audit.record("device_revoked", "device", deviceId)
        return DeviceRevokedResponse(deviceId.toString(), revokedAt, killed)
    }

    // ------------------------------------------------------------------ login

    /** Unknown or inactive employee codes get an indistinguishable (unstored) challenge. */
    fun challenge(employeeCode: String): TechChallengeResponse {
        val id = UUID.fromString(Uuid7.generate())
        val nonce = ByteArray(32).also(random::nextBytes)
        val now = clock.instant()
        asSystem {
            val tech = techByCode(employeeCode)?.takeIf { it.active }
            if (tech != null) {
                jdbc.update(
                    "INSERT INTO device_login_challenge (id, tech_id, nonce, expires_at, created_at) VALUES (?, ?, ?, ?, ?)",
                    id, tech.id, nonce, ts(now.plus(Duration.ofSeconds(cfg.loginChallengeTtlSeconds))), ts(now),
                )
            }
        }
        return TechChallengeResponse(id.toString(), Base64.getEncoder().encodeToString(nonce), cfg.loginChallengeTtlSeconds)
    }

    fun login(body: TechLoginBody): AuthTokens {
        val fail = { UnauthorizedException("Invalid credentials", "invalid_credentials") }
        val challengeId = runCatching { UUID.fromString(body.challengeId) }.getOrNull() ?: throw fail()
        val deviceId = runCatching { UUID.fromString(body.deviceId) }.getOrNull() ?: throw fail()
        val tech = asSystem { techByCode(body.employeeCode) }?.takeIf { it.active } ?: throw fail()
        val now = clock.instant()
        // consume the challenge first (own transaction): it is single use whether or not the signature turns out valid
        class Ch(val nonce: ByteArray)
        val ch = asSystem {
            jdbc.query(
                "UPDATE device_login_challenge SET used_at = ? WHERE id = ? AND tech_id = ? AND used_at IS NULL AND expires_at > ? RETURNING nonce",
                { rs, _ -> Ch(rs.getBytes(1)) }, ts(now), challengeId, tech.id, ts(now),
            ).firstOrNull()
        } ?: throw fail()
        class Dev(val key: ByteArray, val revoked: Boolean)
        val dev = asSystem {
            jdbc.query(
                "SELECT public_key, revoked_at IS NOT NULL FROM device WHERE id = ? AND tech_id = ? AND deleted_at IS NULL",
                { rs, _ -> Dev(rs.getBytes(1), rs.getBoolean(2)) }, deviceId, tech.id,
            ).firstOrNull()
        } ?: throw fail()
        val message = TechLoginChallenge.signingBytes(challengeId.toString(), Base64.getEncoder().encodeToString(ch.nonce), deviceId.toString(), body.employeeCode)
        if (!verifier.verifyBase64(dev.key, message, body.signature)) throw fail()
        // only the holder of the device key learns that it was revoked
        if (dev.revoked) throw ApiException(HttpStatus.FORBIDDEN, "device_revoked", "This device has been revoked")
        val principal = subjects.load("field_tech", tech.id, deviceId) ?: throw fail()
        asSystem { jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = ?", ts(now), deviceId) }
        audit.recordAs(AuditActor.of(principal), "login", "field_tech", tech.id, detail = mapOf("method" to "device_signature"))
        return tokens.issueNewSession(principal)
    }

    /** Super/state admins act everywhere; a coordinator only on techs assigned inside their regions. Hidden as 404 otherwise. */
    private fun requireVisible(admin: AuthenticatedPrincipal, regionId: UUID?) {
        val ok = when (admin.role) {
            Role.SUPER_ADMIN -> true
            Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR -> regionId != null && regionId in admin.regionIds
            else -> false
        }
        if (!ok) throw NotFoundException()
    }

    companion object {
        /** Statuses that may receive an enrolment code / enrol a device (enrolment flips invited -> active). */
        val ENROLLABLE = setOf("active", "invited")
        val AGAIN: Duration = Duration.ofMinutes(10)

        /** No 0/O/1/I/L: codes are read aloud and typed by hand. */
        const val CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    }
}
