package org.bocw.platform.identity

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import org.bocw.platform.common.AppProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The real id_token verifier against a locally generated key set (no network, no IdP). All identities are fake. */
class OidcVerifierTest {
    private val issuer = "https://idp.test.example/realms/ngo"
    private val client = "bocw-field"
    private val now = Instant.parse("2026-06-01T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val rsa: RSAKey = RSAKeyGenerator(2048).keyID("rsa-1").generate()
    private val ec: ECKey = ECKeyGenerator(Curve.P_256).keyID("ec-1").generate()
    private val stranger: RSAKey = RSAKeyGenerator(2048).keyID("rsa-1").generate()   // same kid, other key
    private val jwks = JWKSet(listOf(rsa.toPublicJWK(), ec.toPublicJWK()))

    private fun verifier(requireNonce: Boolean = true, audiences: Set<String> = setOf(client)) = NimbusOidcTokenVerifier(
        issuer, audiences, setOf(JWSAlgorithm.RS256, JWSAlgorithm.ES256), ImmutableJWKSet<SecurityContext>(jwks), requireNonce, Duration.ofSeconds(60), clock,
    )

    private fun claims(
        iss: String = issuer, aud: List<String> = listOf(client), sub: String? = "idp-subject-1", exp: Instant = now.plusSeconds(300), iat: Instant = now.minusSeconds(10),
        nonce: String? = "n-123", email: String? = "fake.admin@ngo.example", verified: Any? = true, azp: String? = null, nbf: Instant? = null,
    ): JWTClaimsSet = JWTClaimsSet.Builder().issuer(iss).audience(aud).subject(sub).expirationTime(Date.from(exp)).issueTime(Date.from(iat)).apply {
        nonce?.let { claim("nonce", it) }; email?.let { claim("email", it) }; verified?.let { claim("email_verified", it) }; azp?.let { claim("azp", it) }
        nbf?.let { notBeforeTime(Date.from(it)) }
    }.build()

    private fun rs(c: JWTClaimsSet, key: RSAKey = rsa): String =
        SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).type(JOSEObjectType.JWT).build(), c).apply { sign(RSASSASigner(key)) }.serialize()

    private fun es(c: JWTClaimsSet): String = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(ec.keyID).build(), c).apply { sign(ECDSASigner(ec)) }.serialize()

    private fun rejected(token: String, nonce: String? = "n-123", v: NimbusOidcTokenVerifier = verifier()): String =
        assertThrows(InvalidTokenException::class.java) { v.verify(token, nonce) }.message!!

    @Test
    fun `a good RS256 or ES256 token gives the subject and the email with its verified flag`() {
        val id = verifier().verify(rs(claims()), "n-123")
        assertEquals("idp-subject-1", id.subject); assertEquals("fake.admin@ngo.example", id.email); assertTrue(id.emailVerified)
        assertEquals("idp-subject-1", verifier().verify(es(claims()), "n-123").subject)
        assertFalse(verifier().verify(rs(claims(verified = false)), "n-123").emailVerified)
        assertFalse(verifier().verify(rs(claims(verified = null)), "n-123").emailVerified)
        // skew: expired 30 seconds ago is still inside the 60 second allowance
        verifier().verify(rs(claims(exp = now.minusSeconds(30))), "n-123")
        // replay register inputs: iss + jti when present (else the caller hashes the token), until exp + skew
        assertEquals(null, id.replayKey); assertEquals(now.plusSeconds(360), id.expiresAt)
        val withJti = JWTClaimsSet.Builder(claims()).jwtID("jti-1").build()
        assertEquals("$issuer\njti-1", verifier().verify(rs(withJti), "n-123").replayKey)
    }

    @Test
    fun `issuer, audience, azp and time checks`() {
        assertEquals("id_token issuer", rejected(rs(claims(iss = "https://evil.example"))))
        assertEquals("id_token audience", rejected(rs(claims(aud = listOf("other-client")))))
        assertEquals("id_token azp", rejected(rs(claims(aud = listOf(client, "other-client")))))
        assertEquals("id_token azp", rejected(rs(claims(azp = "other-client"))))
        verifier().verify(rs(claims(aud = listOf(client, "other-client"), azp = client)), "n-123")
        assertEquals("id_token expired", rejected(rs(claims(exp = now.minusSeconds(120)))))
        assertEquals("id_token not_yet_valid", rejected(rs(claims(nbf = now.plusSeconds(600)))))
        assertEquals("id_token issued_in_future", rejected(rs(claims(iat = now.plusSeconds(600)))))
        assertEquals("id_token sub", rejected(rs(claims(sub = null))))
    }

    @Test
    fun `the nonce must match and is required by default`() {
        assertEquals("id_token nonce", rejected(rs(claims()), nonce = "n-other"))
        assertEquals("id_token nonce_missing", rejected(rs(claims()), nonce = null))
        assertEquals("id_token nonce_missing", rejected(rs(claims(nonce = null))))
        // when not required, a token without nonce passes, but a sent nonce is still checked
        verifier(requireNonce = false).verify(rs(claims(nonce = null)), null)
        assertEquals("id_token nonce", rejected(rs(claims(nonce = null)), nonce = "n-123", v = verifier(requireNonce = false)))
    }

    @Test
    fun `wrong keys, HMAC, none and garbage are rejected`() {
        val sig = "id_token signature or format invalid"
        assertEquals(sig, rejected(rs(claims(), key = stranger)), "same kid, other key")
        assertEquals(sig, rejected(rs(claims(), key = RSAKeyGenerator(2048).keyID("unknown").generate())), "unknown kid")
        val secret = ByteArray(32) { 7 }
        val hs = SignedJWT(JWSHeader.Builder(JWSAlgorithm.HS256).keyID("rsa-1").build(), claims()).apply { sign(MACSigner(secret)) }.serialize()
        assertEquals(sig, rejected(hs))
        val none = com.nimbusds.jwt.PlainJWT(claims()).serialize()
        assertEquals(sig, rejected(none))
        assertEquals(sig, rejected("not.a.token"))
        assertThrows(IllegalArgumentException::class.java) {
            NimbusOidcTokenVerifier(issuer, setOf(client), setOf(JWSAlgorithm.HS256), ImmutableJWKSet(jwks), true, Duration.ZERO, clock)
        }
    }

    @Test
    fun `fromConfig fetches the key set over HTTP and refuses plain http to other hosts`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var fetches = 0
        server.createContext("/jwks") { ex ->
            fetches++
            val body = jwks.toString().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json"); ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val cfg = AppProperties.Oidc(issuer = issuer, jwksUri = "http://127.0.0.1:${server.address.port}/jwks", audiences = listOf(client))
            val v = NimbusOidcTokenVerifier.fromConfig(cfg, clock)
            assertEquals("idp-subject-1", v.verify(rs(claims()), "n-123").subject)
            assertEquals("idp-subject-1", v.verify(es(claims()), "n-123").subject)
            assertEquals(1, fetches, "the key set is cached")
        } finally {
            server.stop(0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NimbusOidcTokenVerifier.fromConfig(AppProperties.Oidc(issuer = issuer, jwksUri = "http://idp.test.example/jwks", audiences = listOf(client)), clock)
        }
        assertThrows(IllegalArgumentException::class.java) { NimbusOidcTokenVerifier.fromConfig(AppProperties.Oidc(issuer = issuer, audiences = listOf(client)), clock) }
    }
}
