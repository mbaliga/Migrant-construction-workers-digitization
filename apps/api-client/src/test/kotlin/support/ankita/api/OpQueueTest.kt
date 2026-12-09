package support.ankita.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import support.ankita.api.model.PushResult
import support.ankita.api.sync.InMemoryQueueStore
import support.ankita.api.sync.OpQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpQueueTest {
    private var now = 1_000_000L
    private var n = 0
    private val store = InMemoryQueueStore()
    private val q = OpQueue(store, { "op-${++n}" }, { now })

    private fun patch(vararg kv: Pair<String, String>) = JsonObject(kv.associate { it.first to JsonPrimitive(it.second) })

    @Test
    fun `unsent edits to the same entity merge into one op`() {
        q.enqueue("worker", "w1", 3, patch("present_address" to "A"))
        q.enqueue("worker", "w1", 3, patch("bank_name" to "B", "present_address" to "C"))
        val ops = q.pending()
        assertEquals(1, ops.size)
        assertEquals(patch("present_address" to "C", "bank_name" to "B"), ops[0].patch)
        assertEquals(3, ops[0].baseVersion)
    }

    @Test
    fun `an attempted op is never changed and the next edit waits for its result then rebases`() {
        val first = q.enqueue("worker", "w1", 3, patch("a" to "1"))
        q.onTransportFailure(listOf(first))
        q.enqueue("worker", "w1", 3, patch("b" to "2"))
        assertEquals(2, q.size())
        now += 31_000
        val batch = q.nextBatch()
        assertEquals(listOf(first.opId), batch.map { it.opId }, "one op per entity per batch")
        val outcome = q.onPushed(batch, listOf(PushResult(opId = first.opId, status = "applied", newVersion = 4)))
        assertEquals(1, outcome.applied.size)
        val next = q.nextBatch().single()
        assertEquals(4, next.baseVersion)
        assertEquals(patch("b" to "2"), next.patch)
    }

    @Test
    fun `conflict, rejected and duplicate results`() {
        val a = q.enqueue("worker", "w1", 1, patch("x" to "1"))
        val b = q.enqueue("nominee", "n1", 2, patch("y" to "1"))
        val c = q.enqueue("claim", "c1", 5, patch("z" to "1"))
        val outcome = q.onPushed(
            q.nextBatch(),
            listOf(
                PushResult(opId = a.opId, status = "conflict", conflictId = "cf1", currentVersion = 2),
                PushResult(opId = b.opId, status = "rejected", code = "validation_failed"),
                PushResult(opId = c.opId, status = "duplicate", originalStatus = "applied", newVersion = 6),
            ),
        )
        assertEquals("cf1", outcome.conflicts.single().conflictId)
        assertEquals("validation_failed", outcome.rejected.single().code)
        assertEquals(6, outcome.applied.single().newVersion)
        assertEquals(0, q.size())
    }

    @Test
    fun `transport failure backs off exponentially and batches respect the limit`() {
        repeat(250) { q.enqueue("worker", "w$it", 1, patch("k" to "v")) }
        val batch = q.nextBatch()
        assertEquals(200, batch.size)
        q.onTransportFailure(batch)
        assertEquals(50, q.nextBatch().size, "backed-off ops are skipped")
        now += 30_000
        assertEquals(200, q.nextBatch().size)
        q.onTransportFailure(q.nextBatch())
        now += 30_000
        assertTrue(q.nextBatch().size == 50, "second failure doubles the delay")
    }

    @Test
    fun `missing result keeps the op and unknown entities are refused`() {
        val a = q.enqueue("enrollment", "e1", 1, patch("k" to "v"))
        q.onPushed(listOf(a), emptyList())
        assertEquals(1, q.pending().single().attempts)
        assertFailsWith<IllegalArgumentException> { q.enqueue("audit_log", "x", 1, patch("k" to "v")) }
        assertFailsWith<IllegalArgumentException> { q.enqueue("worker", "x", 1, JsonObject(emptyMap())) }
    }
}
