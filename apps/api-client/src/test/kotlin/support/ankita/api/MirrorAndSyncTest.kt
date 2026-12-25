package support.ankita.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import support.ankita.api.http.InMemoryEtagCache
import support.ankita.api.http.InMemoryTokenStore
import support.ankita.api.http.OfflineException
import support.ankita.api.http.Session
import support.ankita.api.model.SyncChange
import support.ankita.api.model.SyncPage
import support.ankita.api.sync.InMemoryMirrorStore
import support.ankita.api.sync.InMemoryQueueStore
import support.ankita.api.sync.LocalMirror
import support.ankita.api.sync.OpQueue
import support.ankita.api.sync.SyncRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MirrorAndSyncTest {
    private fun worker(id: String, name: String, last4: String, district: String = "Hyderabad", version: Int = 1) =
        SyncChange("worker", id, "upsert", version, "r1", JsonObject(mapOf("full_name" to JsonPrimitive(name), "aadhaar_last4" to JsonPrimitive(last4), "present_district" to JsonPrimitive(district))))

    private fun page(changes: List<SyncChange>, cursor: String, more: Boolean, initial: Boolean) = SyncPage(changes, cursor, more, initial, "2026-12-09T10:00:00Z")

    @Test
    fun `snapshot replaces the mirror only when complete, then incremental pages apply`() {
        val store = InMemoryMirrorStore()
        val m = LocalMirror(store)
        m.apply(page(listOf(worker("w1", "Ravi Kumar", "1234")), "c1", more = true, initial = true))
        assertEquals("c1", m.cursor)
        assertEquals(0, m.rows("worker").size, "half a snapshot is not visible")
        assertNull(store.load().cursor, "nothing persisted mid-snapshot")
        m.apply(page(listOf(worker("w2", "Lakshmi Devi", "5678", "Warangal")), "c2", more = true, initial = false))
        assertEquals("c2", m.cursor, "a first sync moves on to the next page")
        assertEquals(0, m.rows("worker").size)
        m.apply(page(listOf(SyncChange("site", "s1", "upsert", 1, "r1", JsonObject(emptyMap()))), "c2b", more = false, initial = false))
        assertEquals(2, m.rows("worker").size, "nothing from the first pages is lost")
        assertEquals(1, m.rows("site").size)
        assertEquals("c2b", store.load().cursor)

        m.apply(page(listOf(SyncChange("worker", "w1", "delete"), worker("w3", "Ravi Teja", "9012", version = 4)), "c3", more = false, initial = false))
        assertEquals(listOf("w2", "w3"), m.rows("worker").map { it.id }.sorted())
        assertEquals(4, m.get("worker", "w3")?.version)

        // A restart mid-snapshot starts the snapshot again from the last complete cursor.
        val m2 = LocalMirror(store)
        assertEquals("c3", m2.cursor)

        // No signal after a change: the list stays in sight, and the next sync fetches everything again.
        m2.fetchAgain()
        assertNull(m2.cursor); assertEquals(2, m2.rows("worker").size)
        m2.apply(page(listOf(worker("w3", "Ravi Teja", "9012", version = 5)), "c4", more = false, initial = true))
        assertEquals(listOf("w3"), m2.rows("worker").map { it.id })
    }

    @Test
    fun `another tech, or the same one in another district, starts with an empty copy`() {
        val store = InMemoryMirrorStore(); val m = LocalMirror(store)
        fun fill() = m.apply(page(listOf(worker("w1", "Ravi Kumar", "1234")), "c1", more = false, initial = true))
        m.keepFor("t1", listOf("r2", "r1")); fill()
        LocalMirror(store).let { it.keepFor("t1", listOf("r1", "r2")); assertEquals("c1", it.cursor, "the same tech goes on where they were"); assertEquals(1, it.rows("worker").size) }
        m.keepFor("t2", listOf("r1", "r2")); assertEquals(0, m.rows("worker").size); assertNull(m.cursor); assertNull(store.load().cursor)
        fill(); m.keepFor("t2", listOf("r3")); assertEquals(0, m.rows("worker").size, "moved to another district"); assertNull(m.cursor)
        // half a first copy belongs to the one before as well
        m.apply(page(listOf(worker("w1", "Ravi Kumar", "1234")), "c1", more = true, initial = true)); m.keepFor("t1", listOf("r1")); assertNull(m.cursor)
    }

    @Test
    fun `local search matches every word against name, last four, district`() {
        val m = LocalMirror(InMemoryMirrorStore())
        m.apply(page(listOf(worker("w1", "Ravi Kumar", "1234"), worker("w2", "Lakshmi Devi", "5678", "Warangal"), worker("w3", "Ravi Teja", "9012", "Warangal")), "c", false, true))
        assertEquals(listOf("w1", "w3"), m.searchWorkers("ravi").map { it.id })
        assertEquals(listOf("w3"), m.searchWorkers("RAVI warangal").map { it.id })
        assertEquals(listOf("w2"), m.searchWorkers("5678").map { it.id })
        assertEquals(3, m.searchWorkers("  ").size)
        m.patchLocal("worker", "w2", JsonObject(mapOf("present_district" to JsonPrimitive("Karimnagar"))))
        assertEquals(listOf("w2"), m.searchWorkers("karimnagar").map { it.id })
    }

    @Test
    fun `sync runner pushes the queue then pulls until caught up`() = runTest {
        val server = MockWebServer().apply { start() }
        try {
            val tokens = InMemoryTokenStore(Session("T", "R", "field_tech", Long.MAX_VALUE))
            val api = BocwApi(BocwApi.Config(server.url("/").toString()), tokens, InMemoryEtagCache())
            var n = 0
            val queue = OpQueue(InMemoryQueueStore(), { "op${++n}" })
            val mirror = LocalMirror(InMemoryMirrorStore())
            queue.enqueue("worker", "w1", 3, JsonObject(mapOf("trade" to JsonPrimitive("mason"))))
            server.enqueue(MockResponse().setBody("""{"results":[{"op_id":"op1","status":"applied","entity":"worker","entity_id":"w1","new_version":4}]}"""))
            server.enqueue(MockResponse().setBody("""{"changes":[{"entity":"worker","id":"w1","op":"upsert","version":4,"region_id":"r1","data":{"full_name":"A","trade":"mason"}}],"next_cursor":"k1","has_more":true,"initial":true,"server_time":"2026-12-09T10:00:00Z"}"""))
            server.enqueue(MockResponse().setBody("""{"changes":[],"next_cursor":"k2","has_more":false,"initial":false,"server_time":"2026-12-09T10:00:01Z"}"""))
            val r = SyncRunner(api, queue, mirror).runOnce()
            assertEquals(1, r.push.applied.size)
            assertEquals(2, r.pagesPulled)
            assertEquals(0, queue.size())
            val push = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val op = push.getValue("operations").jsonArray.single().jsonObject
            assertEquals("op1", op.getValue("op_id").jsonPrimitive.content)
            assertEquals(3, op.getValue("base_version").jsonPrimitive.content.toInt())
            assertEquals("/v1/sync?limit=200", server.takeRequest().path)
            assertEquals("/v1/sync?since=k1&limit=200", server.takeRequest().path)
            assertEquals("mason", mirror.get("worker", "w1")?.str("trade"))

            queue.enqueue("worker", "w1", 4, JsonObject(mapOf("trade" to JsonPrimitive("painter"))))
            server.shutdown() // no signal
            assertFailsWith<OfflineException> { SyncRunner(api, queue, mirror).runOnce() }
            assertEquals(1, queue.pending().single().attempts, "kept for retry with backoff")
            assertTrue(queue.nextBatch().isEmpty())
        } finally {
            server.shutdown()
        }
    }
}
