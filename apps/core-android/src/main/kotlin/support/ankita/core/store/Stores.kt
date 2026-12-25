package support.ankita.core.store

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import support.ankita.api.http.EtagCache
import support.ankita.api.http.Session
import support.ankita.api.http.TokenStore
import support.ankita.api.sync.OutItem
import support.ankita.api.sync.OutboxStore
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

/**
 * A list of unsent work in an encrypted file. The name is asked for each time, because each field tech on a phone has a file of their own:
 * what one of them has not sent stays theirs, and is sent when they sign in again.
 */
private class WorkFile<T>(private val files: SecureFiles, private val name: () -> String, private val list: kotlinx.serialization.KSerializer<List<T>>, private val id: (T) -> String) {
    fun load(): List<T> {
        val file = name()
        // readable but not understood (written by another version of the app): kept too, never written over
        var items = files.read(file)?.let { text -> runCatching { parse(text) }.getOrElse { files.keep(file); emptyList() } }.orEmpty()
        // something that could not be opened earlier can be opened now: it goes back into the list, before what came later
        files.recover(file) { texts ->
            items = (texts.flatMap { t -> runCatching { parse(t) }.getOrDefault(emptyList()) } + items).distinctBy(id)
            files.write(file, json.encodeToString(list, items))
        }
        return items
    }

    fun save(items: List<T>) { if (items.isEmpty()) files.delete(name()) else files.write(name(), json.encodeToString(list, items)) }

    private fun parse(text: String): List<T> = json.decodeFromString(list, text)
}

/** Corrections waiting for signal, encrypted. */
class SecureQueueStore(files: SecureFiles, owner: () -> String) : QueueStore {
    private val file = WorkFile(files, { "edits-${owner()}.json" }, ListSerializer(QueuedOp.serializer())) { it.opId }
    override fun load(): List<QueuedOp> = file.load()
    override fun save(ops: List<QueuedOp>) = file.save(ops)
}

/** Signed check-ins and forms waiting for signal, encrypted. */
class SecureOutboxStore(files: SecureFiles, owner: () -> String) : OutboxStore {
    private val file = WorkFile(files, { "outbox-${owner()}.json" }, ListSerializer(OutItem.serializer())) { it.id }
    override fun load(): List<OutItem> = file.load()
    override fun save(items: List<OutItem>) = file.save(items)
}
