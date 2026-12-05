package org.bocw.platform.seed

import java.security.SecureRandom
import java.util.UUID
import javax.crypto.spec.SecretKeySpec
import org.bocw.platform.crypto.DataKey
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.platform.crypto.KeyService
import org.bocw.platform.crypto.LocalKeyService

/**
 * KeyService for the bulk seeder: creates real random 256-bit data keys per (owner, purpose), wraps them with the SAME master key
 * and wrap format as [LocalKeyService] (so the running API can unwrap and decrypt every seeded field), but collects the `data_key`
 * rows in memory for one COPY instead of one transaction per key. One instance per chunk (not thread safe, not shared).
 */
class SeedKeyService(masterKey: ByteArray, private val blindKey: ByteArray, private val random: SecureRandom = SecureRandom()) : KeyService {
    private val master = SecretKeySpec(masterKey.also { require(it.size == 32) { "master key must be 32 bytes" } }, "AES")
    private val keys = HashMap<Pair<KeyOwner, KeyPurpose>, DataKey>()

    fun drainInto(out: CopyRows) {
        for (k in keys.values) {
            val wrapped = LocalKeyService.wrapKey(master, random, k.id, k.owner, k.purpose, k.material)
            out.row(k.id, k.owner.type.wire, k.owner.id, k.purpose.wire, wrapped, "local")
        }
        keys.clear()
    }

    override fun generateDataKey(owner: KeyOwner, purpose: KeyPurpose): DataKey = keys.getOrPut(owner to purpose) {
        DataKey(UUID.randomUUID(), owner, purpose, ByteArray(32).also(random::nextBytes))
    }

    override fun unwrap(keyId: UUID): DataKey = throw UnsupportedOperationException("seed key service is write-only")
    override fun destroyKeys(ownerId: UUID): Int = throw UnsupportedOperationException("seed key service is write-only")
    override fun blindIndexKey(): ByteArray = blindKey.copyOf()

    companion object {
        val COLUMNS = listOf("id", "owner_type", "owner_id", "purpose", "wrapped_key", "kms_key_id")
    }
}
