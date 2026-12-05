package org.bocw.platform.crypto

import java.time.Clock

/** Tiny thread-safe cache with per-entry TTL and a size cap (least-recently-used eviction). */
class TtlCache<K : Any, V : Any>(private val clock: Clock, private val ttlMillis: Long, private val maxSize: Int) {
    private class Entry<V>(val value: V, val expiresAt: Long)

    private val map = object : LinkedHashMap<K, Entry<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean = size > maxSize
    }

    @Synchronized
    fun get(key: K): V? {
        val e = map[key] ?: return null
        if (clock.millis() >= e.expiresAt) {
            map.remove(key)
            return null
        }
        return e.value
    }

    @Synchronized
    fun put(key: K, value: V) {
        map[key] = Entry(value, clock.millis() + ttlMillis)
    }

    @Synchronized
    fun removeIf(predicate: (K, V) -> Boolean) {
        map.entries.removeIf { predicate(it.key, it.value.value) }
    }

    @Synchronized
    fun clear() = map.clear()

    @Synchronized
    fun size(): Int = map.size
}
