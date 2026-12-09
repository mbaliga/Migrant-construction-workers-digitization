package org.bocw.platform.crypto

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encryption of stored objects (scans, audio) with a random per-object key (the "object key", 32 bytes). The object key is never
 * stored in clear: callers encrypt it with [FieldCipher] under the owning worker's (or bundle's) data key, so crypto-shredding the
 * owner makes every object unreadable without rewriting it.
 *
 * Format: magic `BOCWOBJ` (7) | version 0x01 | IV (12, random) | ciphertext + GCM tag (16). AAD = `bocw-object/v1|<storage key>`, so an
 * object copied to another storage key fails authentication.
 */
object ObjectCipher {
    private val MAGIC = "BOCWOBJ".toByteArray(Charsets.US_ASCII)
    const val VERSION: Byte = 1
    const val IV_LEN = 12
    const val KEY_LEN = 32
    val HEADER = MAGIC.size + 1 + IV_LEN
    private const val TAG_BITS = 128
    private const val ALGO = "AES/GCM/NoPadding"
    private val random = SecureRandom()

    fun newObjectKey(): ByteArray = ByteArray(KEY_LEN).also(random::nextBytes)

    private fun aad(storageKey: String) = "bocw-object/v1|$storageKey".toByteArray(Charsets.UTF_8)

    fun seal(objectKey: ByteArray, storageKey: String, plaintext: ByteArray): ByteArray {
        require(objectKey.size == KEY_LEN) { "object key must be 32 bytes" }
        val iv = ByteArray(IV_LEN).also(random::nextBytes)
        val c = Cipher.getInstance(ALGO)
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(objectKey, "AES"), GCMParameterSpec(TAG_BITS, iv))
        c.updateAAD(aad(storageKey))
        val ct = c.doFinal(plaintext)
        return ByteBuffer.allocate(HEADER + ct.size).put(MAGIC).put(VERSION).put(iv).put(ct).array()
    }

    /** True when [blob] starts with the object header (it was written by [seal]). */
    fun isSealed(blob: ByteArray): Boolean = blob.size >= HEADER + TAG_BITS / 8 && MAGIC.indices.all { blob[it] == MAGIC[it] } && blob[MAGIC.size] == VERSION

    fun open(objectKey: ByteArray, storageKey: String, blob: ByteArray): ByteArray {
        if (!isSealed(blob)) throw MalformedCiphertextException("not an encrypted object")
        val c = Cipher.getInstance(ALGO)
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(objectKey, "AES"), GCMParameterSpec(TAG_BITS, blob, MAGIC.size + 1, IV_LEN))
        c.updateAAD(aad(storageKey))
        return try {
            c.doFinal(blob, HEADER, blob.size - HEADER)
        } catch (e: GeneralSecurityException) {
            throw CiphertextTamperedException(e)
        }
    }
}
