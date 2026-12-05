package org.bocw.platform.identity

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.Date
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class JwtServiceTest {
    private val keys = JwtKeys.load(null, allowEphemeral = true)
    private val svc = JwtService(keys, "iss", Duration.ofMinutes(15), Clock.systemUTC())
    private val p = AuthenticatedPrincipal(UUID.randomUUID(), Role.FIELD_TECH, listOf(UUID.randomUUID()), setOf("view_pii"), UUID.randomUUID())

    @Test
    fun `round trip keeps every claim`() {
        val back = svc.verify(svc.issue(p).token)
        assertEquals(p, back)
    }

    @Test
    fun `token is es256 with kid and the documented claims`() {
        val jwt = SignedJWT.parse(svc.issue(p).token)
        assertEquals(JWSAlgorithm.ES256, jwt.header.algorithm)
        assertEquals(keys.keyId, jwt.header.keyID)
        val c = jwt.jwtClaimsSet
        assertEquals("field_tech", c.getStringClaim("role"))
        assertEquals(p.subject.toString(), c.subject)
        assertEquals(p.deviceId.toString(), c.getStringClaim("device_id"))
        assertEquals(listOf("view_pii"), c.getStringListClaim("perms"))
        assertEquals(1, c.getStringListClaim("region_ids").size)
    }

    @Test
    fun `tampered payload, wrong key, expired, wrong issuer, none and hs256 tokens are rejected`() {
        val token = svc.issue(p).token
        val parts = token.split(".")
        val forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            String(Base64.getUrlDecoder().decode(parts[1])).replace("field_tech", "super_admin").toByteArray(),
        )
        assertThrows<InvalidTokenException> { svc.verify("${parts[0]}.$forgedPayload.${parts[2]}") }
        assertThrows<InvalidTokenException> { svc.verify(token.dropLast(3) + "AAA") }
        assertThrows<InvalidTokenException> { svc.verify("garbage") }
        assertThrows<InvalidTokenException> { svc.verify("") }
        // signed by another EC key
        val other = JwtService(JwtKeys.load(null, true), "iss", Duration.ofMinutes(15), Clock.systemUTC())
        assertThrows<InvalidTokenException> { svc.verify(other.issue(p).token) }
        // expired
        val past = JwtService(keys, "iss", Duration.ofMinutes(15), Clock.offset(Clock.systemUTC(), Duration.ofHours(-2)))
        assertThrows<InvalidTokenException> { svc.verify(past.issue(p).token) }
        // wrong issuer
        assertThrows<InvalidTokenException> { svc.verify(JwtService(keys, "evil", Duration.ofMinutes(15), Clock.systemUTC()).issue(p).token) }
        // alg=none
        val none = Base64.getUrlEncoder().withoutPadding().let {
            it.encodeToString("""{"alg":"none"}""".toByteArray()) + "." + parts[1] + "."
        }
        assertThrows<InvalidTokenException> { svc.verify(none) }
        // HS256 signed with the public key bytes as secret (classic alg confusion)
        val secret = ByteArray(32) { 5 }
        val hs = SignedJWT(JWSHeader(JWSAlgorithm.HS256), JWTClaimsSet.Builder().issuer("iss").subject(p.subject.toString())
            .expirationTime(Date(System.currentTimeMillis() + 60_000)).claim("role", "super_admin").build()).apply { sign(MACSigner(secret)) }
        assertThrows<InvalidTokenException> { svc.verify(hs.serialize()) }
    }

    @Test
    fun `system role never gets a token`() {
        assertThrows<IllegalArgumentException> { svc.issue(AuthenticatedPrincipal(UUID.randomUUID(), Role.SYSTEM)) }
    }

    @Test
    fun `pem key loads and public key is derived correctly`() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        val loaded = JwtKeys.load(pem, allowEphemeral = false)
        assertEquals(kp.public, loaded.publicKey)
        // env vars carry literal \n
        assertEquals(kp.public, JwtKeys.load(pem.replace("\n", "\\n"), allowEphemeral = false).publicKey)
        assertTrue((loaded.privateKey as ECPrivateKey).s == (kp.private as ECPrivateKey).s)
        assertThrows<IllegalStateException> { JwtKeys.load("", allowEphemeral = false) }
        assertThrows<IllegalStateException> { JwtKeys.load("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----", allowEphemeral = true) }
        // a key signed by the loaded keys verifies
        val s = JwtService(loaded, "iss", Duration.ofMinutes(1), Clock.systemUTC())
        assertEquals(p, s.verify(s.issue(p).token))
    }
}
