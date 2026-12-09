package org.bocw.platform.identity

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Impersonator
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.TtlCache

class InvalidTokenException(message: String) : RuntimeException(message)

data class IssuedAccessToken(val token: String, val expiresAt: Instant)

/**
 * Issues and verifies our ES256 access tokens. Claims: sub, role, region_ids, perms, device_id (+ iss, iat, exp, jti); emulation tokens
 * add act {sub, role}, emu_sid and scope=read.
 * The algorithm is pinned: anything other than ES256 (including `none`) is rejected before the signature is looked at.
 */
class JwtService(
    private val keys: JwtKeys,
    private val issuer: String,
    private val accessTtl: Duration,
    private val clock: Clock,
    private val skew: Duration = Duration.ofSeconds(5),
) {
    private val signer = ECDSASigner(keys.privateKey)
    private val verifier = ECDSAVerifier(keys.publicKey)

    /**
     * Successful verifications are remembered for a few minutes: ES256 verification is pure-Java P-256 maths (hundreds of microseconds) and every
     * request of a session carries the same token, so it showed up in the load-test CPU profile (docs/LOADTEST.md). A hit is only honoured while the
     * token's own expiry (plus skew) has not passed; failures are never cached, and a tampered token is a different string, so it always misses.
     */
    private class Verified(val principal: AuthenticatedPrincipal, val validUntil: Instant)
    private val verified = TtlCache<String, Verified>(clock, 5 * 60_000L, 20_000)

    fun issue(p: AuthenticatedPrincipal): IssuedAccessToken {
        require(p.impersonator == null && p.emulationSessionId == null) { "emulation tokens are issued by issueEmulation" }
        return sign(p, accessTtl)
    }

    /**
     * Read-only "view as tech" token: `sub` = tech, `role` = field_tech, `act` = {sub, role} of the real admin, `emu_sid`, `scope` = read,
     * never a `device_id`. At most [MAX_EMULATION_TTL]; there is no refresh token for it.
     */
    fun issueEmulation(p: AuthenticatedPrincipal, ttl: Duration): IssuedAccessToken {
        require(p.impersonator != null && p.emulationSessionId != null) { "not an emulation principal" }
        require(p.role == Role.FIELD_TECH && p.deviceId == null) { "emulation tokens are device-less field_tech tokens" }
        require(!ttl.isNegative && ttl <= MAX_EMULATION_TTL) { "emulation tokens live at most 10 minutes" }
        return sign(p, ttl)
    }

    private fun sign(p: AuthenticatedPrincipal, ttl: Duration): IssuedAccessToken {
        require(p.role != Role.SYSTEM) { "system principals never get tokens" }
        val now = clock.instant()
        val exp = now.plus(ttl)
        val claims = JWTClaimsSet.Builder()
            .issuer(issuer).subject(p.subject.toString())
            .issueTime(Date.from(now)).expirationTime(Date.from(exp)).jwtID(UUID.randomUUID().toString())
            .claim("role", p.role.wire)
            .claim("region_ids", p.regionIds.map(UUID::toString))
            .claim("perms", p.perms.sorted())
            .apply { p.deviceId?.let { claim("device_id", it.toString()) } }
            .apply {
                p.impersonator?.let { claim("act", mapOf("sub" to it.subject.toString(), "role" to it.role.wire)) }
                p.emulationSessionId?.let { claim("emu_sid", it.toString()); claim("scope", "read") }
            }
            .build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keys.keyId).type(com.nimbusds.jose.JOSEObjectType.JWT).build(), claims)
        jwt.sign(signer)
        return IssuedAccessToken(jwt.serialize(), exp)
    }

    /** Verifies signature, algorithm, issuer and time window; returns the principal. Message never echoes token content. */
    fun verify(token: String): AuthenticatedPrincipal {
        verified.get(token)?.let { if (clock.instant().isBefore(it.validUntil)) return it.principal }
        try {
            val jwt = SignedJWT.parse(token)
            if (jwt.header.algorithm != JWSAlgorithm.ES256) throw InvalidTokenException("bad algorithm")
            if (!jwt.verify(verifier)) throw InvalidTokenException("bad signature")
            val c = jwt.jwtClaimsSet
            if (c.issuer != issuer) throw InvalidTokenException("bad issuer")
            val now = clock.instant()
            val exp = c.expirationTime?.toInstant() ?: throw InvalidTokenException("no exp")
            if (!now.isBefore(exp.plus(skew))) throw InvalidTokenException("expired")
            c.notBeforeTime?.toInstant()?.let { if (now.isBefore(it.minus(skew))) throw InvalidTokenException("not yet valid") }
            val role = Role.entries.firstOrNull { it.wire == c.getStringClaim("role") } ?: throw InvalidTokenException("bad role")
            if (role == Role.SYSTEM) throw InvalidTokenException("bad role")
            val principal = AuthenticatedPrincipal(
                subject = UUID.fromString(c.subject),
                role = role,
                regionIds = (c.getStringListClaim("region_ids") ?: emptyList()).map(UUID::fromString),
                perms = (c.getStringListClaim("perms") ?: emptyList()).toSet(),
                deviceId = c.getStringClaim("device_id")?.let(UUID::fromString),
                impersonator = c.getJSONObjectClaim("act")?.let { act ->
                    val actRole = Role.entries.firstOrNull { it.wire == act["role"] } ?: throw InvalidTokenException("bad act")
                    if (actRole !in RolePermissions.ADMIN_ROLES) throw InvalidTokenException("bad act")
                    Impersonator(UUID.fromString(act["sub"] as String), actRole)
                },
                emulationSessionId = c.getStringClaim("emu_sid")?.let(UUID::fromString),
            )
            // an emulation token is all-or-nothing: act + emu_sid + scope=read, a device-less field_tech
            if (principal.impersonator != null || principal.emulationSessionId != null) {
                if (principal.impersonator == null || principal.emulationSessionId == null || principal.role != Role.FIELD_TECH ||
                    principal.deviceId != null || c.getStringClaim("scope") != "read"
                ) throw InvalidTokenException("bad emulation token")
            }
            verified.put(token, Verified(principal, exp.plus(skew)))
            return principal
        } catch (e: InvalidTokenException) {
            throw e
        } catch (e: Exception) {
            throw InvalidTokenException("malformed token")
        }
    }

    companion object {
        val MAX_EMULATION_TTL: Duration = Duration.ofMinutes(10)
    }
}
