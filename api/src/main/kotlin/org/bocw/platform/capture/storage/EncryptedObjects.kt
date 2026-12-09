package org.bocw.platform.capture.storage

import java.security.MessageDigest
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.crypto.FieldRef
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.platform.crypto.ObjectCipher
import org.springframework.stereotype.Component

/** Who an object belongs to and where its encrypted object key lives (`<table>.content_dek_enc` of row [rowId]). */
data class ObjectOwner(val owner: KeyOwner, val purpose: KeyPurpose, val table: String, val rowId: java.util.UUID) {
    val dekRef: FieldRef get() = FieldRef(table, DEK_COLUMN, rowId)

    companion object {
        const val DEK_COLUMN = "content_dek_enc"
    }
}

sealed interface SealOutcome {
    /**
     * The encrypted object is at [storageKey] (a fresh `<base>~<seal id>`): store it as the row's object key with [dekEnc], then call
     * [EncryptedObjects.discardStaging]. A caller that does not store it must delete [storageKey] (it is unreadable garbage anyway).
     */
    class Sealed(val storageKey: String, val dekEnc: ByteArray, val size: Long, val sha256Hex: String) : SealOutcome

    /** The staged upload is absent or not what was declared ([state]: missing, size_mismatch, hash_mismatch). Nothing was written. */
    data class Rejected(val state: String) : SealOutcome
}

/**
 * Application-level encryption of uploaded objects (docs/crypto.md "Objects"). Uploads land as plaintext under
 * `incoming/<base key>` only; [sealStaged] reads them, checks size and SHA-256 against what was declared, encrypts them with a fresh
 * per-object key ([ObjectCipher]) and writes the result under a new sealed key `<base key>~<seal id>`. The per-object key is returned encrypted under the
 * owner's data key ([FieldCipher], AAD = table|content_dek_enc|row id) for the caller to store in the same row.
 *
 * Order for callers: seal (network) -> store `content_dek_enc` in their transaction -> [discardStaging] after commit. If the commit
 * fails the staged copy is still there and a retry seals again (a new object key, the object is overwritten).
 */
@Component
class EncryptedObjects(
    private val storage: S3Storage,
    private val cipher: FieldCipher,
    private val deletions: ObjectDeletions,
) {
    fun sealStaged(baseKey: String, expectedSize: Long?, expectedSha256Hex: String?, owner: ObjectOwner): SealOutcome {
        val plain = storage.get(S3Storage.stagingKey(baseKey)) ?: return SealOutcome.Rejected("missing")
        if (expectedSize != null && plain.size.toLong() != expectedSize) return SealOutcome.Rejected("size_mismatch")
        val sha = AwsS3Storage.bytesToHex(MessageDigest.getInstance("SHA-256").digest(plain))
        if (expectedSha256Hex != null && !sha.equals(expectedSha256Hex, ignoreCase = true)) return SealOutcome.Rejected("hash_mismatch")
        val objectKey = ObjectCipher.newObjectKey()
        try {
            // wrap first: refuses (KeyDestroyedException) for an erased owner before anything is written
            val dekEnc = cipher.encryptBytes(owner.owner, owner.purpose, owner.dekRef, objectKey)
            val sealedKey = S3Storage.sealedKey(S3Storage.baseKey(baseKey), newSealId())
            storage.put(sealedKey, ObjectCipher.seal(objectKey, sealedKey, plain), SEALED_CONTENT_TYPE)
            return SealOutcome.Sealed(sealedKey, dekEnc, plain.size.toLong(), sha)
        } finally {
            objectKey.fill(0)
            plain.fill(0)
        }
    }

    /**
     * Decrypts the object at [storageKey] (the row's sealed object key). Null when the object is gone. Throws [org.bocw.platform.crypto.KeyDestroyedException] once
     * the owner was crypto-shredded and [org.bocw.platform.crypto.CryptoException] for tampering or a mismatched row.
     */
    fun open(storageKey: String, dekEnc: ByteArray, owner: ObjectOwner): ByteArray? {
        val blob = storage.get(storageKey) ?: return null
        val objectKey = cipher.decryptBytes(owner.owner, owner.purpose, owner.dekRef, dekEnc)
        try {
            return ObjectCipher.open(objectKey, storageKey, blob)
        } finally {
            objectKey.fill(0)
        }
    }

    /** Re-encrypts an object key for a new owner (bundle -> worker on attach); the object itself is not touched. */
    fun rewrap(dekEnc: ByteArray, from: ObjectOwner, to: ObjectOwner): ByteArray {
        val objectKey = cipher.decryptBytes(from.owner, from.purpose, from.dekRef, dekEnc)
        try {
            return cipher.encryptBytes(to.owner, to.purpose, to.dekRef, objectKey)
        } finally {
            objectKey.fill(0)
        }
    }

    /** Deletes the plaintext staging copy now; if the store is unavailable the deletion is queued (retried with backoff). */
    fun discardStaging(baseKey: String, reason: String) {
        val staged = S3Storage.stagingKey(S3Storage.baseKey(baseKey))
        if (runCatching { storage.delete(staged) }.isFailure) deletions.enqueueNow(listOf(staged), reason, withRelatives = false)
    }

    /** A sealed object that no row references (lost a race): removed, never its staging copy (the next attempt needs it). */
    fun discardSealed(sealedKey: String) {
        if (runCatching { storage.delete(sealedKey) }.isFailure) deletions.enqueueNow(listOf(sealedKey), "seal_discarded", withRelatives = false)
    }

    private fun newSealId(): String = AwsS3Storage.bytesToHex(ByteArray(6).also(random::nextBytes))

    companion object {
        private val random = java.security.SecureRandom()

        /** Stored objects are opaque ciphertext; the real content type stays in the row. */
        const val SEALED_CONTENT_TYPE = "application/octet-stream"
    }
}
