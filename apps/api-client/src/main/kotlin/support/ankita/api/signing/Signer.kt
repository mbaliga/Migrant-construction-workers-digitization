package support.ankita.api.signing

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * The device key. On the phone it is a non-exportable P-256 key in Android Keystore (StrongBox when present), unlocked
 * by a biometric prompt, so [sign] may suspend while the user touches the sensor. Output is exactly what
 * `Signature.getInstance("SHA256withECDSA")` produces: an ASN.1 DER ECDSA signature over SHA-256(message).
 */
interface Signer {
    /** X.509 SubjectPublicKeyInfo DER of the public key (sent base64 to `POST /v1/devices/enroll`). */
    val publicKeySpki: ByteArray

    suspend fun sign(message: ByteArray): ByteArray
}

/** Plain JCA signer: unit tests and the server-side test vectors. Not used on devices. */
class JcaSigner(private val privateKey: PrivateKey, private val publicKey: PublicKey) : Signer {
    constructor(pair: KeyPair) : this(pair.private, pair.public)

    override val publicKeySpki: ByteArray get() = publicKey.encoded

    override suspend fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }

    companion object {
        fun generate(): JcaSigner = JcaSigner(
            KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair(),
        )
    }
}

object SignatureVerifier {
    fun verify(publicKeySpki: ByteArray, message: ByteArray, derSignature: ByteArray): Boolean {
        val key = java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(publicKeySpki))
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(message)
            verify(derSignature)
        }
    }
}
