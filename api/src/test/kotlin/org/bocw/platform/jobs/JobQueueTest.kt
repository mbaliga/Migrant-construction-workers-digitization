package org.bocw.platform.jobs

import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.bocw.platform.PostgresTestBase
import org.bocw.platform.fieldops.MutableClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate

/** The queue against a real Postgres (Testcontainers) as the restricted app role, with a controllable clock. */
class JobQueueTest : PostgresTestBase() {
    private val owner by lazy { JdbcTemplate(ownerDataSource()) }
    private val clock = MutableClock(Instant.parse("2026-03-01T10:00:00Z"))
    private val props = JobsProperties(leaseSeconds = 60, backoffBaseSeconds = 30, backoffMaxSeconds = 300)
    private val queue by lazy { JobQueue(JdbcTemplate(appDataSource()), clock, props) }

    @BeforeEach
    fun clean() {
        owner.update("DELETE FROM job WHERE kind IN ('analytics_rollup', 'notification')")
        clock.now = Instant.parse("2026-03-01T10:00:00Z")
    }

    @Test
    fun `concurrent claimers never receive the same job`() {
        val total = 300
        repeat(total) { queue.enqueue(JobKind.ANALYTICS_ROLLUP, mapOf("n" to it)) }
        val claimers = 6
        val pool = Executors.newFixedThreadPool(claimers)
        val barrier = CyclicBarrier(claimers)
        val results = (1..claimers).map { c ->
            pool.submit<List<UUID>> {
                barrier.await()
                val mine = mutableListOf<UUID>()
                while (true) {
                    val batch = queue.claim(listOf(JobKind.ANALYTICS_ROLLUP), "claimer-$c", 5)
                    if (batch.isEmpty()) break
                    mine += batch.map { it.id }
                }
                mine
            }
        }.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        val all = results.flatten()
        assertEquals(total, all.size, "every job claimed exactly once")
        assertEquals(total, all.toSet().size, "no job claimed twice")
        assertTrue(results.count { it.isNotEmpty() } > 1, "work was actually shared between claimers")
        assertEquals(total, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'analytics_rollup' AND status = 'running' AND attempts = 1", Int::class.java))
    }

    @Test
    fun `claim respects kind, run_after and max, and claims in due order`() {
        val later = queue.enqueue(JobKind.NOTIFICATION, runAfter = clock.now.plusSeconds(120))
        val first = queue.enqueue(JobKind.NOTIFICATION)
        queue.enqueue(JobKind.ANALYTICS_ROLLUP)
        assertEquals(listOf(first), queue.claim(listOf(JobKind.NOTIFICATION), "w", 10).map { it.id })
        queue.complete(first)
        assertTrue(queue.claim(listOf(JobKind.NOTIFICATION), "w", 10).isEmpty(), "the delayed job is not due yet")
        clock.now = clock.now.plusSeconds(121)
        val c = queue.claim(listOf(JobKind.NOTIFICATION), "w", 10)
        assertEquals(listOf(later), c.map { it.id })
        assertEquals(1, c.single().attempt)
        assertEquals(1, queue.claim(listOf(JobKind.ANALYTICS_ROLLUP), "w", 1).size)
        assertTrue(queue.claim(emptyList(), "w", 5).isEmpty())
    }

    @Test
    fun `an expired lease is recovered and the job can be claimed again`() {
        val id = queue.enqueue(JobKind.NOTIFICATION, mapOf("x" to 1))
        val claimed = queue.claim(listOf(JobKind.NOTIFICATION), "crashing-worker", 1).single()
        assertEquals(clock.now.plusSeconds(60), claimed.lockedUntil)
        clock.now = clock.now.plusSeconds(30)
        assertTrue(queue.claim(listOf(JobKind.NOTIFICATION), "other", 1).isEmpty(), "lease still valid")
        assertTrue(queue.extendLease(id, "crashing-worker", Duration.ofSeconds(60)))
        assertFalse(queue.extendLease(id, "someone-else"), "only the lock holder can extend")
        clock.now = clock.now.plusSeconds(61)   // lease (extended to +90 s) is over
        assertTrue(queue.recoverExpired().isEmpty(), "re-queued, not dead")
        assertEquals("queued", queue.status(id))
        val again = queue.claim(listOf(JobKind.NOTIFICATION), "other", 1).single()
        assertEquals(id, again.id)
        assertEquals(2, again.attempt)
        assertEquals("lease expired", owner.queryForObject("SELECT last_error FROM job WHERE id = ?", String::class.java, id))
    }

    @Test
    fun `claim itself recovers expired leases and a job out of attempts dies on lease expiry`() {
        val id = queue.enqueue(JobKind.NOTIFICATION, maxAttempts = 2)
        queue.claim(listOf(JobKind.NOTIFICATION), "w1", 1)
        clock.now = clock.now.plusSeconds(61)
        val second = queue.claim(listOf(JobKind.NOTIFICATION), "w2", 1).single()   // implicit recovery inside claim
        assertEquals(2, second.attempt)
        clock.now = clock.now.plusSeconds(61)
        val dead = queue.recoverExpired()
        assertEquals(listOf(id), dead.map { it.id })
        assertEquals("dead", queue.status(id))
        assertTrue(queue.claim(listOf(JobKind.NOTIFICATION), "w3", 1).isEmpty())
    }

    @Test
    fun `failures retry with exponential backoff and die after max attempts`() {
        val id = queue.enqueue(JobKind.NOTIFICATION, maxAttempts = 4)
        val delays = mutableListOf<Long>()
        repeat(3) {
            val job = queue.claim(listOf(JobKind.NOTIFICATION), "w", 1).single()
            val outcome = queue.fail(job.id, "boom")!!
            assertFalse(outcome.dead)
            delays += Duration.between(clock.now, outcome.runAfter).seconds
            assertTrue(queue.claim(listOf(JobKind.NOTIFICATION), "w", 1).isEmpty(), "not due during backoff")
            clock.now = outcome.runAfter!!
        }
        assertEquals(listOf(30L, 60L, 120L), delays)
        assertEquals(delays, (1..3).map { Backoff.delay(it, Duration.ofSeconds(30), Duration.ofSeconds(300)).seconds })
        val last = queue.claim(listOf(JobKind.NOTIFICATION), "w", 1).single()
        assertEquals(4, last.attempt)
        val outcome = queue.fail(last.id, "boom")!!
        assertTrue(outcome.dead)
        assertEquals("dead", queue.status(id))
        assertNull(queue.fail(id, "again"), "a job that is not running cannot fail")
    }

    @Test
    fun `backoff is capped`() {
        assertEquals(300, Backoff.delay(6, Duration.ofSeconds(30), Duration.ofSeconds(300)).seconds)
        assertEquals(300, Backoff.delay(40, Duration.ofSeconds(30), Duration.ofSeconds(300)).seconds)
        val id = queue.enqueue(JobKind.NOTIFICATION, maxAttempts = 10)
        var last: Instant? = null
        repeat(6) {
            val job = queue.claim(listOf(JobKind.NOTIFICATION), "w", 1).single()
            last = queue.fail(job.id, "x")!!.runAfter
            val d = Duration.between(clock.now, last).seconds
            assertTrue(d <= 300, "delay $d capped")
            clock.now = last!!
        }
        assertEquals("queued", queue.status(id))
    }

    @Test
    fun `complete only closes a running job, not-retryable failure goes straight to dead`() {
        val a = queue.enqueue(JobKind.NOTIFICATION)
        assertFalse(queue.complete(a), "queued job is not running")
        val job = queue.claim(listOf(JobKind.NOTIFICATION), "w", 1).single()
        assertTrue(queue.complete(job.id))
        assertFalse(queue.complete(job.id), "already done")
        val b = queue.enqueue(JobKind.NOTIFICATION)
        queue.claim(listOf(JobKind.NOTIFICATION), "w", 1)
        assertTrue(queue.fail(b, "fatal", retry = false)!!.dead)
    }

    @Test
    fun `dedupe key reuses the live job and allows a new one once it is done`() {
        val first = queue.enqueue(JobKind.NOTIFICATION, dedupeKey = "worker:1")
        assertEquals(first, queue.enqueue(JobKind.NOTIFICATION, dedupeKey = "worker:1"))
        val other = queue.enqueue(JobKind.ANALYTICS_ROLLUP, dedupeKey = "worker:1")
        assertTrue(other != first, "dedupe is per kind")
        val claimed = queue.claim(listOf(JobKind.NOTIFICATION), "w", 1).single()
        assertEquals(first, queue.enqueue(JobKind.NOTIFICATION, dedupeKey = "worker:1"), "running jobs dedupe too")
        queue.complete(claimed.id)
        assertTrue(first != queue.enqueue(JobKind.NOTIFICATION, dedupeKey = "worker:1"))
    }

    @Test
    fun `concurrent enqueue with the same dedupe key creates one job`() {
        val pool = Executors.newFixedThreadPool(8)
        val barrier = CyclicBarrier(8)
        val ids = (1..8).map { pool.submit<UUID> { barrier.await(); queue.enqueue(JobKind.NOTIFICATION, dedupeKey = "same") } }.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(1, ids.toSet().size)
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM job WHERE dedupe_key = 'same' AND kind = 'notification'", Int::class.java))
    }
}
