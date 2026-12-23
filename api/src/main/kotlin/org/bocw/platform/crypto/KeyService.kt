package org.bocw.platform.crypto

import java.util.UUID

/** What a data key protects. Each purpose is its own key per owner (addendum: aadhaar and social_category are separate). */
enum class KeyPurpose(val wire: String) {
    WORKER_DATA("worker_data"),
    AADHAAR("aadhaar"),
    SOCIAL_CATEGORY("social_category"),

    /** General purpose of a capture bundle's own key (field values captured before the worker is known). */
    BUNDLE("bundle"),

    /** Staff personal data (field tech phone, emergency contact), under the tech's own key. */
    STAFF_DATA("staff_data");

    companion object {
        fun fromWire(v: String): KeyPurpose = entries.first { it.wire == v }
    }
}

/** Matches data_key.owner_type. Dependants and nominees are encrypted under their WORKER's key so one shred erases the family. */
enum class OwnerType(val wire: String) {
    WORKER("worker"), DEPENDANT("dependant"), NOMINEE("nominee"), FIELD_TECH("field_tech"), SYSTEM("system"), BUNDLE("bundle"), ADMIN_USER("admin_user");

    companion object {
        fun fromWire(v: String): OwnerType = entries.first { it.wire == v }
    }
}

data class KeyOwner(val type: OwnerType, val id: UUID) {
    companion object {
        fun worker(id: UUID) = KeyOwner(OwnerType.WORKER, id)
        fun bundle(id: UUID) = KeyOwner(OwnerType.BUNDLE, id)
        fun fieldTech(id: UUID) = KeyOwner(OwnerType.FIELD_TECH, id)
        fun adminUser(id: UUID) = KeyOwner(OwnerType.ADMIN_USER, id)
    }
}

/** A plaintext data key. Never log or persist; [toString] prints no key material. */
class DataKey(val id: UUID, val owner: KeyOwner, val purpose: KeyPurpose, internal val material: ByteArray) {
    override fun toString(): String = "DataKey(id=$id, purpose=${purpose.wire})"
}

/**
 * Envelope-encryption key management. Data keys are random 256-bit keys, wrapped by a master/KMS key and stored in `data_key`.
 * Erasure = [destroyKeys] (crypto-shredding): the wrapped key material is nulled, ciphertext becomes unrecoverable.
 */
interface KeyService {
    /** Returns the owner's live key for [purpose], creating (and persisting, wrapped) it when none exists. Refuses for erased owners. */
    fun generateDataKey(owner: KeyOwner, purpose: KeyPurpose): DataKey

    /** Unwraps key [keyId]. Throws [KeyDestroyedException] after crypto-shred, [KeyNotFoundException] for unknown ids. */
    fun unwrap(keyId: UUID): DataKey

    /** Crypto-shred: destroys every live key owned by [ownerId]; returns how many were destroyed. Idempotent. */
    fun destroyKeys(ownerId: UUID): Int

    /** Dedicated HMAC key for blind indexes (independent of any worker key so lookups work before the worker row exists). */
    fun blindIndexKey(): ByteArray
}

open class CryptoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The key was crypto-shredded (or the owner was erased): data is permanently unreadable. */
class KeyDestroyedException(val keyId: UUID?) : CryptoException("data key destroyed (crypto-shredded)")

class KeyNotFoundException(val keyId: UUID) : CryptoException("data key not found")

/** The ciphertext is not bound to the expected owner/purpose. */
class KeyMismatchException : CryptoException("ciphertext does not belong to this owner or purpose")

/** Bad tag: ciphertext modified, or moved to a different table/column/row (AAD mismatch). */
class CiphertextTamperedException(cause: Throwable? = null) : CryptoException("ciphertext failed authentication", cause)

class MalformedCiphertextException(message: String = "malformed ciphertext") : CryptoException(message)
