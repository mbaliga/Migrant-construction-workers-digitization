package support.ankita.core.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted local files: AES-256-GCM under a non-exportable Android Keystore key, stored in `noBackupFilesDir`
 * (never in cloud backup or device transfer). Each write uses a fresh IV; the file name is the associated data, so a
 * file copied under another name does not decrypt. Chosen over Room + SQLCipher for now (see DECISIONS.md).
 *
 * The key needs no user authentication, so background sync can read the queue; device theft is covered by the
 * phone's own lock plus the biometric-bound signing key, which is what the server trusts.
 */
class SecureFiles(context: Context, private val dirName: String = "secure") {
    private val dir: File = File(context.noBackupFilesDir, dirName).apply { mkdirs() }
    private val lock = Any()

    fun read(name: String): String? = synchronized(lock) {
        val f = file(name)
        if (!f.exists()) return null
        try {
            val bytes = f.readBytes()
            if (bytes.size < 1 + IV_LEN) return null
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 1, IV_LEN))
            cipher.updateAAD(name.encodeToByteArray())
            String(cipher.doFinal(bytes, 1 + IV_LEN, bytes.size - 1 - IV_LEN), Charsets.UTF_8)
        } catch (e: Exception) {
            // Key lost (app data partly restored, keystore reset): the cache is unreadable, start clean.
            f.delete()
            null
        }
    }

    fun write(name: String, text: String) = synchronized(lock) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.encodeToByteArray())
        val ct = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        check(iv.size == IV_LEN)
        val tmp = File(dir, "$name.tmp")
        tmp.writeBytes(byteArrayOf(VERSION) + iv + ct)
        if (!tmp.renameTo(file(name))) {
            file(name).delete()
            tmp.renameTo(file(name))
        }
    }

    fun delete(name: String) = synchronized(lock) { file(name).delete() }

    fun wipe() = synchronized(lock) { dir.listFiles()?.forEach { it.delete() } }

    private fun file(name: String): File {
        require(name.matches(Regex("[a-z0-9_.-]{1,64}"))) { "bad file name" }
        return File(dir, name)
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    companion object {
        private const val KEY_ALIAS = "ankita.local.store.v1"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_LEN = 12
        private const val VERSION: Byte = 1
    }
}
