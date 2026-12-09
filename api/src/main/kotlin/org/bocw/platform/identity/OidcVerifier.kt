package org.bocw.platform.identity

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import java.net.URI
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import org.bocw.platform.common.AppProperties
import org.slf4j.LoggerFactory

/**
 * id_token verification against the NGO's identity provider (OIDC core §3.1.3.7): the signature with a key from the issuer's JWKS
 * (cached; an unknown `kid` triggers a rate-limited refresh, so IdP key rotation needs no restart), one of the configured algorithms
 * (never `none` or HMAC), `iss` equal to the configured issuer, `aud` containing a configured client id (and `azp`, when present or when
 * there are several audiences, being one of them), `exp`/`nbf`/`iat` against the injected clock with a small skew, and the `nonce` the app
 * sent. Only `sub`, `email` and `email_verified` (plus `jti`/`exp`, for the replay register) leave this class: roles, regions and permissions always come from `admin_user`.
 */
class NimbusOidcTokenVerifier(
    private val issuer: String,
    private val audiences: Set<String>,
    algorithms: Set<JWSAlgorithm>,
    jwkSource: JWKSource<SecurityContext>,
    private val requireNonce: Boolean,
    private val skew: Duration,
    private val clock: Clock,
) : OidcTokenVerifier {
    private val log = LoggerFactory.getLogger(javaClass)

    private val processor = DefaultJWTProcessor<SecurityContext>().apply {
        jwsKeySelector = JWSVerificationKeySelector(algorithms, jwkSource)
        // id_tokens are typed JWT or untyped
        jwsTypeVerifier = DefaultJOSEObjectTypeVerifier(JOSEObjectType.JWT, null)
        // claims are checked below with the injected clock
        jwtClaimsSetVerifier = null
    }

    init {
        require(issuer.isNotBlank()) { "OIDC issuer missing" }
        require(audiences.isNotEmpty()) { "OIDC audiences missing" }
        require(algorithms.none { JWSAlgorithm.Family.HMAC_SHA.contains(it) }) { "HMAC algorithms are not accepted for id_tokens" }
    }

    override fun verify(idToken: String, nonce: String?): OidcIdentity {
        val claims: JWTClaimsSet = try {
            processor.process(idToken, null)
        } catch (e: Exception) {
            // the token is attacker-controlled: log the failure type only, never the token or its claims
            log.info("oidc id_token rejected type={}", e.javaClass.simpleName)
            throw InvalidTokenException("id_token signature or format invalid")
        }
        val now = clock.instant()
        fun fail(why: String): Nothing {
            log.info("oidc id_token rejected check={}", why)
            throw InvalidTokenException("id_token $why")
        }
        if (claims.issuer != issuer) fail("issuer")
        val aud = claims.audience.orEmpty()
        if (aud.none { it in audiences }) fail("audience")
        val azp = claims.getStringClaim("azp")
        if ((azp != null || aud.size > 1) && (azp == null || azp !in audiences)) fail("azp")
        val exp = claims.expirationTime?.toInstant() ?: fail("exp_missing")
        if (!now.isBefore(exp.plus(skew))) fail("expired")
        claims.notBeforeTime?.toInstant()?.let { if (now.plus(skew).isBefore(it)) fail("not_yet_valid") }
        val iat = claims.issueTime?.toInstant() ?: fail("iat_missing")
        if (iat.isAfter(now.plus(skew))) fail("issued_in_future")
        val tokenNonce = claims.getStringClaim("nonce")
        if (requireNonce && (nonce.isNullOrEmpty() || tokenNonce == null)) fail("nonce_missing")
        if (nonce != null && (tokenNonce == null || !constantTimeEquals(nonce, tokenNonce))) fail("nonce")
        val sub = claims.subject?.takeIf { it.isNotBlank() && it.length <= 255 } ?: fail("sub")
        val email = claims.getStringClaim("email")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 320 }
        val verified = claims.getClaim("email_verified").let { it == true || it == "true" }
        // replay register key: the IdP's token id when it has one (scoped by issuer); the caller hashes the whole token otherwise
        val jti = claims.jwtid?.takeIf { it.isNotBlank() && it.length <= 255 }
        return OidcIdentity(sub, email, verified, replayKey = jti?.let { "$issuer\n$it" }, expiresAt = exp.plus(skew))
    }

    private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    companion object {
        /** Builds the verifier from configuration with a remote, cached, rate-limited JWKS source. */
        fun fromConfig(cfg: AppProperties.Oidc, clock: Clock): NimbusOidcTokenVerifier {
            require(cfg.jwksUri.isNotBlank()) { "bocw.identity.oidc.jwks-uri is required when an issuer is configured" }
            val uri = URI(cfg.jwksUri)
            require(uri.scheme == "https" || uri.host == "localhost" || uri.host == "127.0.0.1") { "the JWKS URL must use https" }
            val ttl = Duration.ofMinutes(cfg.jwksCacheMinutes.coerceAtLeast(1)).toMillis()
            val source = JWKSourceBuilder.create<SecurityContext>(uri.toURL())
                .cache(ttl, 15_000)
                .rateLimited(30_000)
                .retrying(true)
                .build()
            return NimbusOidcTokenVerifier(
                cfg.issuer, cfg.audiences.toSet(), cfg.algorithms.map(JWSAlgorithm::parse).toSet(), source, cfg.requireNonce,
                Duration.ofSeconds(cfg.clockSkewSeconds.coerceIn(0, 300)), clock,
            )
        }
    }
}
