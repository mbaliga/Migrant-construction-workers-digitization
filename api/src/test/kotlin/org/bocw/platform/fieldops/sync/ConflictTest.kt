package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.bocw.platform.identity.AdminDemo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConflictTest : SyncTestBase() {

    private fun workerToken(id: UUID) = jwt.issue(org.bocw.platform.common.AuthenticatedPrincipal(id, org.bocw.platform.common.Role.WORKER)).token

    private fun employer(id: UUID): String? = owner.queryForObject("SELECT employer_name FROM worker WHERE id = ?", String::class.java, id)

    // ================================================================== stale version => 409 + conflict row

    @Test
    fun `stale worker patch is a 409 with current version and a conflict row, and nothing is overwritten`() {
        val tech = newTechIn(); val id = worker(tech, mapOf("employer_name" to "Original"))
        val v = version(tech, id)
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "First writer")).expect(200)

        val r = patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Secret stale employer", "present_district" to "Warangal")).expect(409)
        assertEquals("application/problem+json", r.response.contentType); assertEquals("version_conflict", r.body()["code"].asText())
        assertEquals(v + 1, r.body()["current_version"].asInt()); assertNotNull(r.body()["request_id"])
        assertEquals("First writer", employer(id)); assertEquals(v + 1, version(tech, id))

        val rows = openConflicts(id)
        assertEquals(1, rows.size); val c = rows[0]
        assertEquals(r.body()["conflict_id"].asText(), c["id"].toString())
        assertEquals("worker", c["entity"]); assertEquals("open", c["status"]); assertEquals(v, c["base_version"]); assertEquals(v + 1, c["server_version"])
        assertEquals(tech.fx.techId, c["tech_id"]); assertEquals(tech.fx.deviceId, c["device_id"]); assertEquals(tech.fx.techId, c["submitted_by"]); assertEquals(tech.region, c["region_id"])
        assertEquals(listOf("employer_name", "present_district"), (c["patch_fields"] as java.sql.Array).array.let { (it as Array<*>).toList() })
        val enc = c["client_payload_enc"] as ByteArray
        assertFalse(String(enc, Charsets.ISO_8859_1).contains("Secret stale employer"), "the proposed patch is stored encrypted")
        assertEquals(1, auditCountFor("conflict.create", UUID.fromString(c["id"].toString())))
    }

    @Test
    fun `If-Match carries the version, a mismatch with the body is a 400 and a missing version is a 422`() {
        val tech = newTechIn(); val id = worker(tech); val v = version(tech, id)
        patchIfMatch("/v1/workers/$id", tech.token, "\"$v\"", mapOf("employer_name" to "Via header")).expect(200)
        assertEquals("Via header", employer(id))
        assertEquals("version_mismatch", patchIfMatch("/v1/workers/$id", tech.token, "\"${v + 1}\"", mapOf("version" to v, "employer_name" to "x")).expect(400).body()["code"].asText())
        assertEquals("invalid_if_match", patchIfMatch("/v1/workers/$id", tech.token, "abc", mapOf("employer_name" to "x")).expect(400).body()["code"].asText())
        assertEquals("version.required", patch("/v1/workers/$id", tech.token, mapOf("employer_name" to "x")).expect(422).body()["errors"][0]["code"].asText())
        // a stale If-Match is a conflict like any other
        val stale = patchIfMatch("/v1/workers/$id", tech.token, "W/\"$v\"", mapOf("employer_name" to "Stale")).expect(409).body()
        assertEquals(v + 1, stale["current_version"].asInt()); assertEquals("Via header", employer(id))
    }

    @Test
    fun `dependant nominee nominee-set and enrollment writes use the same check`() {
        val tech = newTechIn(); val id = worker(tech)
        // dependant
        val dep = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8)).expect(201).body()["dependant"]
        val dv = dep["version"].asInt(); val did = dep["id"].asText()
        patch("/v1/workers/$id/dependants/$did", tech.token, mapOf("version" to dv, "age" to 9)).expect(200)
        val c1 = patch("/v1/workers/$id/dependants/$did", tech.token, mapOf("version" to dv, "age" to 12)).expect(409).body()
        assertEquals(dv + 1, c1["current_version"].asInt()); assertNotNull(c1["conflict_id"])
        assertEquals("dependant", openConflicts(UUID.fromString(did))[0]["entity"])
        // nominee
        val nom = post("/v1/workers/$id/nominees", tech.token, mapOf("full_name" to "Fake Nominee", "relation" to "mother", "age" to 60)).expect(201).body()["nominee"]
        val nv = nom["version"].asInt(); val nid = nom["id"].asText()
        patch("/v1/workers/$id/nominees/$nid", tech.token, mapOf("version" to nv, "age" to 61)).expect(200)
        patch("/v1/workers/$id/nominees/$nid", tech.token, mapOf("version" to nv, "age" to 62)).expect(409)
        assertEquals(1, openConflicts(UUID.fromString(nid)).size)
        // nominee set (PUT replace-all): version is the set version
        val setV = get("/v1/workers/$id/nominees", tech.token).body()["version"].asInt()
        put("/v1/workers/$id/nominees", tech.token, mapOf("version" to setV, "nominees" to listOf(mapOf("full_name" to "Fake Replacement", "relation" to "mother", "age" to 60)))).expect(200)
        val stale = put("/v1/workers/$id/nominees", tech.token, mapOf("version" to setV, "nominees" to listOf(mapOf("full_name" to "Fake Stale", "relation" to "father", "age" to 60)))).expect(409).body()
        assertTrue(stale["current_version"].asInt() > setV)
        assertEquals("Fake Replacement", get("/v1/workers/$id/nominees", tech.token).body()["nominees"][0]["full_name"].asText())
        assertEquals("version.required", put("/v1/workers/$id/nominees", tech.token, mapOf("nominees" to emptyList<Any>())).expect(422).body()["errors"][0]["code"].asText())
        // enrollment
        val enr = post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201).body()["enrollment"]
        val ev = enr["version"].asInt(); val eid = enr["id"].asText()
        patch("/v1/enrollments/$eid", tech.token, mapOf("version" to ev, "application_no" to "APP-SY-" + UUID.randomUUID().toString().take(6))).expect(200)
        patch("/v1/enrollments/$eid", tech.token, mapOf("version" to ev, "declared_place" to "Hyderabad")).expect(409)
        assertEquals(1, openConflicts(UUID.fromString(eid)).size)
    }

    // ================================================================== no silent overwrite

    @Test
    fun `concurrent writers on one version - exactly one wins, every loser gets a 409 and a conflict row`() {
        val tech = newTechIn()
        repeat(4) { round ->
            val id = worker(tech); val base = version(tech, id)
            val writers = 6
            val pool = Executors.newFixedThreadPool(writers); val start = CountDownLatch(1)
            val ok = AtomicInteger(); val conflict = AtomicInteger(); val other = AtomicInteger()
            val winners = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val futures = (1..writers).map { w ->
                pool.submit {
                    start.await()
                    val value = "Writer-$round-$w"
                    when (patch("/v1/workers/$id", tech.token, mapOf("version" to base, "employer_name" to value)).status()) {
                        200 -> { ok.incrementAndGet(); winners.add(value) }
                        409 -> conflict.incrementAndGet()
                        else -> other.incrementAndGet()
                    }
                }
            }
            start.countDown(); futures.forEach { it.get(60, TimeUnit.SECONDS) }; pool.shutdown()
            assertEquals(1, ok.get(), "exactly one write is applied"); assertEquals(writers - 1, conflict.get()); assertEquals(0, other.get())
            assertEquals(base + 1, version(tech, id), "the version moved once")
            assertEquals(winners.single(), employer(id), "the stored value is the winner's: nobody overwrote it")
            assertEquals(writers - 1, openConflicts(id).size, "every loser left a review item")
        }
    }

    @Test
    fun `sequential read-modify-write chains never conflict, interleaved ones always do`() {
        val tech = newTechIn(); val id = worker(tech)
        var v = version(tech, id)
        repeat(5) { v = patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Step $it")).expect(200).body()["worker"]["version"].asInt() }
        assertEquals(0, openConflicts(id).size)
        // two clients start from the same version: the second one is stopped, its value never reaches the row
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Client one")).expect(200)
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Client two")).expect(409)
        assertEquals("Client one", employer(id))
    }

    // ================================================================== admin: list and resolve

    private fun hydTech() = newTechIn(AdminDemo.HYD)

    private fun conflictFor(tech: Tech, extra: Map<String, Any?> = mapOf("employer_name" to "Proposed by tech")): Pair<UUID, JsonNode> {
        val id = worker(tech); val v = version(tech, id)
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Server side")).expect(200)
        val c = patch("/v1/workers/$id", tech.token, mapOf("version" to v) + extra).expect(409).body()
        return id to c
    }

    @Test
    fun `admins list and read conflicts in their region only and the patch needs a reason`() {
        val tech = hydTech(); val (id, c) = conflictFor(tech)
        val cid = c["conflict_id"].asText()
        val hyd = hydToken(); val wgl = wglToken()
        val listed = get("/v1/admin/conflicts", hyd, "status" to "open", "entity" to "worker", "limit" to "200").expect(200).body()
        val item = listed["items"].first { it["id"].asText() == cid }
        assertEquals(id.toString(), item["entity_id"].asText()); assertEquals("open", item["status"].asText()); assertEquals(listOf("employer_name"), item["patch_fields"].map { it.asText() })
        assertFalse(listed.toString().contains("Proposed by tech"), "lists never carry values")
        assertTrue(get("/v1/admin/conflicts", wgl, "limit" to "200").expect(200).body()["items"].none { it["id"].asText() == cid }, "other region")
        get("/v1/admin/conflicts/$cid", wgl).expect(404)
        val masked = get("/v1/admin/conflicts/$cid", hyd).expect(200).body()
        assertTrue(masked["masked"].asBoolean()); assertTrue(masked.path("proposed_patch").isMissingNode || masked["proposed_patch"].isNull); assertEquals(c["current_version"].asInt(), masked["current_version"].asInt())
        val full = get("/v1/admin/conflicts/$cid", hyd, "reason" to "review stale edit").expect(200).body()
        assertEquals("Proposed by tech", full["proposed_patch"]["employer_name"].asText())
        assertTrue(auditCountFor("conflict.read", UUID.fromString(cid)) >= 2)
        // a tech and a worker cannot use the admin endpoints
        get("/v1/admin/conflicts", tech.token).expect(403)
        post("/v1/admin/conflicts/$cid/resolve", tech.token, mapOf("resolution" to "keep_server")).expect(403)
    }

    @Test
    fun `resolve keep_server leaves the record alone`() {
        val tech = hydTech(); val (id, c) = conflictFor(tech); val cid = c["conflict_id"].asText()
        val before = version(tech, id)
        val r = post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "keep_server")).expect(200).body()
        assertEquals("resolved", r["conflict"]["status"].asText()); assertEquals("keep_server", r["conflict"]["resolution"].asText()); assertTrue(r.path("applied_version").isMissingNode || r["applied_version"].isNull)
        assertEquals("Server side", employer(id)); assertEquals(before, version(tech, id))
        assertEquals(1, auditCountFor("conflict.resolve", UUID.fromString(cid)))
        assertEquals("already_resolved", post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "keep_server")).expect(409).body()["code"].asText())
        assertEquals(0, get("/v1/admin/conflicts", hydToken(), "status" to "open", "limit" to "200").body()["items"].count { it["id"].asText() == cid })
    }

    @Test
    fun `resolve apply_client applies the proposed patch, and never over something newer`() {
        val tech = hydTech(); val (id, c) = conflictFor(tech, mapOf("employer_name" to "Proposed by tech", "bank_account" to "123456789012")); val cid = c["conflict_id"].asText()
        val before = version(tech, id)
        val shown = get("/v1/admin/conflicts/$cid", hydToken(), "reason" to "decide").expect(200).body()
        assertEquals("Server side", shown["current_values"]["employer_name"].asText()); assertFalse(shown["changed_since"].asBoolean())
        assertTrue(shown["proposed_patch"]["bank_account"].asText().endsWith("9012")); assertFalse(shown.toString().contains("123456789012"))
        val item = get("/v1/admin/conflicts", hydToken(), "status" to "open", "limit" to "200").expect(200).body()["items"].first { it["id"].asText() == cid }
        assertEquals(id.toString(), item["worker_id"].asText()); assertTrue(item["worker_name"].asText().contains("***")); assertNotNull(item["tech_code"])
        // changed again after the collision: the old change is not put on top
        patch("/v1/workers/$id", tech.token, mapOf("version" to before, "present_district" to "Nalgonda")).expect(200)
        assertTrue(get("/v1/admin/conflicts/$cid", hydToken(), "reason" to "decide").expect(200).body()["changed_since"].asBoolean())
        assertEquals("changed_since", post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "apply_client")).expect(409).body()["code"].asText())
        assertEquals("Server side", employer(id))
        owner.update("UPDATE conflict_review SET server_version = ? WHERE id = ?::uuid", before + 1, cid)
        val r = post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "apply_client")).expect(200).body()
        assertEquals("Proposed by tech", employer(id)); assertEquals(before + 2, r["applied_version"].asInt()); assertEquals(before + 2, version(tech, id))
        assertEquals("Nalgonda", get("/v1/workers/$id", tech.token).body()["present_district"].asText())
        assertEquals("resolved", r["conflict"]["status"].asText())
        // the coordinator wrote through the field-tech write path under a scoped capability, NOT as a fake field tech: the audit row names the admin
        val hydAdmin = org.bocw.platform.identity.DevAdminSeeder.demoId("admin:hyd@demo.bocw.example")
        val row = owner.queryForMap(
            "SELECT actor_type, actor_id, actor_role, detail->>'via' AS via FROM audit_log WHERE action = 'worker.update' AND entity_id = ? ORDER BY id DESC LIMIT 1", id,
        )
        assertEquals("admin", row["actor_type"]); assertEquals(hydAdmin, row["actor_id"]); assertEquals("district_coordinator", row["actor_role"])
        assertEquals("conflict_resolution", row["via"])
    }

    @Test
    fun `a worker is told and saves again, and what a tech saves again is settled`() {
        val tech = hydTech(); val id = worker(tech); val v = version(tech, id); val own = workerToken(id)
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "present_address" to "House 1")).expect(200)
        val told = patch("/v1/workers/$id", own, mapOf("version" to v, "present_address" to "House 2")).expect(409).body()
        assertEquals("version_conflict", told["code"].asText()); assertEquals(v + 1, told["current_version"].asInt()); assertEquals(0, openConflicts(id).size)
        patch("/v1/workers/$id", own, mapOf("version" to v + 1, "present_address" to "House 2")).expect(200)
        // a tech: the same field saved again settles it, another field does not
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Old")).expect(409)
        patch("/v1/workers/$id", tech.token, mapOf("version" to v + 2, "trade" to "plumber")).expect(200)
        assertEquals("open", openConflicts(id).single()["status"])
        patch("/v1/workers/$id", tech.token, mapOf("version" to v + 3, "employer_name" to "New")).expect(200)
        assertEquals("superseded", openConflicts(id).single()["resolution"]); assertEquals("New", employer(id))
    }

    @Test
    fun `resolve merge applies the merged patch instead`() {
        val tech = hydTech(); val (id, c) = conflictFor(tech); val cid = c["conflict_id"].asText()
        post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "merge")).expect(422)
        post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "bogus")).expect(422)
        post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "merge", "merged_patch" to mapOf("version" to 1, "employer_name" to "x"))).expect(422)
        post("/v1/admin/conflicts/$cid/resolve", wglToken(), mapOf("resolution" to "keep_server")).expect(404)
        // an invalid merge rolls back: the item stays open and nothing was written
        post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "merge", "merged_patch" to mapOf("phone" to "12", "employer_name" to "never"))).expect(422)
        assertEquals("Server side", employer(id))
        assertEquals("open", owner.queryForObject("SELECT status FROM conflict_review WHERE id = ?::uuid", String::class.java, cid))
        val r = post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "merge", "merged_patch" to mapOf("employer_name" to "Merged value", "present_district" to "Karimnagar"))).expect(200).body()
        assertEquals("Merged value", employer(id)); assertEquals("merge", r["conflict"]["resolution"].asText())
        assertNotNull(owner.queryForObject("SELECT resolved_patch_enc FROM conflict_review WHERE id = ?::uuid", ByteArray::class.java, cid))
    }

    @Test
    fun `a conflict on a dependant is resolved through the dependant rules`() {
        val tech = hydTech(); val id = worker(tech)
        val dep = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8)).expect(201).body()["dependant"]
        val v = dep["version"].asInt(); val did = dep["id"].asText()
        patch("/v1/workers/$id/dependants/$did", tech.token, mapOf("version" to v, "age" to 9)).expect(200)
        val cid = patch("/v1/workers/$id/dependants/$did", tech.token, mapOf("version" to v, "school_class" to "3", "is_student" to true)).expect(409).body()["conflict_id"].asText()
        post("/v1/admin/conflicts/$cid/resolve", hydToken(), mapOf("resolution" to "apply_client")).expect(200)
        val now = get("/v1/workers/$id/dependants", tech.token).body()[0]
        assertEquals("3", now["school_class"].asText()); assertEquals(v + 2, now["version"].asInt())
    }
}
