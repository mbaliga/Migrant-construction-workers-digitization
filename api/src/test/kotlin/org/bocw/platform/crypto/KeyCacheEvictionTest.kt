package org.bocw.platform.crypto

import java.time.Clock
import java.util.UUID
import org.bocw.platform.PostgresTestBase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager

/**
 * Cross-node key cache invalidation (review rep5 §7 #3): two [LocalKeyService] "nodes" on the same database, each with its own
 * [KeyEvictionListener]. A destruction on one node must stop the other node from serving its cached key at once, not after the TTL.
 */
class KeyCacheEvictionTest : PostgresTestBase() {
    private val master = ByteArray(32) { 7 }
    private val blind = ByteArray(32) { 9 }
    private val listeners = mutableListOf<KeyEvictionListener>()

    private fun node(listen: Boolean = true): Pair<LocalKeyService, KeyEvictionListener?> {
        val ds = appDataSource()
        // a one-hour TTL: without eviction a cached key would be served for the whole test
        val keys = LocalKeyService(JdbcTemplate(ds), DataSourceTransactionManager(ds), master, blind, Clock.systemUTC(), cacheTtlMillis = 3_600_000L)
        if (!listen) return keys to null
        val l = KeyEvictionListener(ds, keys, pollMillis = 100).also { listeners += it; it.start() }
        waitFor("listener connected") { l.listening }
        return keys to l
    }

    @AfterEach
    fun stop() = listeners.forEach { it.stop() }

    private fun waitFor(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < until) { "timed out waiting for $what" }
            Thread.sleep(20)
        }
    }

    private fun shredWithoutNotify(owner: UUID) = JdbcTemplate(ownerDataSource()).update("UPDATE data_key SET wrapped_key = NULL, destroyed_at = now() WHERE owner_id = ?", owner)

    @Test
    fun `without a notification a cached key outlives its destruction (the gap this closes)`() {
        val (a, _) = node(listen = false)
        val owner = KeyOwner.worker(UUID.randomUUID())
        val key = a.generateDataKey(owner, KeyPurpose.WORKER_DATA)
        a.unwrap(key.id)
        shredWithoutNotify(owner.id)
        assertEquals(key.id, a.unwrap(key.id).id, "served from the cache although destroyed in the database")
    }

    @Test
    fun `destroyKeys on one node evicts the owner's keys on every other node immediately`() {
        val (a, _) = node()
        val (b, _) = node()
        val owner = KeyOwner.worker(UUID.randomUUID())
        val other = KeyOwner.worker(UUID.randomUUID())
        val key = a.generateDataKey(owner, KeyPurpose.WORKER_DATA)
        val otherKey = a.generateDataKey(other, KeyPurpose.WORKER_DATA)
        assertEquals(key.id, a.unwrap(key.id).id)
        assertTrue(a.cachedKeys() >= 2)

        assertEquals(1, b.destroyKeys(owner.id))
        waitFor("eviction on node a", 3_000) { runCatching { a.unwrap(key.id) }.isFailure }
        assertThrows<KeyDestroyedException> { a.unwrap(key.id) }
        assertThrows<KeyDestroyedException> { a.generateDataKey(owner, KeyPurpose.WORKER_DATA) }
        assertEquals(otherKey.id, a.unwrap(otherKey.id).id, "other owners stay cached")
    }

    @Test
    fun `a destruction inside a rolled back transaction notifies nobody, a committed one does`() {
        val (a, _) = node()
        val ds = appDataSource()
        val (b, _) = node()
        val owner = KeyOwner.bundle(UUID.randomUUID())
        val key = a.generateDataKey(owner, KeyPurpose.BUNDLE)
        a.unwrap(key.id)
        val tx = org.springframework.transaction.support.TransactionTemplate(DataSourceTransactionManager(ds))
        // b's jdbc runs on its own datasource, so drive the rollback through a's template on the same database instead
        tx.execute { s -> JdbcTemplate(ds).query("SELECT pg_notify(?, ?)", { _, _ -> 1 }, LocalKeyService.EVICT_CHANNEL, owner.id.toString()); s.setRollbackOnly() }
        Thread.sleep(400)
        assertEquals(key.id, a.unwrap(key.id).id, "nothing was destroyed and nothing was evicted")
        b.destroyKeys(owner.id)
        waitFor("eviction after commit", 3_000) { runCatching { a.unwrap(key.id) }.isFailure }
    }

    @Test
    fun `while the listener is disconnected the cache is bypassed, and it recovers`() {
        val (a, l) = node()
        val owner = KeyOwner.worker(UUID.randomUUID())
        val key = a.generateDataKey(owner, KeyPurpose.WORKER_DATA)
        a.unwrap(key.id)
        l!!.simulateDisconnect()
        waitFor("disconnect noticed", 3_000) { !a.cacheTrusted }
        assertEquals(0, a.cachedKeys())
        // a destruction that no notification reports (the channel is down) is still seen at once: reads go to the database
        shredWithoutNotify(owner.id)
        assertThrows<KeyDestroyedException> { a.unwrap(key.id) }
        waitFor("reconnected", 5_000) { l.listening && a.cacheTrusted }
        val again = a.generateDataKey(KeyOwner.worker(UUID.randomUUID()), KeyPurpose.WORKER_DATA)
        a.unwrap(again.id)
        assertFalse(a.cachedKeys() == 0, "caching resumes once LISTEN is back")
    }
}
