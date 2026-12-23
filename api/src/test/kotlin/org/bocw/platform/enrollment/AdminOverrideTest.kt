package org.bocw.platform.enrollment

import java.sql.SQLException
import java.util.UUID
import org.bocw.platform.identity.AdminDemo
import org.bocw.platform.identity.DevAdminSeeder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders

/** Plan §6.3: office add / override of worker records with a reason, provenance and conflict review. All data is fake. */
class AdminOverrideTest : EnrollmentTestBase() {
    private val why = "Paper form re-checked at the district office"

    private fun send(method: HttpMethod, path: String, token: String, body: Any, ifMatch: String? = null): MvcResult {
        val b = MockMvcRequestBuilders.request(method, path).contentType(MediaType.APPLICATION_JSON).header("Authorization", "Bearer $token")
            .content(mapper.writeValueAsString(body))
        ifMatch?.let { b.header("If-Match", it) }
        return mvc.perform(b).andReturn()
    }

    private fun source(table: String, id: UUID): String = owner.queryForObject("SELECT record_source FROM $table WHERE id = ?", String::class.java, id)!!
    private fun overrides(entityId: UUID) = owner.queryForList("SELECT * FROM record_override WHERE entity_id = ? ORDER BY at, id", entityId)

    private fun adminCreate(token: String, region: UUID, extra: Map<String, Any?> = emptyMap()) =
        send(HttpMethod.POST, "/v1/admin/workers", token, workerBody(extra = mapOf("region_id" to region.toString(), "reason" to why) + extra))

