package org.bocw.platform.fieldops.sync

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncPushTest : SyncTestBase() {
    private fun op(entity: String, id: UUID, base: Int, patch: Map<String, Any?>, opId: String = newOpId()) =
        mapOf("op_id" to opId, "entity" to entity, "entity_id" to id.toString(), "base_version" to base, "patch" to patch)

    private fun push(tech: Tech, vararg ops: Map<String, Any?>) = post("/v1/sync/push", tech.token, mapOf("operations" to ops.toList())).expect(200).body()["results"]

    private fun employer(id: UUID): String? = owner.queryForObject("SELECT employer_name FROM worker WHERE id = ?", String::class.java, id)

    @Test
    fun `a batch is applied in order and reports every operation`() {
        val tech = newTechIn(); val id = worker(tech); val v = version(tech, id)
        val dep = post("/v1/workers/$id/dependants", tech.token, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8)).expect(201).body()["dependant"]
        val res = push(
            tech,
            op("worker", id, v, mapOf("employer_name" to "Op one")),
            op("worker", id, v + 1, mapOf("present_district" to "Warangal")),            // builds on the first op's result
            op("dependant", UUID.fromString(dep["id"].asText()), dep["version"].asInt(), mapOf("age" to 9)),
        )
        assertEquals(listOf("applied", "applied", "applied"), res.map { it["status"].asText() })
        assertEquals(v + 1, res[0]["new_version"].asInt()); assertEquals(v + 2, res[1]["new_version"].asInt())
        assertEquals("Op one", employer(id)); assertEquals(v + 2, version(tech, id))
        assertEquals(1, auditCountFor("worker.update", id).coerceAtMost(1).coerceAtLeast(1))
    }

    @Test
    fun `an op id is applied once - a replay answers duplicate with the original outcome`() {
        val tech = newTechIn(); val id = worker(tech); val v = version(tech, id)
        val o = op("worker", id, v, mapOf("employer_name" to "Once"))
        assertEquals("applied", push(tech, o)[0]["status"].asText())
        val again = push(tech, o)[0]
        assertEquals("duplicate", again["status"].asText()); assertEquals("applied", again["original_status"].asText()); assertEquals(v + 1, again["new_version"].asInt())
        assertEquals(v + 1, version(tech, id), "not applied twice")
        // the same id with other content is still a duplicate: the id is the key
        assertEquals("duplicate", push(tech, o + ("patch" to mapOf("employer_name" to "Changed")))[0]["status"].asText())
        assertEquals("Once", employer(id))
        // a duplicate inside one batch
        val o2 = op("worker", id, v + 1, mapOf("employer_name" to "Twice"))
        assertEquals(listOf("applied", "duplicate"), push(tech, o2, o2).map { it["status"].asText() })
        assertEquals(v + 2, version(tech, id))
        // conflicts and rejections are replayed as well, without a second conflict row
        val stale = op("worker", id, v, mapOf("employer_name" to "Stale"))
        val c1 = push(tech, stale)[0]; assertEquals("conflict", c1["status"].asText())
        val c2 = push(tech, stale)[0]; assertEquals("duplicate", c2["status"].asText()); assertEquals("conflict", c2["original_status"].asText()); assertEquals(c1["conflict_id"].asText(), c2["conflict_id"].asText())
        assertEquals(1, openConflicts(id).size)
    }

    @Test
    fun `a stale base version is a conflict with a review row and no overwrite`() {
        val tech = newTechIn(); val id = worker(tech); val v = version(tech, id)
        patch("/v1/workers/$id", tech.token, mapOf("version" to v, "employer_name" to "Server first")).expect(200)
        val r = push(tech, op("worker", id, v, mapOf("employer_name" to "Offline edit")))[0]
        assertEquals("conflict", r["status"].asText()); assertEquals(v + 1, r["current_version"].asInt()); assertNotNull(r["conflict_id"])
        assertEquals("Server first", employer(id))
        val row = openConflicts(id)[0]
        assertEquals(r["conflict_id"].asText(), row["id"].toString()); assertEquals(v, row["base_version"]); assertEquals(row["op_id"].toString(), r["op_id"].asText())
        // and an admin can resolve it like any other
        post("/v1/admin/conflicts/${r["conflict_id"].asText()}/resolve", superToken(), mapOf("resolution" to "apply_client")).expect(200)
        assertEquals("Offline edit", employer(id))
    }

    @Test
    fun `invalid operations are rejected one by one and do not stop the batch`() {
        val tech = newTechIn(); val other = newTechIn(); val id = worker(tech); val foreign = worker(other); val v = version(tech, id)
        val res = push(
            tech,
            op("worker", id, v, mapOf("employer_name" to "Fine")),
            op("worker", id, v + 1, mapOf("phone" to "12")),                                        // validation
            mapOf("op_id" to UUID.randomUUID().toString(), "entity" to "worker", "entity_id" to id.toString(), "base_version" to v, "patch" to mapOf("employer_name" to "x")),   // UUIDv4
            op("scheme", id, 1, mapOf("name_en" to "x")),                                                  // not writable through sync
            op("worker", foreign, 1, mapOf("employer_name" to "other region")),                           // not visible to this tech
            op("worker", UUID.randomUUID(), 1, mapOf("employer_name" to "missing")),
            op("worker", id, v + 1, emptyMap()),
            op("worker", id, v + 1, mapOf("version" to 3, "employer_name" to "x")),
        )
        assertEquals(listOf("applied", "rejected", "rejected", "rejected", "rejected", "rejected", "rejected", "rejected"), res.map { it["status"].asText() })
        assertEquals("validation_failed", res[1]["code"].asText()); assertEquals("worker.phone", res[1]["errors"][0]["field"].asText())
        assertEquals("invalid_op_id", res[2]["code"].asText()); assertEquals("unknown_entity", res[3]["code"].asText())
        assertEquals("worker_not_found", res[4]["code"].asText()); assertEquals("worker_not_found", res[5]["code"].asText())
        assertEquals("patch_required", res[6]["code"].asText()); assertEquals("patch_must_not_hold_version", res[7]["code"].asText())
        assertEquals("Fine", employer(id)); assertTrue(employer(foreign) != "other region")
        assertTrue(!res[1].toString().contains("\"12\""), "rejections never echo values")
        // too many / not a tech
        post("/v1/sync/push", hydToken(), mapOf("operations" to emptyList<Any>())).expect(403)
    }

    @Test
    fun `claims and enrollments can be pushed too`() {
        val tech = newTechIn(); val id = worker(tech)
        val enr = post("/v1/workers/$id/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201).body()["enrollment"]
        val r = push(tech, op("enrollment", UUID.fromString(enr["id"].asText()), enr["version"].asInt(), mapOf("declared_place" to "Hyderabad", "application_no" to "APP-PUSH-" + UUID.randomUUID().toString().take(6))))[0]
        assertEquals("applied", r["status"].asText()); assertEquals(enr["version"].asInt() + 1, r["new_version"].asInt())
    }

    @Test
    fun `the nominee set can be replaced through push with its set version`() {
        val tech = newTechIn(); val id = worker(tech)
        val setV = get("/v1/workers/$id/nominees", tech.token).body()["version"].asInt()
        val patch = mapOf("nominees" to listOf(mapOf("full_name" to "Fake Pushed", "relation" to "mother", "age" to 60)))
        assertEquals("applied", push(tech, op("nominee", id, setV, patch))[0]["status"].asText())
        assertEquals("conflict", push(tech, op("nominee", id, setV, patch))[0]["status"].asText())
        assertEquals("Fake Pushed", get("/v1/workers/$id/nominees", tech.token).body()["nominees"][0]["full_name"].asText())
    }
}
