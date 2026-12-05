package org.bocw.platform.crypto

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.time.Clock
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

/**
 * KeyService with the master key from the environment (BOCW_MASTER_KEY, base64, 32 bytes). Data keys are wrapped with
 * AES-256-GCM (AAD = key id + owner + purpose, so a wrapped key cannot be moved to another owner) and stored in `data_key`.
 * Unwrapped keys are cached in memory for [cacheTtlMillis]; destroyKeys evicts them at once on this node (other nodes
 * stop serving within the TTL; see docs/TODO-PRODUCTION.md).
 */
class LocalKeyService(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
    masterKey: ByteArray,
    private val blindIndexKey: ByteArray,
    private val clock: Clock = Clock.systemUTC(),
    cacheTtlMillis: Long = 5 * 60_000L,
    cacheMaxEntries: Int = 10_000,
    private val random: SecureRandom = SecureRandom(),
) : KeyService {
    private val master = SecretKeySpec(masterKey.also { require(it.size == 32) { "master key must be 32 bytes" } }, "AES")
    private val byId = TtlCache<UUID, DataKey>(clock, cacheTtlMillis, cacheMaxEntries)
    private val byOwner = TtlCache<Pair<KeyOwner, KeyPurpose>, DataKey>(clock, cacheTtlMillis, cacheMaxEntries)

    /** Key creation commits independently so a rolled-back business transaction can never strand ciphertext without its key. */
    private val newTx = TransactionTemplate(txManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }

    init {
        require(blindIndexKey.size >= 32) { "blind index key must be at least 32 bytes" }
    }

    override fun blindIndexKey(): ByteArray = blindIndexKey.copyOf()

    override fun generateDataKey(owner: KeyOwner, purpose: KeyPurpose): DataKey {
        byOwner.get(owner to purpose)?.let { return it }
        loadLive(owner, purpose)?.let { return remember(it) }
        if (isErased(owner)) throw KeyDestroyedException(null)
        val key = try {
            newTx.execute { create(owner, purpose) }!!
        } catch (e: DuplicateKeyException) {
            loadLive(owner, purpose) ?: throw e  // lost the race against a concurrent creator
        }
        return remember(key)
    }

    override fun unwrap(keyId: UUID): DataKey {
        byId.get(keyId)?.let { return it }
        val row = jdbc.query(
            "SELECT owner_type, owner_id, purpose, wrapped_key, destroyed_at IS NOT NULL AS destroyed FROM data_key WHERE id = ?",
            { rs, _ -> Row(rs.getString(1), UUID.fromString(rs.getString(2)), rs.getString(3), rs.getBytes(4), rs.getBoolean(5)) },
            keyId,
        ).firstOrNull() ?: throw KeyNotFoundException(keyId)
        if (row.destroyed || row.wrapped == null) {
            byId.removeIf { k, _ -> k == keyId }
            throw KeyDestroyedException(keyId)
        }
        return remember(open(keyId, row))
    }

    override fun destroyKeys(ownerId: UUID): Int {
        val ids = jdbc.queryForList(
            """UPDATE data_key SET wrapped_key = NULL, destroyed_at = now(), updated_at = now(), version = version + 1
               WHERE owner_id = ? AND destroyed_at IS NULL RETURNING id""",
            UUID::class.java, ownerId,
        )
        val idSet = ids.toSet()
        byId.removeIf { id, key -> id in idSet || key.owner.id == ownerId }
        byOwner.removeIf { k, _ -> k.first.id == ownerId }
        return ids.size
    }

    /** Drops every cached key (tests, or a forced re-read after rotation). */
    fun clearCache() {
        byId.clear()
        byOwner.clear()
    }

    // ---- internals ----

    private class Row(val ownerType: String, val ownerId: UUID, val purpose: String, val wrapped: ByteArray?, val destroyed: Boolean)

    private fun remember(key: DataKey): DataKey {
        byId.put(key.id, key)
        byOwner.put(key.owner to key.purpose, key)
        return key
    }

    private fun isErased(owner: KeyOwner): Boolean = jdbc.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM data_key WHERE owner_type = ? AND owner_id = ? AND destroyed_at IS NOT NULL)",
        Boolean::class.java, owner.type.wire, owner.id,
    ) == true

    private fun loadLive(owner: KeyOwner, purpose: KeyPurpose): DataKey? {
        val found = jdbc.query(
            """SELECT id, owner_type, owner_id, purpose, wrapped_key, false FROM data_key
               WHERE owner_type = ? AND owner_id = ? AND purpose = ? AND destroyed_at IS NULL""",
            { rs, _ -> UUID.fromString(rs.getString(1)) to Row(rs.getString(2), UUID.fromString(rs.getString(3)), rs.getString(4), rs.getBytes(5), false) },
            owner.type.wire, owner.id, purpose.wire,
        ).firstOrNull() ?: return null
        return open(found.first, found.second)
    }

    private fun create(owner: KeyOwner, purpose: KeyPurpose): DataKey {
        val id = UUID.randomUUID()
        val material = ByteArray(32).also(random::nextBytes)
        val wrapped = wrap(id, owner, purpose, material)
        jdbc.update(
            "INSERT INTO data_key (id, owner_type, owner_id, purpose, wrapped_key, kms_key_id) VALUES (?, ?, ?, ?, ?, 'local')",
            id, owner.type.wire, owner.id, purpose.wire, wrapped,
        )
        return DataKey(id, owner, purpose, material)
    }

    private fun wrap(id: UUID, owner: KeyOwner, purpose: KeyPurpose, material: ByteArray): ByteArray =
        wrapKey(master, random, id, owner, purpose, material)

    private fun open(id: UUID, row: Row): DataKey {
        val w = row.wrapped ?: throw KeyDestroyedException(id)
        if (w.size < 1 + 12 + 16 || w[0] != WRAP_VERSION) throw MalformedCiphertextException("malformed wrapped key")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(128, w.copyOfRange(1, 13)))
        c.updateAAD(aad(id, row.ownerType, row.ownerId, row.purpose))
        val material = try {
            c.doFinal(w, 13, w.size - 13)
        } catch (e: java.security.GeneralSecurityException) {
            throw CiphertextTamperedException(e)   // wrong master key or modified wrapped key
        }
        return DataKey(id, KeyOwner(OwnerType.fromWire(row.ownerType), row.ownerId), KeyPurpose.fromWire(row.purpose), material)
    }

    companion object {
        const val WRAP_VERSION: Byte = 1

        private fun aad(id: UUID, ownerType: String, ownerId: UUID, purpose: String): ByteArray =
            "bocw-key-wrap/v1|$id|$ownerType|$ownerId|$purpose".toByteArray(Charsets.UTF_8)

        /** Wraps [material] under [master] (AES-256-GCM, AAD binds id + owner + purpose). Also used by the bulk seed tool. */
        fun wrapKey(master: SecretKeySpec, random: SecureRandom, id: UUID, owner: KeyOwner, purpose: KeyPurpose, material: ByteArray): ByteArray {
            val iv = ByteArray(12).also(random::nextBytes)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, master, GCMParameterSpec(128, iv))
            c.updateAAD(aad(id, owner.type.wire, owner.id, purpose.wire))
            val ct = c.doFinal(material)
            return ByteBuffer.allocate(1 + iv.size + ct.size).put(WRAP_VERSION).put(iv).put(ct).array()
        }
    }
}
