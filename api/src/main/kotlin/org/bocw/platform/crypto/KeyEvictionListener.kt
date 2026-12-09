package org.bocw.platform.crypto

import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle

/**
 * Cross-node key cache invalidation (review rep5 §7 #3). Holds one dedicated connection that `LISTEN`s on
 * [LocalKeyService.EVICT_CHANNEL]; each notification (payload = owner id, sent by `destroyKeys` on commit) evicts that owner's keys from
 * this node's cache at once. While the connection is down the node does not trust its cache at all ([LocalKeyService.cacheTrusted] =
 * false, every read goes to `data_key`), and on (re)connect the cache starts empty, so a notification missed during an outage can never
 * keep a shredded key in use. Reconnects with backoff (1 s doubling to 30 s).
 */
class KeyEvictionListener(
    private val dataSource: DataSource,
    private val keys: LocalKeyService,
    private val pollMillis: Int = 500,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile private var running = false
    @Volatile private var thread: Thread? = null
    @Volatile private var connection: Connection? = null

    init {
        // until LISTEN is up this node cannot hear other nodes' destructions
        keys.cacheTrusted = false
    }

    /** True while LISTEN is active (tests wait for it). */
    @Volatile
    var listening: Boolean = false
        private set

    override fun start() {
        if (running) return
        running = true
        keys.cacheTrusted = false
        thread = Thread.ofVirtual().name("key-eviction-listener").start { loop() }
    }

    override fun stop() {
        running = false
        runCatching { connection?.close() }
        thread?.interrupt()
        thread?.join(2_000)
        listening = false
        keys.cacheTrusted = false
    }

    override fun isRunning(): Boolean = running

    private fun loop() {
        var backoff = 1_000L
        while (running) {
            try {
                dataSource.connection.use { c ->
                    connection = c
                    c.autoCommit = true
                    c.createStatement().use { it.execute("LISTEN ${LocalKeyService.EVICT_CHANNEL}") }
                    val pg = c.unwrap(PGConnection::class.java)
                    // anything destroyed before this point is already in data_key; start from an empty cache, then trust it
                    keys.clearCache()
                    keys.cacheTrusted = true
                    listening = true
                    backoff = 1_000L
                    while (running) {
                        // blocks up to pollMillis; throws when the connection breaks
                        pg.getNotifications(pollMillis)?.forEach { n ->
                            runCatching { UUID.fromString(n.parameter) }.getOrNull()?.let(keys::evictOwner)
                        }
                        if (c.isClosed) break
                    }
                }
            } catch (e: Exception) {
                if (running) log.warn("key eviction listener disconnected type={}", e.javaClass.simpleName)
            } finally {
                listening = false
                connection = null
                // without LISTEN this node cannot hear other nodes' destructions: stop serving cached keys
                keys.cacheTrusted = false
            }
            if (!running) break
            try {
                Thread.sleep(backoff)
            } catch (e: InterruptedException) {
                break
            }
            backoff = (backoff * 2).coerceAtMost(30_000L)
        }
    }

    /** Test hook: drops the connection as a network failure would (the listener reconnects). */
    fun simulateDisconnect() {
        runCatching { connection?.close() }
    }
}
