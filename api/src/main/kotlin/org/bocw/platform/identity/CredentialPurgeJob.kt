package org.bocw.platform.identity

import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Rows deleted (or closed, for emulation sessions) by one purge run. */
data class PurgeResult(
    val otpChallenges: Int = 0,
    val loginChallenges: Int = 0,
    val refreshTokens: Int = 0,
    val enrollmentCodes: Int = 0,
    val invites: Int = 0,
    val emulationSessionsClosed: Int = 0,
    val oidcNonces: Int = 0,
    val oidcTokens: Int = 0,
    val signInCodes: Int = 0,
    val signInTries: Int = 0,
    val skipped: Boolean = false,
)

/**
 * Nightly housekeeping of short-lived credentials (cron `bocw.identity.purge-cron`, India time): expired OTP challenges, device
 * login challenges, refresh tokens, enrolment codes and never-accepted invites are DELETED once they are older than
 * `bocw.identity.purge-grace-hours` past expiry (or past use/revocation); expired emulation sessions are closed (kept as history).
 * One node runs it at a time (transaction-scoped advisory lock). Refresh tokens are kept until their own expiry, so reuse of a
 * rotated token is still detected for as long as the token could be valid.
 */
@Component
class CredentialPurgeJob(
    private val jdbc: JdbcTemplate,
    private val rls: RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
    props: AppProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val grace = Duration.ofHours(props.identity.purgeGraceHours.coerceAtLeast(0))

    @Scheduled(cron = "\${bocw.identity.purge-cron:0 15 3 * * *}", zone = "Asia/Kolkata")
    fun nightly() {
        try {
            purge()
        } catch (e: Exception) {
            log.warn("credential purge failed type={}", e.javaClass.simpleName)
        }
    }

    fun purge(): PurgeResult {
        val now = clock.instant()
        val cutoff = Timestamp.from(now.minus(grace))
        val result = rls.run(RlsContext.system()) {
            val locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean::class.java, LOCK_KEY)!!
            if (!locked) return@run PurgeResult(skipped = true)
            PurgeResult(
                otpChallenges = jdbc.update("DELETE FROM otp_challenge WHERE expires_at < ?", cutoff),
                loginChallenges = jdbc.update("DELETE FROM device_login_challenge WHERE expires_at < ?", cutoff),
                refreshTokens = jdbc.update("DELETE FROM refresh_token WHERE expires_at < ?", cutoff),
                invites = jdbc.update("DELETE FROM tech_invite WHERE accepted_at IS NULL AND expires_at < ?", cutoff),
                enrollmentCodes = jdbc.update(
                    "DELETE FROM tech_enrollment_code WHERE expires_at < ? OR used_at < ? OR revoked_at < ?", cutoff, cutoff, cutoff,
                ),
                signInCodes = jdbc.update("DELETE FROM worker_signin_code WHERE expires_at < ?", cutoff) + jdbc.update("DELETE FROM worker_choice WHERE expires_at < ?", cutoff) +
                    jdbc.update("DELETE FROM staff_ticket WHERE expires_at < ?", cutoff),
                signInTries = jdbc.update("DELETE FROM signin_try WHERE at < ?", Timestamp.from(now.minus(Duration.ofDays(1)).minus(grace))),
                oidcNonces = jdbc.update("DELETE FROM oidc_login_nonce WHERE expires_at < ?", Timestamp.from(now)),
                oidcTokens = jdbc.update("DELETE FROM oidc_token_seen WHERE expires_at < ?", Timestamp.from(now)),
                emulationSessionsClosed = jdbc.update(
                    "UPDATE emulation_session SET ended_at = expires_at, ended_reason = 'expired', version = version + 1 WHERE ended_at IS NULL AND expires_at <= ?",
                    Timestamp.from(now),
                ),
            )
        }
        if (!result.skipped) {
            audit.recordAs(
                AuditActor.SYSTEM, "credentials.purged", "identity", null,
                detail = mapOf(
                    "otp_challenges" to result.otpChallenges.toString(), "login_challenges" to result.loginChallenges.toString(),
                    "refresh_tokens" to result.refreshTokens.toString(), "enrollment_codes" to result.enrollmentCodes.toString(),
                    "invites" to result.invites.toString(), "emulation_sessions_closed" to result.emulationSessionsClosed.toString(),
                    "oidc_nonces" to result.oidcNonces.toString(), "oidc_tokens" to result.oidcTokens.toString(),
                    "sign_in_codes" to result.signInCodes.toString(),
                ),
            )
        }
        return result
    }

    companion object {
        const val LOCK_KEY = 7_450_070L
    }
}
