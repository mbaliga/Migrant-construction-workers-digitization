package org.bocw.platform.identity

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.common.UnauthorizedException
import org.bocw.shared.id.Uuid7
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Token pair. Send `access_token` as `Authorization: Bearer ...`; exchange `refresh_token` at /v1/auth/refresh (rotated; the one before works again only while the new one was never used, so that a lost answer signs nobody out).")
data class AuthTokens(
    val accessToken: String,
    val expiresIn: Long,
    val refreshToken: String,
    val tokenType: String = "Bearer",
    val role: String,
    @field:Schema(description = "Whose sign-in this is: the id of the worker, or of the member of staff") val subject: java.util.UUID,
)

/** Access tokens (JWT) + opaque refresh tokens stored hashed, rotated on use, revoked per family/device/subject. */
@Service
class TokenService(
    private val jwt: JwtService,
    private val jdbc: JdbcTemplate,
    private val subjects: SubjectLookup,
    private val clock: Clock,
    private val rls: org.bocw.platform.common.RlsTransactions,
    props: AppProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val cfg = props.identity
    private val accessTtl = Duration.ofMinutes(props.jwt.accessTtlMinutes)
    private val random = SecureRandom()

    private fun kindOf(role: Role) = when (role) {
        Role.WORKER -> "worker"
        Role.FIELD_TECH -> "field_tech"
        else -> "admin"
    }

    private fun refreshTtl(role: Role): Duration = when (role) {
        Role.WORKER -> Duration.ofDays(cfg.workerRefreshTtlDays)
        Role.FIELD_TECH -> Duration.ofDays(cfg.techRefreshTtlDays)
        else -> Duration.ofHours(cfg.adminRefreshTtlHours)
    }

    /** New login: starts a new refresh-token family. */
    fun issueNewSession(p: AuthenticatedPrincipal): AuthTokens = issue(p, UUID.randomUUID(), null)

    private fun issue(p: AuthenticatedPrincipal, familyId: UUID, replacesId: UUID?): AuthTokens {
        val access = jwt.issue(p)
        val raw = ByteArray(32).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        val now = clock.instant()
        val id = UUID.fromString(Uuid7.generate())
        jdbc.update(
            """INSERT INTO refresh_token (id, family_id, subject_kind, subject_id, device_id, token_hash, issued_at, expires_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
            id, familyId, kindOf(p.role), p.subject, p.deviceId, sha256(token.toByteArray()), ts(now), ts(now.plus(refreshTtl(p.role))),
        )
        if (replacesId != null) jdbc.update("UPDATE refresh_token SET replaced_by = ? WHERE id = ?", id, replacesId)
        return AuthTokens(access.token, Duration.between(now, access.expiresAt).seconds, token, role = p.role.wire, subject = p.subject)
    }

    private class Stored(val id: UUID, val family: UUID, val kind: String, val subject: UUID, val device: UUID?, val expiresAt: java.time.Instant, val used: Boolean, val revoked: Boolean, val next: UUID?)

    /**
     * Rotates [refreshToken]. On a weak network the answer can get lost after the token was used: the phone then sends the same one again. As long as the
     * token that took its place was never used, it is replaced once more and the unused one stops working. Everything else that comes back a second time
     * is treated as theft, and the whole family is revoked: a stolen copy is found out as soon as both the thief and the phone have asked.
     */
    fun refresh(refreshToken: String): AuthTokens {
        val hash = sha256(refreshToken.toByteArray())
        val row = jdbc.query(
            "SELECT id, family_id, subject_kind, subject_id, device_id, expires_at, used_at IS NOT NULL, revoked_at IS NOT NULL, replaced_by FROM refresh_token WHERE token_hash = ?",
            { rs, _ ->
                Stored(
                    rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getObject(4, UUID::class.java),
                    rs.getObject(5, UUID::class.java), rs.getTimestamp(6).toInstant(), rs.getBoolean(7), rs.getBoolean(8), rs.getObject(9, UUID::class.java),
                )
            }, hash,
        ).firstOrNull() ?: throw invalid()
        if (row.revoked) throw invalid()
        // the update that takes the unused successor out is also the lock: of two askers only one gets on
        val again = row.used && row.next != null && clock.instant().isBefore(row.expiresAt) &&
            jdbc.update("UPDATE refresh_token SET used_at = ? WHERE id = ? AND used_at IS NULL AND revoked_at IS NULL", ts(clock.instant()), row.next) == 1
        if (row.used && !again) {
            revokeFamily(row.family, "reuse_detected")
            log.warn("refresh token reuse detected, family revoked kind={}", row.kind)
            throw invalid()
        }
        if (!clock.instant().isBefore(row.expiresAt)) throw invalid()
        val principal = subjects.load(row.kind, row.subject, row.device)
        if (principal == null) {
            revokeFamily(row.family, "subject_inactive")
            throw invalid()
        }
        // single-use: only one concurrent caller wins the rotation
        val won = if (again) 1 else jdbc.update("UPDATE refresh_token SET used_at = ? WHERE id = ? AND used_at IS NULL AND revoked_at IS NULL", ts(clock.instant()), row.id)
        if (won != 1) {
            revokeFamily(row.family, "reuse_detected")
            throw invalid()
        }
        return issue(principal, row.family, row.id)
    }

    /** Logout: revokes the session (family) the token belongs to. Unknown tokens are ignored. */
    fun logout(refreshToken: String) {
        jdbc.query("SELECT family_id FROM refresh_token WHERE token_hash = ?", { rs, _ -> rs.getObject(1, UUID::class.java) }, sha256(refreshToken.toByteArray()))
            .firstOrNull()?.let {
                revokeFamily(it, "logout")
                // a browser throws its key away when somebody signs out: nobody needs this device any more
                rls.run(org.bocw.platform.common.RlsContext.system()) {
                    jdbc.update("UPDATE device SET revoked_at = ? WHERE revoked_at IS NULL AND model LIKE '% (web)' AND id IN (SELECT device_id FROM refresh_token WHERE family_id = ?)", ts(clock.instant()), it)
                }
            }
    }

    fun revokeFamily(family: UUID, reason: String) {
        jdbc.update("UPDATE refresh_token SET revoked_at = ?, revoked_reason = ? WHERE family_id = ? AND revoked_at IS NULL", ts(clock.instant()), reason, family)
    }

    fun revokeForDevice(deviceId: UUID, reason: String): Int =
        jdbc.update("UPDATE refresh_token SET revoked_at = ?, revoked_reason = ? WHERE device_id = ? AND revoked_at IS NULL", ts(clock.instant()), reason, deviceId)

    /** Every session of this person but the one [keep] belongs to. Nothing when [keep] is not theirs. */
    fun revokeOthers(kind: String, subjectId: UUID, keep: String, reason: String): Int = jdbc.update(
        """UPDATE refresh_token SET revoked_at = ?, revoked_reason = ? WHERE subject_kind = ? AND subject_id = ? AND revoked_at IS NULL
              AND family_id <> (SELECT k.family_id FROM refresh_token k WHERE k.token_hash = ? AND k.subject_id = ?)""",
        ts(clock.instant()), reason, kind, subjectId, sha256(keep.toByteArray()), subjectId,
    )

    fun revokeForSubject(kind: String, subjectId: UUID, reason: String): Int =
        jdbc.update("UPDATE refresh_token SET revoked_at = ?, revoked_reason = ? WHERE subject_kind = ? AND subject_id = ? AND revoked_at IS NULL", ts(clock.instant()), reason, kind, subjectId)

    private fun invalid() = UnauthorizedException("Invalid or expired refresh token", "invalid_refresh_token")
}
