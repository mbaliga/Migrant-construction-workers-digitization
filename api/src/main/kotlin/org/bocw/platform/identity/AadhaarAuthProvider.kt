package org.bocw.platform.identity

import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Request to start Aadhaar face authentication through the NGO's licensed AUA/KUA partner (we act as their Sub-AUA).
 *
 * PRECONDITION (caller's duty, not the provider's): a valid, non-withdrawn `consent` row for this worker with purpose
 * covering Aadhaar authentication must exist BEFORE calling [AadhaarAuthProvider.requestFaceAuth]; [consentId] is that row.
 * The Aadhaar number itself is never passed around or stored: only the partner token and the last 4 digits are kept
 * (worker.aadhaar_last4 plus the encrypted reference under the separate Aadhaar key).
 */
data class FaceAuthRequest(val workerId: UUID, val consentId: UUID)

data class FaceAuthSession(val sessionId: String, val expiresAt: Instant)

/** Outcome. [token] is the partner's opaque reference (to be stored encrypted); [last4] the only Aadhaar digits we keep. */
data class AadhaarAuthResult(val success: Boolean, val token: String?, val last4: String?, val failureCode: String? = null)

interface AadhaarAuthProvider {
    fun requestFaceAuth(request: FaceAuthRequest): FaceAuthSession

    /** [faceCapture] is the capture blob from the partner's SDK on the tech's device. Never logged. */
    fun verify(sessionId: String, faceCapture: ByteArray): AadhaarAuthResult
}

/**
 * Deterministic stand-in: makes NO network calls. Sessions are remembered in memory; an empty capture or one equal to
 * `FAIL` fails, anything else succeeds with last4 derived from the worker id. TODO(production): partner integration.
 */
class MockAadhaarAuthProvider(private val clock: Clock) : AadhaarAuthProvider {
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, UUID>()

    override fun requestFaceAuth(request: FaceAuthRequest): FaceAuthSession {
        val id = "mock-session-${UUID.randomUUID()}"
        sessions[id] = request.workerId
        return FaceAuthSession(id, clock.instant().plusSeconds(300))
    }

    override fun verify(sessionId: String, faceCapture: ByteArray): AadhaarAuthResult {
        val worker = sessions.remove(sessionId) ?: return AadhaarAuthResult(false, null, null, "unknown_session")
        if (faceCapture.isEmpty() || String(faceCapture) == "FAIL") return AadhaarAuthResult(false, null, null, "face_mismatch")
        val last4 = "%04d".format(Math.floorMod(worker.hashCode(), 10_000))
        return AadhaarAuthResult(true, "mock-token-${UUID.randomUUID()}", last4)
    }
}

@Configuration
class AadhaarConfig {
    @Bean
    @ConditionalOnMissingBean(AadhaarAuthProvider::class)
    fun aadhaarAuthProvider(clock: Clock): AadhaarAuthProvider = MockAadhaarAuthProvider(clock)
}
