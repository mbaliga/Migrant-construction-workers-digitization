package org.bocw.platform.fieldops.sync

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncPullTest : SyncTestBase() {

    @Test
    fun `initial sync is a paginated snapshot, then only changes follow`() {
        val tech = newTechIn()
        val ids = (1..5).map { worker(tech) }
        post("/v1/workers/${ids[0]}/dependants", tech.token, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8)).expect(201)

        val first = get("/v1/sync", tech.token, "limit" to "2").expect(200).body()
        assertTrue(first["initial"].asBoolean()); assertEquals(2, first["changes"].size()); assertTrue(first["has_more"].asBoolean())
        val (all, cursor) = pullAll(tech.token, null, 2)
        assertEquals(ids.map { it.toString() }.toSet(), all.ids("worker").toSet())
        assertEquals(5, all.ids("worker").size, "a row is sent once")
        assertEquals(1, all.ids("dependant").size)
        // reference data without a region is part of the snapshot
        assertTrue(all.ids("scheme").size >= 7); assertTrue(all.ids("scheme_rule").isNotEmpty())

        // nothing new: empty page, same cursor
        val idle = get("/v1/sync", tech.token, "since" to cursor).expect(200).body()
        assertEquals(0, idle["changes"].size()); assertFalse(idle["has_more"].asBoolean()); assertFalse(idle["initial"].asBoolean()); assertEquals(cursor, idle["next_cursor"].asText())

        // one change = one row, with the new version
        val v = version(tech, ids[2])
        patch("/v1/workers/${ids[2]}", tech.token, mapOf("version" to v, "employer_name" to "Fake Builders")).expect(200)
        val (delta, c2) = pullAll(tech.token, cursor)
        assertEquals(listOf(ids[2].toString()), delta.ids("worker"))
        assertEquals(v + 1, delta.first { it["entity"].asText() == "worker" }["version"].asInt())
        assertEquals("Fake Builders", delta.first { it["entity"].asText() == "worker" }["data"]["employer_name"].asText())
        assertTrue(c2 != cursor)
    }

    @Test
    fun `a row changed many times is sent once at its latest state`() {
        val tech = newTechIn(); val id = worker(tech)
        repeat(3) { patch("/v1/workers/$id", tech.token, mapOf("version" to version(tech, id), "employer_name" to "Employer $it")).expect(200) }
        val (all, _) = pullAll(tech.token)
        val rows = all.filter { it["entity"].asText() == "worker" }
        assertEquals(1, rows.size); assertEquals("Employer 2", rows[0]["data"]["employer_name"].asText())
    }

    @Test
    fun `a record that moves to another district leaves the phones of the one before and reaches those of the new one whole`() {
        val before = newTechIn(); val after = newTechIn(); val id = worker(before)
        post("/v1/workers/$id/dependants", before.token, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8)).expect(201)
        val old = pullAll(before.token).second; val new = pullAll(after.token).second
        put("/v1/workers/$id/case/district", before.token, mapOf("region_id" to after.region)).expect(403)
        put("/v1/workers/$id/case/district", superToken(), mapOf("region_id" to after.region)).expect(204)
        val gone = pullAll(before.token, old).first
        assertEquals(setOf("worker", "dependant"), gone.map { it["entity"].asText() }.toSet()); assertTrue(gone.all { it["op"].asText() == "delete" && it["data"] == null })
        val come = pullAll(after.token, new).first
        assertEquals(listOf(id.toString()), come.ids("worker")); assertEquals(1, come.ids("dependant").size); assertTrue(come.all { it["op"].asText() == "upsert" })
        assertTrue(pullAll(before.token).first.ids("worker").isEmpty(), "and a new phone there never hears of it")
    }

    @Test
    fun `payload has names and phones but no restricted fields`() {
        val tech = newTechIn(); val phone = randomPhone(); val name = uniqueName()
        val id = workerId(createWorker(tech, workerBody(name, phone, mapOf("social_category" to "bc", "aadhaar_no" to aadhaar(), "ration_card_no" to "WAP1234567"))))
        post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Fake Nominee", "relation" to "mother", "age" to 60, "bank_account" to "998877665544", "ifsc" to "SBIN0001234")).expect(201)
        val (all, _) = pullAll(tech.token)
        val w = all.first { it["entity"].asText() == "worker" && it["id"].asText() == id.toString() }
        assertEquals(name, w["data"]["full_name"].asText()); assertEquals(phone, w["data"]["phone"].asText())
        assertEquals(4, w["data"]["aadhaar_last4"].asText().length)
        val raw = mapper.writeValueAsString(all)
        listOf("social_category", "aadhaar_ref", "aadhaar_no", "ration_card", "998877665544", "bank_account", "dob", "address").forEach { assertFalse(raw.contains(it), "payload contains $it") }
        val nominee = all.first { it["entity"].asText() == "nominee" }
        assertEquals("Fake Nominee", nominee["data"]["full_name"].asText()); assertNull(nominee["data"]["phone"]); assertNull(nominee["data"]["bank_account"])
    }

    @Test
    fun `a tech never sees another region`() {
        val a = newTechIn(); val b = newTechIn()
        val wa = worker(a); val wb = worker(b)
        post("/v1/workers/$wb/dependants", b.token, mapOf("full_name" to "Fake Child B", "relation" to "son", "age" to 8)).expect(201)
        val (fromA, _) = pullAll(a.token); val (fromB, _) = pullAll(b.token)
        assertTrue(fromA.ids("worker").contains(wa.toString())); assertFalse(fromA.ids("worker").contains(wb.toString())); assertTrue(fromA.ids("dependant").isEmpty())
        assertTrue(fromB.ids("worker").contains(wb.toString())); assertFalse(fromB.ids("worker").contains(wa.toString())); assertEquals(1, fromB.ids("dependant").size)
        assertEquals(1, fromA.filter { it["entity"].asText() == "worker" }.size); assertEquals(1, fromB.filter { it["entity"].asText() == "worker" }.size)
        // sites are regional, reference rules are global
        assertTrue(fromA.ids("site").contains(a.fx.siteA.toString())); assertFalse(fromA.ids("site").contains(b.fx.siteA.toString()))
        assertEquals(fromA.ids("scheme").toSet(), fromB.ids("scheme").toSet())
        // roles other than field_tech are refused
        get("/v1/sync", hydToken()).expect(403); get("/v1/sync", null).expect(401)
    }

    @Test
    fun `soft deletes arrive as tombstones`() {
        val tech = newTechIn(); val id = worker(tech)
        post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8)).expect(201)
        val (_, cursor) = pullAll(tech.token)
        val dep = get("/v1/workers/$id/dependants", tech.token).expect(200).body()[0]["id"].asText()
        delete("/v1/workers/$id/dependants/$dep", tech.token, "reason" to "entered twice").expect(204)
        delete("/v1/workers/$id", tech.token, "reason" to "duplicate record").expect(204)
        val (delta, _) = pullAll(tech.token, cursor)
        val d = delta.first { it["entity"].asText() == "dependant" }; val w = delta.first { it["entity"].asText() == "worker" }
        listOf(d, w).forEach { assertEquals("delete", it["op"].asText()); assertTrue(it["data"] == null || it["data"].isNull); assertFalse(it["deleted_at"].isNull) }
        assertEquals(dep, d["id"].asText()); assertEquals(id.toString(), w["id"].asText())
    }

    @Test
    fun `every page writes one bulk-read audit entry without personal data`() {
        val tech = newTechIn(); repeat(3) { worker(tech) }
        val before = owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'sync.pull' AND actor_id = ?", Int::class.java, tech.fx.techId)!!
        get("/v1/sync", tech.token, "limit" to "2").expect(200)
        get("/v1/sync", tech.token, "limit" to "2").expect(200)
        assertEquals(before + 2, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'sync.pull' AND actor_id = ?", Int::class.java, tech.fx.techId))
        val detail = owner.queryForObject("SELECT detail::text FROM audit_log WHERE action = 'sync.pull' AND actor_id = ? ORDER BY id DESC LIMIT 1", String::class.java, tech.fx.techId)!!
        assertTrue(detail.contains("\"pii_rows\"") && detail.contains("\"count\"")); assertFalse(detail.contains("Fakeperson"))
    }

    @Test
    fun `bad cursors are refused and tampered cursors cannot widen the scope`() {
        val tech = newTechIn(); worker(tech)
        assertEquals("invalid_cursor", get("/v1/sync", tech.token, "since" to "not-a-cursor").expect(400).body()["code"].asText())
        assertEquals("invalid_cursor", get("/v1/sync", tech.token, "since" to java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("v1.-5.0".toByteArray())).expect(400).body()["code"].asText())
    }

    // ================================================================== the cursor never skips a row

    private val pullCursor = { token: String, since: String?, limit: Int ->
        (if (since == null) get("/v1/sync", token, "limit" to "$limit") else get("/v1/sync", token, "since" to since, "limit" to "$limit")).expect(200).body()
    }

    @Test
    fun `a transaction that committed late is not skipped, although a later one is already visible`() {
        val tech = newTechIn(); val w1 = worker(tech); val w2 = worker(tech)
        val (_, c0) = pullAll(tech.token)

        // A (lower cursor) stays open; B (higher cursor) commits first
        val a = ownerConnection().apply { autoCommit = false }
        try {
            a.prepareStatement("UPDATE worker SET employer_name = 'late writer' WHERE id = ?").use { it.setObject(1, w1); it.executeUpdate() }
            patch("/v1/workers/$w2", tech.token, mapOf("version" to version(tech, w2), "employer_name" to "early committer")).expect(200)
            val whileOpen = pullCursor(tech.token, c0, 100)
            assertEquals(0, whileOpen["changes"].size(), "B's row must wait: A is still running and holds a lower cursor")
            assertEquals(c0, whileOpen["next_cursor"].asText())
            a.commit()
        } finally { a.rollback(); a.close() }

        val after = pullCursor(tech.token, c0, 100)
        assertEquals(listOf(w1.toString(), w2.toString()), after["changes"].map { it["id"].asText() }, "both rows, in cursor order, nothing skipped")
    }

    @Test
    fun `a transaction with an older txid that writes its row last is not skipped either`() {
        val tech = newTechIn(); val w1 = worker(tech); val w2 = worker(tech)
        val (_, c0) = pullAll(tech.token)

        // X takes its transaction id FIRST but writes its change_log row LAST (higher cursor, lower txid)
        val x = ownerConnection().apply { autoCommit = false }
        try {
            x.createStatement().use { it.execute("SELECT pg_current_xact_id()") }
            patch("/v1/workers/$w2", tech.token, mapOf("version" to version(tech, w2), "employer_name" to "Y first")).expect(200)
            assertEquals(0, pullCursor(tech.token, c0, 100)["changes"].size())
            x.prepareStatement("UPDATE worker SET employer_name = 'X last' WHERE id = ?").use { it.setObject(1, w1); it.executeUpdate() }
            x.commit()
        } finally { x.rollback(); x.close() }

        // paging one row at a time: the cursor handed out after the first row must still lead to the second
        val p1 = pullCursor(tech.token, c0, 1)
        assertEquals(1, p1["changes"].size()); assertTrue(p1["has_more"].asBoolean())
        val p2 = pullCursor(tech.token, p1["next_cursor"].asText(), 1)
        assertEquals(setOf(w1.toString(), w2.toString()), (p1["changes"] + p2["changes"]).map { it["id"].asText() }.toSet())
        assertEquals(listOf(w1.toString()), p1["changes"].map { it["id"].asText() }, "X (older txid) is served before Y although its cursor is higher")
        assertFalse(p2["has_more"].asBoolean())
    }

    @Test
    fun `concurrent writers while a client pages never lose a row`() {
        val tech = newTechIn()
        val base = (1..6).map { worker(tech) }
        val (_, c0) = pullAll(tech.token)
        val seen = HashSet<String>()
        val pool = Executors.newFixedThreadPool(4); val start = CountDownLatch(1)
        val futures = base.map { id ->
            pool.submit {
                start.await()
                repeat(3) { n ->
                    val r = get("/v1/workers/$id", tech.token).body()
                    patch("/v1/workers/$id", tech.token, mapOf("version" to r["version"].asInt(), "employer_name" to "E$n")).status()
                }
            }
        }
        start.countDown()
        var cursor = c0
        while (futures.any { !it.isDone }) {      // page while the writers are running
            val page = pullCursor(tech.token, cursor, 3)
            page["changes"].forEach { seen.add(it["id"].asText()) }
            cursor = page["next_cursor"].asText()
        }
        futures.forEach { it.get(30, TimeUnit.SECONDS) }; pool.shutdown()
        val (rest, _) = pullAll(tech.token, cursor)
        rest.forEach { seen.add(it["id"].asText()) }
        assertEquals(base.map { it.toString() }.toSet(), seen)
        // every worker ends with the state the server holds
        base.forEach { id ->
            val (all, _) = pullAll(tech.token)
            assertEquals(version(tech, id), all.first { it["id"].asText() == id.toString() }["version"].asInt())
        }
    }
}
