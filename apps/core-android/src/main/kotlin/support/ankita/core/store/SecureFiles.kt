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
 *
 * A file that cannot be read is never deleted for that. The keystore of a phone can fail for a moment and be fine a minute later, so the file
 * stays and the next read tries again. Files whose name starts with one of [WORK] hold work that is nowhere else: when such a file cannot be
 * read and something new has to be written, the old one is put aside under another name, and [readable] finds it again once it can be read.
 */
class SecureFiles(context: Context, private val dirName: String = "secure") {
    private val dir: File = File(context.noBackupFilesDir, dirName).apply { mkdirs() }
    private val lock = Any()

    fun read(name: String): String? = synchronized(lock) {
        val f = file(name)
        if (!f.exists()) null else runCatching { open(f, name) }.getOrNull()
    }

    fun write(name: String, text: String) = synchronized(lock) {
        val f = file(name)
        if (isWork(name) && f.exists() && runCatching { open(f, name) }.isFailure) putAside(f)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.encodeToByteArray())
        val ct = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        check(iv.size == IV_LEN)
        val tmp = File(dir, "$name.tmp")
        tmp.writeBytes(byteArrayOf(VERSION) + iv + ct)
        // rename replaces the old file in one step; if it fails the old one is still there, and so is the caller's error
        check(tmp.renameTo(f)) { "could not replace $name" }
    }

    fun delete(name: String) = synchronized(lock) {
        val f = file(name)
        if (isWork(name) && f.exists() && runCatching { open(f, name) }.isFailure) putAside(f) else f.delete()
    }

    /** Everything except unsent work and what [keep] names. */
    fun wipe(keep: Set<String> = emptySet()) = synchronized(lock) {
        dir.listFiles()?.filter { !isWork(it.name) && !it.name.startsWith(ASIDE) && it.name !in keep }?.forEach { it.delete() }
    }

    /** Files of [name] put aside earlier that can be read (again). [take] gets their texts; when it returns, they are done with. */
    fun recover(name: String, take: (List<String>) -> Unit) = synchronized(lock) {
        val found = aside().filter { it.name.substringAfter(ASIDE).substringAfter('-') == name }.mapNotNull { f -> runCatching { f to open(f, name) }.getOrNull() }
        if (found.isEmpty()) return@synchronized
        take(found.map { it.second })
        found.forEach { it.first.delete() }
    }

    /** Puts the file aside for good: it can be opened, but the app does not understand what is in it. */
    fun keep(name: String) = synchronized(lock) { putAside(file(name), "x-") }

    /** How many files with work in them this phone cannot open: shown to the person, who can tell the office. */
    fun unreadable(): Int = synchronized(lock) {
        aside().size + dir.listFiles().orEmpty().count { isWork(it.name) && !it.name.endsWith(".tmp") && runCatching { open(it, it.name) }.isFailure }
    }

    private fun aside(): List<File> = dir.listFiles().orEmpty().filter { it.name.startsWith(ASIDE) }.sortedBy { it.name }

    private fun putAside(f: File, mark: String = "") { check(f.renameTo(File(dir, "$ASIDE${System.currentTimeMillis()}-$mark${f.name}"))) { "could not put ${f.name} aside" } }

    private fun isWork(name: String) = WORK.any { name.startsWith(it) }

    private fun open(f: File, name: String): String {
        val bytes = f.readBytes()
        require(bytes.size > 1 + IV_LEN) { "too short" }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 1, IV_LEN))
        cipher.updateAAD(name.encodeToByteArray())
        return String(cipher.doFinal(bytes, 1 + IV_LEN, bytes.size - 1 - IV_LEN), Charsets.UTF_8)
    }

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
        private const val ASIDE = "aside-"

        /** Names of files with work that is nowhere else until it is sent. */
        val WORK = listOf("outbox-", "edits-")
    }
}
