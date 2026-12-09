package support.ankita.api.http

/** Last good body per key with its ETag, so `If-None-Match` makes repeat loads cheap and the app works offline. */
interface EtagCache {
    fun get(key: String): Entry?
    fun put(key: String, entry: Entry)
    fun clear()

    data class Entry(val etag: String?, val body: String, val storedAtMs: Long)
}

class InMemoryEtagCache : EtagCache {
    private val map = java.util.concurrent.ConcurrentHashMap<String, EtagCache.Entry>()
    override fun get(key: String) = map[key]
    override fun put(key: String, entry: EtagCache.Entry) { map[key] = entry }
    override fun clear() = map.clear()
}

/** A value plus where it came from: fresh from the server, confirmed unchanged (304), or cache while offline. */
data class Fetched<T>(val value: T, val source: Source, val storedAtMs: Long? = null) {
    enum class Source { NETWORK, NOT_MODIFIED, OFFLINE_CACHE }
    val isStale: Boolean get() = source == Source.OFFLINE_CACHE
}
