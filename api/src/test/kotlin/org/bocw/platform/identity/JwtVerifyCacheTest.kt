package org.bocw.platform.identity

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The verification cache must never outlive the token's own expiry and must never turn a bad token into a good one. */
class JwtVerifyCacheTest {
    private class MutableClock(var now: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = now
    }

    private val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    private val svc = JwtService(JwtKeys.load(null, allowEphemeral = true), "iss", Duration.ofMinutes(15), clock, skew = Duration.ofSeconds(5))
    private val p = AuthenticatedPrincipal(UUID.randomUUID(), Role.WORKER, emptyList(), setOf("view_pii"))

    @Test
    fun `a cached token still expires on time`() {
        val token = svc.issue(p).token
        assertEquals(p, svc.verify(token))
        clock.now = clock.now.plus(Duration.ofMinutes(10))
        assertEquals(p, svc.verify(token))                       // served from the cache, still inside the 15 minute lifetime
        clock.now = clock.now.plus(Duration.ofMinutes(5)).plusSeconds(6)   // 15 min + skew + 1 s after issue
        assertThrows<InvalidTokenException> { svc.verify(token) }
    }

    @Test
    fun `a tampered token never hits the cache`() {
        val token = svc.issue(p).token
        svc.verify(token)
        val tampered = token.dropLast(3) + (if (token.endsWith("AAA")) "BBB" else "AAA")
        assertThrows<InvalidTokenException> { svc.verify(tampered) }
    }
}
