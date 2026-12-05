package org.bocw.platform.jobs

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import org.bocw.platform.PostgresTestBase
import org.bocw.platform.fieldops.MutableClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.jdbc.core.JdbcTemplate

class JobRunnerTest : PostgresTestBase() {
    private val owner by lazy { JdbcTemplate(ownerDataSource()) }
    private val clock = MutableClock(Instant.parse("2026-03-01T10:00:00Z"))
    private val props = JobsProperties(maxConcurrency = 4, backoffBaseSeconds = 10, backoffMaxSeconds = 100)
    private val queue by lazy { JobQueue(JdbcTemplate(appDataSource()), clock, props) }

    @BeforeEach
    fun clean() {
        owner.update("DELETE FROM job WHERE kind IN ('eligibility_recompute', 'analytics_rollup')")
        clock.now = Instant.parse("2026-03-01T10:00:00Z")
    }

    private fun runner(handler: JobHandler, dead: DeadJobListener? = null): JobRunner {
        val handlers = StaticListableBeanFactory().apply { addBean("h", handler) }
        val listeners = StaticListableBeanFactory().apply { if (dead != null) addBean("d", dead) }
        return JobRunner(queue, props, handlers.getBeanProvider(JobHandler::class.java), listeners.getBeanProvider(DeadJobListener::class.java))
    }

    @Test
    fun `drain runs handlers for their kinds only and completes the jobs`() {
        val seen = CopyOnWriteArrayList<Int>()
        val h = object : JobHandler {
            override val kinds = setOf(JobKind.ELIGIBILITY_RECOMPUTE)
            override fun handle(job: ClaimedJob) { seen += job.payload["n"].asInt() }
        }
        repeat(25) { queue.enqueue(JobKind.ELIGIBILITY_RECOMPUTE, mapOf("n" to it)) }
        val other = queue.enqueue(JobKind.ANALYTICS_ROLLUP)
        assertEquals(25, runner(h).drain())
        assertEquals((0 until 25).toSet(), seen.toSet())
        assertEquals("queued", queue.status(other), "kinds without a handler are left alone")
        assertEquals(25, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND status = 'done'", Int::class.java))
    }

    @Test
    fun `a throwing handler is retried with backoff and reported dead at the end, without storing the exception message`() {
        val dead = CopyOnWriteArrayList<DeadJob>()
        val h = object : JobHandler {
            override val kinds = setOf(JobKind.ELIGIBILITY_RECOMPUTE)
            override fun handle(job: ClaimedJob) { throw IllegalStateException("secret value 9000000001") }
        }
        val id = queue.enqueue(JobKind.ELIGIBILITY_RECOMPUTE, maxAttempts = 2)
        val r = runner(h) { dead += it }
        assertEquals(1, r.drain())
        assertEquals("queued", queue.status(id))
        assertEquals(0, r.drain(), "backoff: not due")
        clock.now = clock.now.plusSeconds(11)
        assertEquals(1, r.drain())
        assertEquals("dead", queue.status(id))
        assertEquals(listOf(id), dead.map { it.id })
        val err = owner.queryForObject("SELECT last_error FROM job WHERE id = ?", String::class.java, id)!!
        assertTrue(err.contains("IllegalStateException") && !err.contains("9000000001"), err)
    }

    @Test
    fun `JobFailure with retryable false kills the job at once and its message is kept`() {
        val h = object : JobHandler {
            override val kinds = setOf(JobKind.ANALYTICS_ROLLUP)
            override fun handle(job: ClaimedJob) { throw JobFailure("unknown rollup", retryable = false) }
        }
        val id = queue.enqueue(JobKind.ANALYTICS_ROLLUP)
        runner(h).drain()
        assertEquals("dead", queue.status(id))
        assertEquals("unknown rollup", owner.queryForObject("SELECT last_error FROM job WHERE id = ?", String::class.java, id))
    }
}
