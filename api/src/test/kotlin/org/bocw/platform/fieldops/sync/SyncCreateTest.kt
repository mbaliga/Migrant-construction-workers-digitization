package org.bocw.platform.fieldops.sync

import java.util.UUID
import org.bocw.shared.id.Uuid7
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Plan §6.4: offline creates through /v1/sync/push with tablet-generated UUIDv7 ids. */
class SyncCreateTest : SyncTestBase() {
    private fun newId(): UUID = UUID.fromString(Uuid7.generate())

    private fun create(entity: String, id: UUID, data: Map<String, Any?>, workerId: UUID? = null, opId: String = newOpId()) =
        linkedMapOf<String, Any?>("op_id" to opId, "op" to "create", "entity" to entity, "entity_id" to id.toString(), "data" to data)
            .also { m -> workerId?.let { m["worker_id"] = it.toString() } }

    private fun push(tech: Tech, vararg ops: Map<String, Any?>) = post("/v1/sync/push", tech.token, mapOf("operations" to ops.toList())).expect(200).body()["results"]

    private fun source(table: String, id: UUID): String = owner.queryForObject("SELECT record_source FROM $table WHERE id = ?", String::class.java, id)!!

    private fun consentData(purpose: String) = mapOf("purpose" to purpose, "notice_version" to "v1", "language" to "te", "method" to "thumbprint_on_form")

    @Test
    fun `a worker, consents, a dependant and a nominee are created offline in one batch with the tablet's ids`() {
        val tech = newTechIn()
        val w = newId(); val dep = newId(); val nom = newId(); val c1 = newId(); val c2 = newId()
        val res = push(
            tech,
            create("worker", w, workerBody()),
            create("consent", c1, consentData("enrollment"), w),
            create("consent", c2, consentData("benefit_tracking"), w),
            create("dependant", dep, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8), w),
            create("nominee", nom, mapOf("full_name" to "Fake Nominee", "relation" to "mother", "age" to 60), w),
        )
        assertEquals(List(5) { "applied" }, res.map { it["status"].asText() }, res.toString())
        assertEquals(w.toString(), res[0]["entity_id"].asText()); assertEquals(1, res[0]["new_version"].asInt())
        assertEquals(dep.toString(), res[3]["entity_id"].asText()); assertEquals(nom.toString(), res[4]["entity_id"].asText())
        assertEquals("tech_typed", source("worker", w)); assertEquals("tech_typed", source("dependant", dep)); assertEquals("tech_typed", source("nominee", nom))
        assertEquals(tech.region, owner.queryForObject("SELECT region_id FROM worker WHERE id = ?", UUID::class.java, w))
        assertEquals(1, auditCountFor("worker.create", w))

        // the pull carries record_source; sites carry their geofence as GeoJSON
        val (all, _) = pullAll(tech.token)
        val pulled = all.first { it["entity"].asText() == "worker" && it["id"].asText() == w.toString() }
        assertEquals("tech_typed", pulled["data"]["record_source"].asText())
        assertEquals("tech_typed", all.first { it["id"].asText() == dep.toString() }["data"]["record_source"].asText())
        val site = all.first { it["entity"].asText() == "site" && it["id"].asText() == tech.fx.siteA.toString() }
        assertEquals("Polygon", site["data"]["geofence"]["type"].asText())
        assertEquals(5, site["data"]["geofence"]["coordinates"][0].size())
        assertTrue(all.any { it["entity"].asText() == "site" && it["id"].asText() == tech.fx.siteA.toString() })
    }

    @Test
    fun `creates are idempotent on the op id and on the entity id`() {
        val tech = newTechIn(); val w = newId()
        val op = create("worker", w, workerBody())
        assertEquals("applied", push(tech, op)[0]["status"].asText())
        val again = push(tech, op)[0]
        assertEquals("duplicate", again["status"].asText()); assertEquals("applied", again["original_status"].asText())
        // a new op id for the same record (lost response): duplicate with entity_exists, nothing written twice
        val other = push(tech, create("worker", w, workerBody()))[0]
        assertEquals("duplicate", other["status"].asText()); assertEquals("entity_exists", other["code"].asText()); assertEquals(1, other["new_version"].asInt())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM worker WHERE id = ?", Int::class.java, w))
        // a consent already on file: duplicate, already_recorded
        val c = push(tech, create("consent", newId(), consentData("enrollment"), w))[0]
        assertEquals("applied", c["status"].asText())
        val c2 = push(tech, create("consent", newId(), consentData("enrollment"), w))[0]
        assertEquals("duplicate", c2["status"].asText()); assertEquals("already_recorded", c2["code"].asText()); assertEquals(c["entity_id"].asText(), c2["entity_id"].asText())
    }

    @Test
    fun `bad creates are rejected one by one`() {
        val tech = newTechIn(); val other = newTechIn(); val foreign = worker(other)
        val res = push(
            tech,
            create("worker", UUID.randomUUID(), workerBody()),                                     // UUIDv4
            create("scheme", newId(), mapOf("name_en" to "x")),                                    // not creatable
            create("worker", newId(), emptyMap()),                                                 // no data
            create("worker", newId(), workerBody() + ("version" to 1)),
            create("dependant", newId(), mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8)),   // no worker_id
            create("worker", newId(), workerBody(phone = "12")),                                   // validation
            create("dependant", newId(), mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8), foreign),   // other region
            mapOf("op_id" to newOpId(), "op" to "upsert", "entity" to "worker", "entity_id" to newId().toString()),
        )
        assertEquals(List(8) { "rejected" }, res.map { it["status"].asText() }, res.toString())
        assertEquals(listOf("invalid_entity_id", "unknown_entity", "data_required", "data_must_not_hold_id_or_version", "worker_id_required"), res.take(5).map { it["code"].asText() })
        assertEquals("validation_failed", res[5]["code"].asText()); assertTrue(res[5]["errors"].any { it["field"].asText().endsWith("phone") })
        assertFalse(res[5].toString().contains("\"12\""), "never echoes values")
        assertEquals("unknown_op", res[7]["code"].asText())
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM dependant WHERE worker_id = ?", Int::class.java, foreign))
    }
}
