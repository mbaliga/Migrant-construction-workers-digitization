package org.bocw.platform.identity

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import org.slf4j.LoggerFactory

/** The ES256 key pair that signs and verifies our access tokens. */
class JwtKeys(val privateKey: ECPrivateKey, val publicKey: ECPublicKey, val ephemeral: Boolean) {
    /** Key id: first 8 bytes of SHA-256 over the public key, base64url. */
    val keyId: String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKey.encoded).copyOf(8))

    companion object {
        private val log = LoggerFactory.getLogger(JwtKeys::class.java)
        private val p256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)

        /** [pem] = PKCS#8 PEM of a P-256 private key (literal `\n` sequences from env vars are accepted); blank = ephemeral. */
        fun load(pem: String?, allowEphemeral: Boolean): JwtKeys {
            if (pem.isNullOrBlank()) {
                check(allowEphemeral) { "BOCW_JWT_PRIVATE_KEY_PEM is required in this profile" }
                log.warn("BOCW_JWT_PRIVATE_KEY_PEM not set: using an EPHEMERAL JWT signing key (dev/test only; tokens are invalid after restart)")
                val kp: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
                return JwtKeys(kp.private as ECPrivateKey, kp.public as ECPublicKey, ephemeral = true)
            }
            val body = pem.replace("\\n", "\n").lines()
                .filterNot { it.startsWith("-----") }.joinToString("").filterNot { it.isWhitespace() }
            val priv = try {
                KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(body))) as ECPrivateKey
            } catch (e: Exception) {
                throw IllegalStateException("BOCW_JWT_PRIVATE_KEY_PEM is not a PKCS#8 EC private key (convert with: openssl pkcs8 -topk8 -nocrypt)")
            }
            check(priv.params.order == p256.order) { "JWT key must be on curve P-256 (ES256)" }
            return JwtKeys(priv, derivePublic(priv), ephemeral = false)
        }

        /** Public point Q = d * G (PKCS#8 files do not reliably carry it). */
        internal fun derivePublic(priv: ECPrivateKey): ECPublicKey {
            val q = multiply(priv.s, p256.generator)
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(q, p256)) as ECPublicKey
        }

        private fun multiply(k: BigInteger, g: ECPoint): ECPoint {
            val p = (p256.curve.field as java.security.spec.ECFieldFp).p
            val a = p256.curve.a
            fun add(x: ECPoint, y: ECPoint): ECPoint {
                if (x == ECPoint.POINT_INFINITY) return y
                if (y == ECPoint.POINT_INFINITY) return x
                val lambda = if (x.affineX == y.affineX) {
                    if ((x.affineY + y.affineY).mod(p).signum() == 0) return ECPoint.POINT_INFINITY
                    (x.affineX.pow(2).multiply(BigInteger.valueOf(3)).add(a)).multiply(x.affineY.shiftLeft(1).modInverse(p)).mod(p)
                } else {
                    (y.affineY - x.affineY).multiply((y.affineX - x.affineX).mod(p).modInverse(p)).mod(p)
                }
                val rx = (lambda.pow(2) - x.affineX - y.affineX).mod(p)
                val ry = (lambda * (x.affineX - rx) - x.affineY).mod(p)
                return ECPoint(rx, ry)
            }
            var result = ECPoint.POINT_INFINITY
            var addend = g
            var n = k
            while (n.signum() > 0) {
                if (n.testBit(0)) result = add(result, addend)
                addend = add(addend, addend)
                n = n.shiftRight(1)
            }
            return result
        }
    }
}
