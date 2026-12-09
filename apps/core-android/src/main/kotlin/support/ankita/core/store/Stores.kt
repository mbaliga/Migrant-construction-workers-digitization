package support.ankita.core.store

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import support.ankita.api.http.EtagCache
import support.ankita.api.http.Session
import support.ankita.api.http.TokenStore
import support.ankita.api.sync.QueueStore
import support.ankita.api.sync.QueuedOp

private val json = Json { ignoreUnknownKeys = true }

/** Tokens in an encrypted file, cached in memory. */
class SecureTokenStore(private val files: SecureFiles, private val name: String = "session.json") : TokenStore {
    @Volatile private var cached: Session? = null
    @Volatile private var loaded = false

    override fun current(): Session? {
        if (!loaded) {
            cached = files.read(name)?.let { runCatching { json.decodeFromString(Session.serializer(), it) }.getOrNull() }
            loaded = true
        }
        return cached
    }

    override fun save(session: Session?) {
        cached = session
        loaded = true
        if (session == null) files.delete(name) else files.write(name, json.encodeToString(Session.serializer(), session))
    }
}

@Serializable
private data class CacheEntry(val etag: String? = null, val body: String, val storedAtMs: Long)

/** Last good API responses (schemes, own record, claims...) so the apps open offline. Encrypted, one file. */
class SecureEtagCache(private val files: SecureFiles, private val name: String = "etag-cache.json") : EtagCache {
    private val serializer = MapSerializer(String.serializer(), CacheEntry.serializer())
    private var map: MutableMap<String, CacheEntry>? = null

    @Synchronized private fun all(): MutableMap<String, CacheEntry> =
        map ?: (files.read(name)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() } ?: emptyMap())
            .toMutableMap().also { map = it }

    @Synchronized override fun get(key: String): EtagCache.Entry? = all()[key]?.let { EtagCache.Entry(it.etag, it.body, it.storedAtMs) }

    @Synchronized override fun put(key: String, entry: EtagCache.Entry) {
        val m = all()
        m[key] = CacheEntry(entry.etag, entry.body, entry.storedAtMs)
        files.write(name, json.encodeToString(serializer, m))
    }

    @Synchronized override fun clear() {
        map = mutableMapOf()
        files.delete(name)
    }
}

/** The offline op queue, encrypted. */
class SecureQueueStore(private val files: SecureFiles, private val name: String = "op-queue.json") : QueueStore {
    private val serializer = ListSerializer(QueuedOp.serializer())
    override fun load(): List<QueuedOp> = files.read(name)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() } ?: emptyList()
    override fun save(ops: List<QueuedOp>) = files.write(name, json.encodeToString(serializer, ops))
}
