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
 * Unwrapped keys are cached in memory for [cacheTtlMillis]. destroyKeys evicts them at once on this node and sends
 * `NOTIFY bocw_key_destroyed '<owner id>'` (delivered on commit); every node's [KeyEvictionListener] evicts that owner as soon as the
 * notification arrives. While a node's listener is not connected the cache is not trusted ([cacheTrusted] = false: every read goes to
 * the database), so a missed notification can never keep a shredded key alive.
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

    /** Owners evicted recently: a read that raced the destruction must not put their key back into the cache. */
    private val tombstones = TtlCache<UUID, Boolean>(clock, cacheTtlMillis, cacheMaxEntries)

    /**
     * Whether cached keys may be served. Set by [KeyEvictionListener]: true only while it is LISTENing (so evictions of other nodes
     * reach this one). Nodes built without a listener (tools, unit tests) keep the default.
     */
    @Volatile
    var cacheTrusted: Boolean = true
        set(value) {
            if (!value) clearCache()
            field = value
        }

    /** Key creation commits independently so a rolled-back business transaction can never strand ciphertext without its key. */
    private val newTx = TransactionTemplate(txManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }

    init {
        require(blindIndexKey.size >= 32) { "blind index key must be at least 32 bytes" }
    }

    override fun blindIndexKey(): ByteArray = blindIndexKey.copyOf()

    override fun generateDataKey(owner: KeyOwner, purpose: KeyPurpose): DataKey {
        if (cacheTrusted) byOwner.get(owner to purpose)?.let { return it }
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
        if (cacheTrusted) byId.get(keyId)?.let { return it }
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
        byId.removeIf { id, _ -> id in idSet }
        evictOwner(ownerId)
        // other nodes evict on commit (or at once when not in a transaction); sent even when nothing was left to destroy, so a retried
        // erasure also clears caches that a lost notification left behind
        jdbc.query("SELECT pg_notify(?, ?)", { _, _ -> 1 }, EVICT_CHANNEL, ownerId.toString())
        return ids.size
    }

    /** Drops every cached key of [ownerId] on this node (called for local destruction and for other nodes' notifications). */
    fun evictOwner(ownerId: UUID) {
        tombstones.put(ownerId, true)
        byId.removeIf { _, key -> key.owner.id == ownerId }
        byOwner.removeIf { k, _ -> k.first.id == ownerId }
    }

    /** Drops every cached key (tests, a forced re-read after rotation, or a (re)connect of the eviction listener). */
    fun clearCache() {
        byId.clear()
        byOwner.clear()
    }

    /** Number of cached keys (diagnostics and tests). */
    fun cachedKeys(): Int = byId.size()

    // ---- internals ----

    private class Row(val ownerType: String, val ownerId: UUID, val purpose: String, val wrapped: ByteArray?, val destroyed: Boolean)

    private fun remember(key: DataKey): DataKey {
        if (!cacheTrusted || tombstones.get(key.owner.id) != null) return key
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

        /** Postgres channel of key destructions; the payload is the owner id only. */
        const val EVICT_CHANNEL = "bocw_key_destroyed"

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
