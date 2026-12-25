package support.ankita.core.security

import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import support.ankita.api.signing.Signer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Texts of the biometric sheet, already localised by the app. */
data class PromptText(val title: String, val subtitle: String, val negative: String)

class BiometricCancelledException : Exception("biometric prompt cancelled")
class BiometricUnavailableException(val reason: Int) : Exception("biometric unavailable: $reason") {
    /** Up to Android 10 only a fingerprint opens such a key, a PIN or a pattern does not. */
    val needsFingerprint: Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.R
}

/**
 * The tech's device key: ECDSA P-256 in Android Keystore, non-exportable, StrongBox-backed when the phone has one,
 * and usable only right after a strong biometric (or, on Android 11+, the screen lock). Every [sign] shows the prompt;
 * the signature is created inside the secure hardware with the CryptoObject the prompt unlocked.
 */
class KeystoreSigner(
    val alias: String,
    private val activity: () -> FragmentActivity?,
    private val text: () -> PromptText,
) : Signer {

    override val publicKeySpki: ByteArray
        get() = keyStore().getCertificate(alias)?.publicKey?.encoded ?: error("device key missing")

    fun exists(): Boolean = keyStore().containsAlias(alias)

    fun delete() {
        if (exists()) keyStore().deleteEntry(alias)
    }

    /** Creates the key if absent. Returns true when it is StrongBox-backed. Android makes no such key on a phone without a lock: that is said before. */
    fun ensureKey(context: android.content.Context): Boolean {
        if (exists()) return false
        refusal(context)?.let { throw it }
        val strongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        if (strongBox) {
            try {
                generate(strongBox = true)
                return true
            } catch (e: StrongBoxUnavailableException) {
                // fall through to TEE-backed key
            }
        }
        generate(strongBox = false)
        return false
    }

    private fun generate(strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // 0 seconds = a fresh authentication for every signature.
                    setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                }
                if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true)
            }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    override suspend fun sign(message: ByteArray): ByteArray = withContext(Dispatchers.Main) {
        val host = activity() ?: throw IllegalStateException("no activity for the biometric prompt")
        val key = keyStore().getKey(alias, null) as? PrivateKey ?: error("device key missing")
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(key) }
        val unlocked = prompt(host, signature)
        unlocked.update(message)
        unlocked.sign()
    }

    private suspend fun prompt(host: FragmentActivity, signature: Signature): Signature = suspendCancellableCoroutine { cont ->
        val authenticators = allowedAuthenticators()
        refusal(host)?.let {
            cont.resumeWithException(it)
            return@suspendCancellableCoroutine
        }
        val t = text()
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(t.title)
            .setSubtitle(t.subtitle)
            .setAllowedAuthenticators(authenticators)
            .apply { if (authenticators and BiometricManager.Authenticators.DEVICE_CREDENTIAL == 0) setNegativeButtonText(t.negative) }
            .setConfirmationRequired(false)
            .build()
        val prompt = BiometricPrompt(
            host,
            ContextCompat.getMainExecutor(host),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val s = result.cryptoObject?.signature
                    if (s == null) cont.resumeWithException(IllegalStateException("no crypto object")) else cont.resume(s)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (cont.isActive) cont.resumeWithException(BiometricCancelledException())
                }
            },
        )
        prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
        cont.invokeOnCancellation { prompt.cancelAuthentication() }
    }

    /** Null when the phone can ask for a fingerprint or its lock, or cannot say beforehand (some phones before Android 11). */
    private fun refusal(context: android.content.Context): BiometricUnavailableException? {
        val can = BiometricManager.from(context).canAuthenticate(allowedAuthenticators())
        return if (can == BiometricManager.BIOMETRIC_SUCCESS || can == BiometricManager.BIOMETRIC_STATUS_UNKNOWN) null else BiometricUnavailableException(can)
    }

    private fun allowedAuthenticators(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
    }
}
