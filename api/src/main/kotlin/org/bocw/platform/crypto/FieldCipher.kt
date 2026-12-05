package org.bocw.platform.crypto

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Where a ciphertext lives. Bound into the GCM AAD so a blob cannot be copied to another table, column or row. */
data class FieldRef(val table: String, val column: String, val rowId: UUID) {
    internal fun aad(): ByteArray = "bocw-field/v1|$table|$column|$rowId".toByteArray(Charsets.UTF_8)
}

/**
 * AES-256-GCM field encryption.
 * Format: version(1)=0x01 | key id (16, UUID) | iv (12, random) | ciphertext+tag (16-byte tag).
 */
class FieldCipher(private val keys: KeyService, private val random: SecureRandom = SecureRandom()) {

    fun encrypt(owner: KeyOwner, purpose: KeyPurpose, ref: FieldRef, plaintext: ByteArray): ByteArray {
        val key = keys.generateDataKey(owner, purpose)
        val iv = ByteArray(IV_LEN).also(random::nextBytes)
        val c = Cipher.getInstance(ALGO)
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.material, "AES"), GCMParameterSpec(TAG_BITS, iv))
        c.updateAAD(ref.aad())
        val ct = c.doFinal(plaintext)
        return ByteBuffer.allocate(HEADER + ct.size)
            .put(VERSION).putLong(key.id.mostSignificantBits).putLong(key.id.leastSignificantBits).put(iv).put(ct).array()
    }

    /**
     * @throws KeyDestroyedException after crypto-shred
     * @throws KeyMismatchException if the blob was written under another owner or purpose
     * @throws CiphertextTamperedException on modification or AAD mismatch
     */
    fun decrypt(owner: KeyOwner, purpose: KeyPurpose, ref: FieldRef, blob: ByteArray): ByteArray {
        if (blob.size < HEADER + TAG_BITS / 8 || blob[0] != VERSION) throw MalformedCiphertextException()
        val bb = ByteBuffer.wrap(blob)
        bb.get()
        val keyId = UUID(bb.getLong(), bb.getLong())
        val key = keys.unwrap(keyId)
        if (key.owner != owner || key.purpose != purpose) throw KeyMismatchException()
        val iv = ByteArray(IV_LEN).also(bb::get)
        val c = Cipher.getInstance(ALGO)
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.material, "AES"), GCMParameterSpec(TAG_BITS, iv))
        c.updateAAD(ref.aad())
        return try {
            c.doFinal(blob, HEADER, blob.size - HEADER)
        } catch (e: GeneralSecurityException) {
            throw CiphertextTamperedException(e)
        }
    }

    fun encryptString(owner: KeyOwner, purpose: KeyPurpose, ref: FieldRef, value: String): ByteArray =
        encrypt(owner, purpose, ref, value.toByteArray(Charsets.UTF_8))

    fun decryptString(owner: KeyOwner, purpose: KeyPurpose, ref: FieldRef, blob: ByteArray): String =
        String(decrypt(owner, purpose, ref, blob), Charsets.UTF_8)

    /** Same primitive for S3 objects (photos, scans, audio); use ref = FieldRef("s3_object", bucketKey-ish label, objectUuid). */
    fun encryptBytes(owner: KeyOwner, purpose: KeyPurpose, ref: FieldRef, data: ByteArray): ByteArray = encrypt(owner, purpose, ref, data)
    fun decryptBytes(owner: KeyOwner, purpose: KeyPurpose, ref: FieldRef, blob: ByteArray): ByteArray = decrypt(owner, purpose, ref, blob)

    companion object {
        const val VERSION: Byte = 1
        const val IV_LEN = 12
        const val TAG_BITS = 128
        const val HEADER = 1 + 16 + IV_LEN
        private const val ALGO = "AES/GCM/NoPadding"

        /** Test/diagnostic helper: the 12-byte IV of a blob. */
        fun ivOf(blob: ByteArray): ByteArray = blob.copyOfRange(17, 17 + IV_LEN)
        fun keyIdOf(blob: ByteArray): UUID = ByteBuffer.wrap(blob, 1, 16).let { UUID(it.getLong(), it.getLong()) }
    }
}