    @Test
    fun `admins with override_worker add a worker through the tech path, stamped admin_direct with a reason row`() {
        val r = adminCreate(stateToken(), AdminDemo.HYD).expect(201)
        val id = UUID.fromString(r.body()["worker"]["id"].asText())
        assertEquals("admin_direct", source("worker", id))
        val rows = overrides(id)
        assertEquals(1, rows.size)
        assertEquals(r.response.getHeader("X-Record-Override"), rows[0]["id"].toString())
        assertEquals("create", rows[0]["kind"]); assertEquals("state_admin", rows[0]["actor_role"]); assertEquals(why, rows[0]["reason"])
        val fields = (rows[0]["fields"] as java.sql.Array).array as Array<*>
        assertTrue("full_name" in fields && "phone" in fields); assertFalse("region_id" in fields); assertFalse("reason" in fields)
        // names only: no value of the body is stored in the override row
        assertFalse(rows[0].values.any { it is String && (it.startsWith("Fakeperson") || it.startsWith("+91")) })
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'worker.create' AND entity_id = ? AND reason = ? AND detail->>'source' = 'admin_direct'",
            Int::class.java, id, why))
        // the history endpoint lists it
        val hist = get("/v1/admin/workers/$id/overrides", superToken()).expect(200).body()
        assertEquals(1, hist.size()); assertEquals("create", hist[0]["kind"].asText())
        // the same validation and dedupe as the tech path
        assertTrue(problemFields(adminCreate(superToken(), AdminDemo.HYD, mapOf("phone" to "12")).expect(422)).any { it.first.endsWith("phone") })
        val phone = randomPhone(); adminCreate(superToken(), AdminDemo.HYD, mapOf("phone" to phone)).expect(201)
        adminCreate(superToken(), AdminDemo.HYD, mapOf("phone" to phone)).expect(409)
    }

    @Test
    fun `reason, region and permission rules`() {
        val noReason = send(HttpMethod.POST, "/v1/admin/workers", superToken(), workerBody(extra = mapOf("region_id" to AdminDemo.HYD.toString())))
        assertEquals(listOf("reason" to "reason.required"), problemFields(noReason.expect(422)))
        val short = send(HttpMethod.POST, "/v1/admin/workers", superToken(), workerBody(extra = mapOf("region_id" to AdminDemo.HYD.toString(), "reason" to "typo")))
        assertEquals(listOf("reason" to "reason.too_short"), problemFields(short.expect(422)))
        val noRegion = send(HttpMethod.POST, "/v1/admin/workers", superToken(), workerBody(extra = mapOf("reason" to why)))
        assertEquals(listOf("region_id" to "region_id.required"), problemFields(noRegion.expect(422)))
        // a district coordinator lacks the permission by default; a field tech never reaches /v1/admin
        assertEquals("permission_required", adminCreate(hydToken(), AdminDemo.HYD).expect(403).body()["code"].asText())
        adminCreate(newTechIn().token, AdminDemo.HYD).expect(403)
        // a state admin cannot use the plain tech endpoints to write (capability check)
        post("/v1/workers", stateToken(), workerBody()).expect(403)

        // granted per user in admin_user.perms
        val hydId = DevAdminSeeder.demoId("admin:hyd@demo.bocw.example")
        val original = owner.queryForObject("SELECT perms::text FROM admin_user WHERE id = ?", String::class.java, hydId)
        owner.update("UPDATE admin_user SET perms = array_append(perms, 'override_worker') WHERE id = ?", hydId)
        try {
            val hyd = hydToken()
            val id = UUID.fromString(adminCreate(hyd, AdminDemo.HYD).expect(201).body()["worker"]["id"].asText())
            assertEquals("district_coordinator", overrides(id)[0]["actor_role"])
            assertEquals("region_not_permitted", adminCreate(hyd, AdminDemo.WGL).expect(403).body()["code"].asText())
        } finally {
            owner.update("UPDATE admin_user SET perms = ?::text[] WHERE id = ?", original, hydId)
        }
    }

    @Test
    fun `an override needs If-Match, never auto-wins and is stamped admin_override`() {
        val tech = newTechIn(AdminDemo.HYD); val id = workerId(createWorker(tech))
        assertEquals("tech_typed", source("worker", id))
        val v = version(tech, id)
        val path = "/v1/admin/workers/$id"
        assertEquals("if_match_required", send(HttpMethod.PATCH, path, stateToken(), mapOf("employer_name" to "Fake Builders", "reason" to why)).expect(428).body()["code"].asText())

        val ok = send(HttpMethod.PATCH, path, stateToken(), mapOf("employer_name" to "Fake Builders", "reason" to why), ifMatch = "\"$v\"").expect(200)
        assertEquals(v + 1, ok.body()["worker"]["version"].asInt())
        assertEquals("admin_override", source("worker", id))
        val row = overrides(id).single()
        assertEquals("override", row["kind"]); assertEquals(v, row["base_version"]); assertEquals(v + 1, row["new_version"])
        assertEquals(listOf("employer_name"), ((row["fields"] as java.sql.Array).array as Array<*>).toList())
        assertEquals(1, auditCountFor("worker.override", id))

        // stale: 409 with a conflict review item, nothing overwritten, no override row
        val stale = send(HttpMethod.PATCH, path, stateToken(), mapOf("employer_name" to "Stale office edit", "reason" to why), ifMatch = "\"$v\"").expect(409).body()
        assertEquals("version_conflict", stale["code"].asText()); assertNotNull(stale["conflict_id"])
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM conflict_review WHERE entity_id = ? AND status = 'open'", Int::class.java, id))
        assertEquals("Fake Builders", owner.queryForObject("SELECT employer_name FROM worker WHERE id = ?", String::class.java, id))
        assertEquals(1, overrides(id).size)

        // the tech's later edit is tech_typed again; a coordinator of another district cannot see the record
        patch("/v1/workers/$id", tech.token, mapOf("version" to v + 1, "employer_name" to "Tech again")).expect(200)
        assertEquals("tech_typed", source("worker", id))
        send(HttpMethod.PATCH, path, superToken(), mapOf("employer_name" to "x", "reason" to why), ifMatch = "\"${v + 2}\"").expect(200)
    }

    @Test
    fun `dependants, nominees and enrollments follow the same pattern`() {
        val tech = newTechIn(AdminDemo.HYD); val id = workerId(createWorker(tech)); giveConsents(tech, id)
        val sup = superToken()
        val dep = send(HttpMethod.POST, "/v1/admin/workers/$id/dependants", sup, mapOf("full_name" to "Fake Child", "relation" to "son", "age" to 8, "reason" to why)).expect(201)
        val depId = UUID.fromString(dep.body()["dependant"]["id"].asText())
        assertEquals("admin_direct", source("dependant", depId)); assertNotNull(dep.response.getHeader("X-Record-Override"))
        send(HttpMethod.PATCH, "/v1/admin/workers/$id/dependants/$depId", sup, mapOf("age" to 9, "reason" to why)).expect(428)
        send(HttpMethod.PATCH, "/v1/admin/workers/$id/dependants/$depId", sup, mapOf("age" to 9, "reason" to why), "\"1\"").expect(200)
        assertEquals("admin_override", source("dependant", depId))

        val nom = send(HttpMethod.POST, "/v1/admin/workers/$id/nominees", sup, mapOf("full_name" to "Fake Nominee", "relation" to "mother", "age" to 60, "reason" to why)).expect(201)
        val nomId = UUID.fromString(nom.body()["nominee"]["id"].asText())
        assertEquals("admin_direct", source("nominee", nomId))
        send(HttpMethod.PATCH, "/v1/admin/workers/$id/nominees/$nomId", sup, mapOf("age" to 61, "reason" to why), "\"1\"").expect(200)
        assertEquals("admin_override", source("nominee", nomId))

        val en = send(HttpMethod.POST, "/v1/admin/workers/$id/enrollments", sup, mapOf("membership_term" to "1y", "reason" to why)).expect(201)
        val enId = UUID.fromString(en.body()["enrollment"]["id"].asText())
        assertEquals("admin_direct", source("enrollment", enId))
        send(HttpMethod.PATCH, "/v1/admin/enrollments/$enId", sup, mapOf("registration_no" to "R-FAKE-1", "reason" to why), "\"1\"").expect(200)
        assertEquals("admin_override", source("enrollment", enId))

        val kinds = owner.queryForList("SELECT entity || ':' || kind FROM record_override WHERE worker_id = ? ORDER BY at, id", String::class.java, id)
        assertEquals(listOf("dependant:create", "dependant:override", "nominee:create", "nominee:override", "enrollment:create", "enrollment:override"), kinds)
        assertEquals(6, get("/v1/admin/workers/$id/overrides", sup).expect(200).body().size())
    }

    @Test
    fun `record_override is append only, region scoped, and erasure redacts the reason`() {
        val r = adminCreate(superToken(), AdminDemo.HYD).expect(201)
        val id = UUID.fromString(r.body()["worker"]["id"].asText())
        appConnection().use { c ->
            for (sql in listOf("UPDATE record_override SET reason = 'changed reason text'", "DELETE FROM record_override", "TRUNCATE record_override")) {
                val e = assertThrows(SQLException::class.java) { c.createStatement().use { it.execute(sql) } }
                assertEquals("42501", e.sqlState, sql)
            }
        }
        assertThrows(Exception::class.java) { owner.update("UPDATE record_override SET reason = 'changed by owner' WHERE worker_id = ?", id) }
        // a coordinator of another district cannot read the history
        assertEquals("worker_not_found", get("/v1/admin/workers/$id/overrides", wglToken()).expect(404).body()["code"].asText())
        assertEquals(1, get("/v1/admin/workers/$id/overrides", hydToken()).expect(200).body().size(), "reading the history needs no override permission")

        twoChecks(id)
        post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "DPDP erasure request 77")).expect(200)
        val row = overrides(id).single()
        assertEquals("redacted: worker erased", row["reason"]); assertNotNull(row["redacted_at"])
    }

    @Test
    fun `V72 backfills and defaults record_source`() {
        val tech = newTechIn()
        val id = workerId(createWorker(tech))
        assertEquals("tech_typed", source("worker", id))
        val e = assertThrows(Exception::class.java) { owner.update("UPDATE worker SET record_source = 'guess' WHERE id = ?", id) }
        assertTrue(e.message!!.contains("record_source"))
        val constraints = owner.queryForList("SELECT conname FROM pg_constraint WHERE conname LIKE '%record_source_ck' ORDER BY conname", String::class.java)
        assertEquals(listOf("dependant_record_source_ck", "enrollment_record_source_ck", "nominee_record_source_ck", "worker_record_source_ck"), constraints)
    }
}
