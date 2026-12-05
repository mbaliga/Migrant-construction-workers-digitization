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

/** Field-tech device enrolment (one-time admin-issued code), device revocation and challenge-signature login. */
@Service
class TechDeviceService(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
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

    private class TechRow(val id: UUID, val regionId: UUID?, val active: Boolean)

    private fun techByCode(code: String): TechRow? = jdbc.query(
        "SELECT id, assigned_region_id, status = 'active' FROM field_tech WHERE employee_code = ? AND deleted_at IS NULL",
        { rs, _ -> TechRow(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBoolean(3)) }, code,
    ).firstOrNull()

    private fun techById(id: UUID): TechRow? = jdbc.query(
        "SELECT id, assigned_region_id, status = 'active' FROM field_tech WHERE id = ? AND deleted_at IS NULL",
        { rs, _ -> TechRow(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBoolean(3)) }, id,
    ).firstOrNull()

    /** Super/state admins act everywhere; a coordinator only on techs assigned inside their regions. Hidden as 404 otherwise. */
    private fun requireVisible(admin: AuthenticatedPrincipal, regionId: UUID?) {
        val ok = when (admin.role) {
            Role.SUPER_ADMIN -> true
            Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR -> regionId != null && regionId in admin.regionIds
            else -> false
        }
        if (!ok) throw NotFoundException()
    }

    // ------------------------------------------------------------------ enrolment codes

    fun issueEnrollmentCode(admin: AuthenticatedPrincipal, techId: UUID): EnrollmentCodeResponse {
        val tech = techById(techId)?.takeIf { it.active }?.also { requireVisible(admin, it.regionId) } ?: throw NotFoundException()
        val chars = CODE_ALPHABET
        val raw = (1..10).map { chars[random.nextInt(chars.length)] }.joinToString("")
        val now = clock.instant()
        val expires = now.plus(Duration.ofHours(cfg.enrollmentCodeTtlHours))
        tx.executeWithoutResult {
            jdbc.update("UPDATE tech_enrollment_code SET revoked_at = ? WHERE tech_id = ? AND used_at IS NULL AND revoked_at IS NULL", ts(now), tech.id)
            jdbc.update(
                "INSERT INTO tech_enrollment_code (id, tech_id, code_hash, expires_at, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                UUID.fromString(Uuid7.generate()), tech.id, codeHash(tech.id, raw), ts(expires), admin.subject, ts(now),
            )
        }
        audit.record("tech_enrollment_code_issued", "field_tech", tech.id)
        return EnrollmentCodeResponse(raw.chunked(5).joinToString("-"), expires, tech.id.toString())
    }

    private fun codeHash(techId: UUID, normalised: String) = blind.hash("tech_enroll|$techId", normalised)

    private fun normaliseCode(s: String) = s.uppercase().filter { it.isLetterOrDigit() }

    // ------------------------------------------------------------------ device enrolment

    fun enroll(body: EnrollDeviceBody): EnrollDeviceResponse {
        val tech = techByCode(body.employeeCode)
        val now = clock.instant()
        class Code(val id: UUID, val hash: ByteArray)
        val code = tech?.takeIf { it.active }?.let { t ->
            jdbc.query(
                """SELECT id, code_hash FROM tech_enrollment_code
                   WHERE tech_id = ? AND used_at IS NULL AND revoked_at IS NULL AND expires_at > ? AND failed_attempts < max_attempts
                   ORDER BY created_at DESC LIMIT 1""",
                { rs, _ -> Code(rs.getObject(1, UUID::class.java), rs.getBytes(2)) }, t.id, ts(now),
            ).firstOrNull()
        }
        val presented = blind.hash("tech_enroll|${tech?.id}", normaliseCode(body.enrollmentCode))
        if (tech == null || code == null || !MessageDigest.isEqual(code.hash, presented)) {
            if (code != null) jdbc.update("UPDATE tech_enrollment_code SET failed_attempts = failed_attempts + 1 WHERE id = ?", code.id)
            throw UnauthorizedException("Invalid or expired enrolment code", "invalid_enrollment_code")
        }
        val der = try {
            DevicePublicKeys.parse(DevicePublicKeys.decodeBase64(body.publicKey)).encoded
        } catch (e: InvalidDevicePublicKeyException) {
            throw BadRequestException("Public key must be a base64 X.509 SubjectPublicKeyInfo of an ECDSA P-256 key", "invalid_public_key")
        }
        val deviceId = UUID.fromString(Uuid7.generate())
        tx.executeWithoutResult {
            val dup = jdbc.queryForObject("SELECT count(*) FROM device WHERE public_key = ? AND revoked_at IS NULL", Int::class.java, der)!!
            if (dup > 0) throw ConflictException("This key is already enrolled", "device_key_exists")
            val used = jdbc.update("UPDATE tech_enrollment_code SET used_at = ? WHERE id = ? AND used_at IS NULL AND revoked_at IS NULL", ts(now), code.id)
            if (used != 1) throw UnauthorizedException("Invalid or expired enrolment code", "invalid_enrollment_code")
            jdbc.update(
                "INSERT INTO device (id, tech_id, model, android_version, public_key, enrolled_at, created_by) VALUES (?, ?, ?, ?, ?, ?, ?)",
                deviceId, tech.id, body.model, body.androidVersion, der, ts(now), tech.id,
            )
        }
        audit.recordAs(AuditActor("field_tech", tech.id, Role.FIELD_TECH.wire), "device_enrolled", "device", deviceId)
        return EnrollDeviceResponse(deviceId.toString(), tech.id.toString())
    }

    // ------------------------------------------------------------------ revocation

    fun revokeDevice(admin: AuthenticatedPrincipal, deviceId: UUID, reason: String = "admin_revoked"): DeviceRevokedResponse {
        class D(val techId: UUID?, val regionId: UUID?)
        val d = jdbc.query(
            "SELECT d.tech_id, t.assigned_region_id FROM device d LEFT JOIN field_tech t ON t.id = d.tech_id WHERE d.id = ? AND d.deleted_at IS NULL",
            { rs, _ -> D(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java)) }, deviceId,
        ).firstOrNull() ?: throw NotFoundException()
        requireVisible(admin, d.regionId)
        val now = clock.instant()
        var revokedAt = now
        var killed = 0
        tx.executeWithoutResult {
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
        val tech = techByCode(employeeCode)?.takeIf { it.active }
        val id = UUID.fromString(Uuid7.generate())
        val nonce = ByteArray(32).also(random::nextBytes)
        val now = clock.instant()
        if (tech != null) {
            jdbc.update(
                "INSERT INTO device_login_challenge (id, tech_id, nonce, expires_at, created_at) VALUES (?, ?, ?, ?, ?)",
                id, tech.id, nonce, ts(now.plus(Duration.ofSeconds(cfg.loginChallengeTtlSeconds))), ts(now),
            )
        }
        return TechChallengeResponse(id.toString(), Base64.getEncoder().encodeToString(nonce), cfg.loginChallengeTtlSeconds)
    }

    fun login(body: TechLoginBody): AuthTokens {
        val fail = { UnauthorizedException("Invalid credentials", "invalid_credentials") }
        val challengeId = runCatching { UUID.fromString(body.challengeId) }.getOrNull() ?: throw fail()
        val deviceId = runCatching { UUID.fromString(body.deviceId) }.getOrNull() ?: throw fail()
        val tech = techByCode(body.employeeCode)?.takeIf { it.active } ?: throw fail()
        val now = clock.instant()
        // consume the challenge first: it is single use whether or not the signature turns out valid
        class Ch(val nonce: ByteArray)
        val ch = jdbc.query(
            "UPDATE device_login_challenge SET used_at = ? WHERE id = ? AND tech_id = ? AND used_at IS NULL AND expires_at > ? RETURNING nonce",
            { rs, _ -> Ch(rs.getBytes(1)) }, ts(now), challengeId, tech.id, ts(now),
        ).firstOrNull() ?: throw fail()
        class Dev(val key: ByteArray, val revoked: Boolean)
        val dev = jdbc.query(
            "SELECT public_key, revoked_at IS NOT NULL FROM device WHERE id = ? AND tech_id = ? AND deleted_at IS NULL",
            { rs, _ -> Dev(rs.getBytes(1), rs.getBoolean(2)) }, deviceId, tech.id,
        ).firstOrNull() ?: throw fail()
        val message = TechLoginChallenge.signingBytes(challengeId.toString(), Base64.getEncoder().encodeToString(ch.nonce), deviceId.toString(), body.employeeCode)
        if (!verifier.verifyBase64(dev.key, message, body.signature)) throw fail()
        // only the holder of the device key learns that it was revoked
        if (dev.revoked) throw ApiException(HttpStatus.FORBIDDEN, "device_revoked", "This device has been revoked")
        val principal = subjects.load("field_tech", tech.id, deviceId) ?: throw fail()
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = ?", ts(now), deviceId)
        audit.recordAs(AuditActor.of(principal), "login", "field_tech", tech.id, detail = mapOf("method" to "device_signature"))
        return tokens.issueNewSession(principal)
    }

    companion object {
        /** No 0/O/1/I/L: codes are read aloud and typed by hand. */
        const val CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    }
}
