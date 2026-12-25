package org.bocw.platform.identity

import java.time.Instant
import java.util.UUID
import org.bocw.platform.common.AppProperties
import org.bocw.platform.enrollment.EnrollmentTestBase
import org.bocw.platform.enrollment.WorkerService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MvcResult

/** One mobile number for everybody, roles and people an admin manages, hiding a record, the three checks before one is deleted for good, and the steps for a worker who cannot answer. */
class AccessAndDeletionTest : EnrollmentTestBase() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var workers: WorkerService
    private val pin = "482159"

    @BeforeEach
    fun rightTime() { clock.now = Instant.now() }

    private fun roleId(name: String): String = get("/v1/admin/access/roles", superToken()).expect(200).body()["roles"].first { it["name"].asText() == name }["id"].asText()

    private fun addPerson(phone: String, role: String, vararg regions: UUID, name: String = "Fake Person"): UUID = UUID.fromString(
        post("/v1/admin/access/people", superToken(), mapOf("name" to name, "phone" to phone, "role_id" to role, "region_ids" to regions.map { it.toString() })).expect(201).body()["id"].asText(),
    )

    /** The clock stands still in tests: the next code has to be newer than the one before. */
    private fun later() { clock.now = clock.now.plusSeconds(1) }

    private fun code(phone: String): String {
        later()
        owner.update("UPDATE otp_challenge SET created_at = created_at - interval '2 hours'")         // the hourly limits have tests of their own
        post("/v1/auth/worker/otp/request", null, mapOf("phone" to phone)).expect(202)
        return MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
    }

    private fun verify(phone: String, app: String): MvcResult = post("/v1/auth/staff/verify", null, mapOf("phone" to phone, "code" to code(phone), "app" to app))

    private fun login(phone: String, app: String, pin: String = this.pin): MvcResult {
        val t = verify(phone, app).expect(200).body()
        val key = if (t["needs_key"].asBoolean()) mapOf("public_key" to b64(newEcKeyPair().public.encoded), "model" to "Pixel") else emptyMap()
        return post("/v1/auth/staff/login", null, mapOf("ticket" to t["ticket"].asText(), "pin" to pin) + key)
    }

    private fun token(phone: String, app: String) = login(phone, app).expect(200).body()["access_token"].asText()
    private fun version(kind: String, id: UUID) = get("/v1/admin/access/people", superToken()).expect(200).body().first { it["id"].asText() == "$id" }["version"].asInt()

    // ================================================================== one sign-in

    @Test
    fun `one number opens what an admin has granted and nothing else`() {
        val phone = randomPhone(); val region = newRegion()
        newWorker(phone, region)

        // a worker can install the staff app, and the right code still does not open it
        assertEquals("no_access", verify(phone, "field").expect(403).body()["code"].asText())
        assertEquals("no_access", verify(phone, "office").expect(403).body()["code"].asText())

        // the admin grants field work: the same number now opens both apps
        val tech = addPerson(phone, roleId("Field tech"), region)
        val t = verify(phone, "field").expect(200).body()
        assertEquals("create", t["pin"].asText()); assertTrue(t["needs_key"].asBoolean())
        val body = mapOf("ticket" to t["ticket"].asText(), "public_key" to b64(newEcKeyPair().public.encoded))
        assertEquals("key_needed", post("/v1/auth/staff/login", null, body - "public_key" + ("pin" to pin)).expect(400).body()["code"].asText())
        assertEquals("weak_pin", post("/v1/auth/staff/login", null, body + ("pin" to "123123")).expect(400).body()["code"].asText())
        val s = post("/v1/auth/staff/login", null, body + ("pin" to pin)).expect(200).body()
        assertEquals("field_tech", s["role"].asText()); assertNotNull(s["device_id"]); assertNotNull(s["employee_code"])
        assertEquals("$tech", get("/v1/auth/me", s["access_token"].asText()).expect(200).body()["sub"].asText())
        post("/v1/auth/staff/login", null, body + ("pin" to pin)).expect(401)                       // a ticket works once
        later()
        assertEquals("worker", get("/v1/auth/me", workerLogin(phone)["access_token"].asText()).expect(200).body()["role"].asText())
        assertEquals("no_access", verify(phone, "office").expect(403).body()["code"].asText())      // field work is not office work

        // from the second time on the PIN is asked for, and a wrong one is refused
        assertEquals("enter", verify(phone, "field").expect(200).body()["pin"].asText())
        assertEquals("wrong_pin", login(phone, "field", "951753").expect(401).body()["code"].asText())

        // switched off: the phone stops at once, and the number opens the worker's side only
        val v = version("field", tech)
        patch("/v1/admin/access/people/field/$tech", superToken(), mapOf("version" to v, "active" to false)).expect(200)
        assertEquals("no_access", verify(phone, "field").expect(403).body()["code"].asText())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM device WHERE tech_id = ? AND revoked_at IS NOT NULL", Int::class.java, tech))
        later(); workerLogin(phone)
        // and on again
        patch("/v1/admin/access/people/field/$tech", superToken(), mapOf("version" to v + 1, "active" to true)).expect(200)
        login(phone, "field").expect(200)
    }

    @Test
    fun `a staff number without a worker's record gets a clear answer in the worker app, and only after the right code`() {
        val phone = randomPhone(); addPerson(phone, roleId("Field tech"), newRegion())
        val c = code(phone)
        assertEquals("invalid_otp", post("/v1/auth/worker/otp/verify", null, mapOf("phone" to phone, "code" to if (c == "000000") "000001" else "000000")).expect(401).body()["code"].asText())
        assertEquals("no_worker_record", post("/v1/auth/worker/otp/verify", null, mapOf("phone" to phone, "code" to c)).expect(403).body()["code"].asText())
    }

    @Test
    fun `five wrong PINs lock the number, and an admin lets a lost PIN be made again`() {
        val phone = randomPhone(); val id = addPerson(phone, roleId("Admin"))
        login(phone, "office").expect(200)
        repeat(5) { login(phone, "office", "951753").expect(401) }
        assertEquals("pin_locked", login(phone, "office").expect(403).body()["code"].asText())
        assertEquals("open", post("/v1/admin/access/people/office/$id/setup", superToken()).expect(200).body()["pin"].asText())
        assertEquals("create", verify(phone, "office").expect(200).body()["pin"].asText())
        assertEquals("super_admin", login(phone, "office", "730461").expect(200).body()["role"].asText())
        assertEquals("wrong_pin", login(phone, "office", pin).expect(401).body()["code"].asText())
        // nobody made a PIN in time
        val late = randomPhone(); addPerson(late, roleId("State office"), newRegion())
        owner.update("UPDATE staff_login SET setup_until = now() - interval '1 minute' WHERE pin_hash IS NULL AND setup_until IS NOT NULL AND set_at IS NULL")
        assertEquals("setup_closed", verify(late, "office").expect(403).body()["code"].asText())
    }

    @Test
    fun `a lost phone is signed out and its key opens nothing, and the same person goes on with another one`() {
        val phone = randomPhone(); val id = addPerson(phone, roleId("Field tech"), newRegion())
        val s = login(phone, "field").expect(200).body(); val old = UUID.fromString(s["device_id"].asText())
        assertNotNull(owner.queryForObject("SELECT last_seen_at FROM device WHERE id = ?", java.sql.Timestamp::class.java, old), "the page says when they were here")
        assertEquals(403, post("/v1/admin/access/people/field/$id/lost-phone", s["access_token"].asText()).status())
        post("/v1/admin/access/people/field/$id/lost-phone", superToken()).expect(200)
        assertNotNull(owner.queryForObject("SELECT revoked_at FROM device WHERE id = ?", java.sql.Timestamp::class.java, old))
        post("/v1/auth/refresh", null, mapOf("refresh_token" to s["refresh_token"].asText())).expect(401)
        val next = login(phone, "field").expect(200).body()                                          // same number, same PIN
        assertNotEquals("$old", next["device_id"].asText())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'staff.lost_phone' AND entity_id = ?", Int::class.java, id))
    }

    @Test
    fun `one number in the field and at the office is one phone and one PIN`() {
        val phone = randomPhone(); val field = addPerson(phone, roleId("Field tech"), newRegion()); val office = addPerson(phone, roleId("Admin"))
        val f = login(phone, "field").expect(200).body(); val o = login(phone, "office").expect(200).body()
        post("/v1/admin/access/people/office/$office/lost-phone", superToken()).expect(200)
        assertNotNull(owner.queryForObject("SELECT revoked_at FROM device WHERE id = ?::uuid", java.sql.Timestamp::class.java, f["device_id"].asText()))
        for (s in listOf(f, o)) post("/v1/auth/refresh", null, mapOf("refresh_token" to s["refresh_token"].asText())).expect(401)
        val again = login(phone, "office").expect(200).body()
        post("/v1/admin/access/people/field/$field/setup", superToken()).expect(200)
        post("/v1/auth/refresh", null, mapOf("refresh_token" to again["refresh_token"].asText())).expect(401)
    }

    @Test
    fun `a field tech who moves to another district while checked in can check in there`() {
        val here = fixture(); val there = newRegion()
        assertEquals(201, checkIn(here, payload(here, clock.now)).response.status)
        fun open() = owner.queryForObject("SELECT count(*) FROM shift WHERE tech_id = ? AND check_out_at IS NULL", Int::class.java, here.techId)
        val change = { version: Int, regions: List<UUID> -> patch("/v1/admin/access/people/field/${here.techId}", superToken(), mapOf("version" to version, "name" to "Fake Mover", "role_id" to roleId("Field tech"), "region_ids" to regions.map { "$it" }, "active" to true)) }
        change(version("field", here.techId), listOf(here.region)).expect(200); assertEquals(1, open(), "a new name ends no check-in")
        change(version("field", here.techId), listOf(there)).expect(200); assertEquals(0, open())
        val site = newSite(there, LAT_B, LNG_A); later()
        val r = checkIn(here, payload(here, clock.now, lat = LAT_B, site = site), token = techToken(here.techId, here.deviceId, there))
        assertEquals(201, r.response.status, r.response.contentAsString)
    }

    // ================================================================== roles and people

    @Test
    fun `an admin makes a role, gives it to somebody, and changes what they may do`() {
        val sup = superToken(); val region = newRegion(); val name = "Helpdesk ${UUID.randomUUID().toString().take(6)}"
        val r = post("/v1/admin/access/roles", sup, mapOf("name" to name, "base_role" to "district_coordinator", "perms" to listOf("view_pii"))).expect(201).body()
        val role = r["id"].asText()
        assertEquals("duplicate_name", post("/v1/admin/access/roles", sup, mapOf("name" to name.uppercase(), "base_role" to "field_tech")).expect(409).body()["code"].asText())
        post("/v1/admin/access/roles", sup, mapOf("name" to "Sneaky", "base_role" to "super_admin")).expect(422)
        for (p in listOf("manage_users", "view_audit")) post("/v1/admin/access/roles", sup, mapOf("name" to "Sneaky", "base_role" to "state_admin", "perms" to listOf(p))).expect(422)

        val phone = randomPhone(); val id = addPerson(phone, role, region)
        val tech = newTechIn(region); val worker = workerId(createWorker(tech))
        val t = token(phone, "office")
        get("/v1/workers/$worker", t).expect(200)
        get("/v1/workers/${workerId(createWorker(newTechIn()))}", t).expect(404)                                         // another district
        for (path in listOf("/v1/admin/access/roles", "/v1/admin/access/people")) get(path, t).expect(403)
        delete("/v1/workers/$worker", t, "reason" to "test").expect(403)
        post("/v1/workers/$worker/sign-in-code", t).expect(403)
        get("/v1/admin/workers/hidden", t).expect(403)

        // ticking "hide a record" takes effect with the next sign-in, and the open one ends
        patch("/v1/admin/access/roles/$role", sup, mapOf("version" to 1, "perms" to listOf("view_pii", "hide_worker"))).expect(200)
        assertEquals("version_conflict", patch("/v1/admin/access/roles/$role", sup, mapOf("version" to 1, "name" to "Old copy")).expect(409).body()["code"].asText())
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM refresh_token WHERE subject_id = ? AND revoked_at IS NULL", Int::class.java, id))
        delete("/v1/workers/$worker", token(phone, "office"), "reason" to "entered twice").expect(204)
        assertEquals("role_in_use", delete("/v1/admin/access/roles/$role", sup).expect(409).body()["code"].asText())
        assertEquals("role_built_in", delete("/v1/admin/access/roles/${roleId("Field tech")}", sup).expect(409).body()["code"].asText())
        patch("/v1/admin/access/people/office/$id", sup, mapOf("version" to version("office", id), "role_id" to roleId("District office"))).expect(200)
        delete("/v1/admin/access/roles/$role", sup).expect(204)
    }

    @Test
    fun `people - only the admin, no numbers shown, and nobody locks everybody out`() {
        val sup = superToken(); val phone = randomPhone(); val region = newRegion()
        val id = addPerson(phone, roleId("District office"), region)
        val list = get("/v1/admin/access/people", sup).expect(200)
        assertFalse(list.text().contains(phone.takeLast(10))); assertEquals(phone.takeLast(4), list.body().first { it["id"].asText() == "$id" }["phone"].asText())
        assertEquals("duplicate_phone", post("/v1/admin/access/people", sup, mapOf("name" to "Twice", "phone" to phone, "role_id" to roleId("State office"), "region_ids" to listOf("$region"))).expect(409).body()["code"].asText())
        for (t in listOf(stateToken(), hydToken(), newTechIn().token)) {
            get("/v1/admin/access/people", t).expect(403)
            post("/v1/admin/access/people", t, mapOf("name" to "X", "phone" to randomPhone(), "role_id" to "0a000000-0000-4000-8000-000000000001")).expect(403)
        }
        val me = list.body().first { it["you"].asBoolean() }
        assertEquals("own_access", patch("/v1/admin/access/people/office/${me["id"].asText()}", sup, mapOf("version" to me["version"].asInt(), "active" to false)).expect(409).body()["code"].asText())
        assertEquals("other_kind", patch("/v1/admin/access/people/office/$id", sup, mapOf("version" to version("office", id), "role_id" to roleId("Field tech"))).expect(409).body()["code"].asText())
        assertEquals("region_ids.one", problemFields(post("/v1/admin/access/people", sup, mapOf("name" to "X", "phone" to randomPhone(), "role_id" to roleId("Field tech")))).single().second)
        // a new number: the old one opens nothing any more
        login(phone, "office").expect(200); val other = randomPhone()
        patch("/v1/admin/access/people/office/$id", sup, mapOf("version" to version("office", id), "phone" to other)).expect(200)
        assertEquals("create", verify(other, "office").expect(200).body()["pin"].asText())
        post("/v1/auth/worker/otp/request", null, mapOf("phone" to phone)).expect(202)
        assertEquals(1, sms.messagesTo(phone).size)                                                          // no second SMS to it
        assertTrue(owner.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action LIKE 'staff.%'", Int::class.java, id)!! >= 2)
    }

    // ================================================================== hiding

    @Test
    fun `hiding a record can be undone, deleting for good needs three people`() {
        val phone = randomPhone(); val tech = newTechIn()
        val id = workerId(createWorker(tech, workerBody(phone = phone))); giveConsents(tech, id); activate(tech, id).expect(200)
        val worker = workerLogin(phone)["access_token"].asText()

        delete("/v1/workers/$id", tech.token, "reason" to "entered twice").expect(204)
        get("/v1/workers/$id", tech.token).expect(404)
        post("/v1/auth/worker/otp/request", null, mapOf("phone" to phone)).expect(202)
        val hidden = get("/v1/admin/workers/hidden", superToken()).expect(200)
        val row = hidden.body().first { it["worker_id"].asText() == "$id" }
        assertEquals("entered twice", row["reason"].asText()); assertEquals("field_tech", row["hidden_by"].asText()); assertTrue(row["name"].asText().contains("***"))
        // nothing is deleted from a hidden record, and only the office brings it back
        assertEquals("worker_hidden", post("/v1/workers/$id/erasure", tech.token, mapOf("reason" to "test")).expect(409).body()["code"].asText())
        assertEquals("checks_missing", post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "test")).expect(409).body()["code"].asText())
        post("/v1/admin/workers/$id/restore", tech.token).expect(403)
        post("/v1/admin/workers/$id/restore", superToken()).expect(200)
        post("/v1/admin/workers/$id/restore", superToken()).expect(404)
        get("/v1/workers/$id", tech.token).expect(200)
        later(); workerLogin(phone)

        // somebody else took the number meanwhile: now they share it
        delete("/v1/workers/$id", tech.token, "reason" to "wrong person").expect(204)
        createWorker(tech, workerBody(phone = phone))
        assertTrue(post("/v1/admin/workers/$id/restore", superToken()).expect(200).body()["shares_phone"].asBoolean(), "staff hear that somebody may need a code now")
        assertTrue(owner.queryForObject("SELECT phone_shared FROM worker WHERE id = ?", Boolean::class.java, id)!!)
        assertNotNull(worker)
    }

    // ================================================================== the three checks

    @Test
    fun `worker, field tech, admin - in that company only, and each from their own sign-in`() {
        val phone = randomPhone(); val tech = newTechIn()
        val id = workerId(createWorker(tech, workerBody(phone = phone))); giveConsents(tech, id); activate(tech, id).expect(200)
        val me = workerLogin(phone)["access_token"].asText(); val sup = superToken()
        fun erase() = post("/v1/admin/workers/$id/erase", sup, mapOf("reason" to "the worker asked"))
        fun missing() = erase().expect(409).body().let { assertEquals("checks_missing", it["code"].asText()); it["missing"].map { m -> m.asText() } }

        assertFalse(get("/v1/me/erasure", me).expect(200).body()["open"].asBoolean())
        assertEquals(listOf("worker", "field_tech"), missing())                                                          // an admin alone: no
        for (t in listOf(tech.token, me, stateToken())) post("/v1/admin/workers/$id/erase", t, mapOf("reason" to "x")).expect(403)
        post("/v1/workers/$id/erasure", stateToken(), mapOf("reason" to "x")).expect(403)
        post("/v1/workers/$id/erasure/confirm", tech.token).expect(404)

        val asked = post("/v1/workers/$id/erasure", tech.token, mapOf("reason" to "asked at the site")).expect(200).body()
        assertEquals(listOf("worker"), asked["missing"].map { it.asText() }); assertTrue(asked["tech_confirmed"].asBoolean())
        assertEquals(listOf("worker"), missing())                                                                        // field tech and admin: no
        post("/v1/workers/$id/erasure/confirm", newTechIn().token).expect(404)                                             // another district cannot even see it
        assertTrue(get("/v1/erasures", newTechIn().token).expect(200).body().isEmpty)

        // the worker says no, and the whole thing starts again
        assertTrue(get("/v1/me/erasure", me).expect(200).body()["staff_confirmed"].asBoolean())
        delete("/v1/me/erasure", me).expect(200)
        assertEquals(listOf("worker", "field_tech"), missing())
        assertTrue(post("/v1/me/erasure", me).expect(200).body()["you_confirmed"].asBoolean())
        assertEquals(listOf("field_tech"), missing())                                                                    // worker and admin: no
        post("/v1/workers/$id/erasure/confirm", sup).expect(403)                                                         // an admin is not a field tech
        assertTrue(get("/v1/erasures", sup).expect(200).body().first { it["worker_id"].asText() == "$id" }["name"].asText().contains("***"))
        post("/v1/workers/$id/erasure/confirm", tech.token).expect(200)

        assertTrue(erase().expect(200).body()["keys_destroyed"].asInt() > 0)
        get("/v1/workers/$id", tech.token).expect(404)
        erase().expect(200)                                                                                              // a repeat changes nothing
        assertTrue(get("/v1/admin/workers/hidden", sup).expect(200).body().none { it["worker_id"].asText() == "$id" })
        post("/v1/admin/workers/$id/restore", sup).expect(404)
        assertNull(owner.queryForObject("SELECT reason FROM erase_request WHERE worker_id = ? AND status = 'done'", String::class.java, id))
        for (a in listOf("worker.erase_asked", "worker.erase_confirmed")) assertTrue(auditCountFor(a, id) >= 1, a)
    }

    @Test
    fun `a record that a backup brought back is deleted again without new checks, and only the owner of the database can say which`() {
        val tech = newTechIn(); val id = workerId(createWorker(tech, workerBody())); val other = workerId(createWorker(tech, workerBody()))
        assertTrue(runCatching { jdbc.update("INSERT INTO erase_again (worker_id) VALUES (?)", other) }.isFailure, "the application cannot name anybody itself")
        owner.update("INSERT INTO erase_again (worker_id) VALUES (?), (?)", id, UUID.randomUUID())
        workers.eraseAgain()
        fun keys(w: UUID) = owner.queryForObject("SELECT count(*) FROM data_key WHERE owner_id = ? AND destroyed_at IS NULL", Int::class.java, w)!!
        assertEquals(0, keys(id)); assertTrue(keys(other) > 0)
        val left = owner.queryForMap("SELECT deleted_at, name_bidx, phone_bidx FROM worker WHERE id = ?", id)
        assertNotNull(left["deleted_at"]); assertNull(left["name_bidx"]); assertNull(left["phone_bidx"])
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM erase_again WHERE done_at IS NULL", Int::class.java), "somebody the backup does not have is done too")
        assertTrue(auditCountFor("worker.erase", id) >= 1)
        get("/v1/workers/$other", tech.token).expect(200)
    }

    @Test
    fun `one person cannot give two of the three checks`() {
        val region = newRegion(); val phone = randomPhone()
        // the field tech is the worker
        addPerson(phone, roleId("Field tech"), region)
        val t = token(phone, "field")
        val id = workerId(createWorker(newTechIn(region), workerBody(phone = phone)))
        assertEquals("same_person", post("/v1/workers/$id/erasure", t, mapOf("reason" to "it is me")).expect(409).body()["code"].asText())

        // the field tech gave the worker the code they signed in with
        val tech = newTechIn(region); val other = workerId(createWorker(tech)); giveConsents(tech, other); activate(tech, other).expect(200)
        val once = post("/v1/workers/$other/sign-in-code", tech.token).expect(201).body()["code"].asText()
        val w = post("/v1/auth/worker/code/login", null, mapOf("code" to once)).expect(200).body()["access_token"].asText()
        post("/v1/me/erasure", w).expect(200)
        assertEquals("same_person", post("/v1/workers/$other/erasure/confirm", tech.token).expect(409).body()["code"].asText())
        val colleague = newTechIn(region)
        assertTrue(post("/v1/workers/$other/erasure/confirm", colleague.token).expect(200).body()["worker_used_staff_code"].asBoolean())
        post("/v1/admin/workers/$other/erase", superToken(), mapOf("reason" to "asked")).expect(200)
    }

    @Test
    fun `an old yes runs out, and the database itself refuses to skip a check`() {
        val id = newWorker()
        twoChecks(id)
        owner.update("UPDATE erase_request SET expires_at = now() - interval '1 minute' WHERE worker_id = ?", id)
        assertEquals("checks_missing", post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "late")).expect(409).body()["code"].asText())
        assertTrue(runCatching { keyService.destroyKeys(id) }.isFailure)
        assertTrue(runCatching { owner.update("INSERT INTO erase_request (id, worker_id, status, asked_by, asked_by_role, expires_at) VALUES (?, ?, 'done', ?, 'super_admin', now())", UUID.randomUUID(), id, id) }.isFailure)
        assertFalse(AppProperties().unlinkedBundleErasure, "a form without a worker has nobody to ask either")
    }

    // ================================================================== a worker who cannot answer: hidden, family, two admins

    private val papers = mapOf("cannot" to "died", "name" to "Sample Laxmi", "relation" to "spouse", "papers" to listOf("death_certificate", "family_proof"))
    private fun family(id: UUID, token: String, change: Map<String, Any> = emptyMap()) = post("/v1/workers/$id/erasure/family", token, papers + change)

    /** A second admin with a sign-in of their own. */
    private fun otherAdmin(): String { val phone = randomPhone(); addPerson(phone, roleId("Admin"), name = "Second Admin"); return token(phone, "office") }

    @Test
    fun `the worker cannot answer - hidden, then the family with papers, then two admins, in that order`() {
        val phone = randomPhone(); val tech = newTechIn(); val sup = superToken(); val second = otherAdmin()
        val id = workerId(createWorker(tech, workerBody(phone = phone)))
        fun erase(t: String) = post("/v1/admin/workers/$id/erase", t, mapOf("reason" to "the family asked"))
        fun approve(t: String) = post("/v1/admin/workers/$id/erasure/approve", t)
        fun code(r: MvcResult, status: Int = 409) = r.expect(status).body()["code"].asText()

        // 1. hidden first
        assertEquals("not_hidden", code(family(id, tech.token)))
        delete("/v1/workers/$id", tech.token, "reason" to "died").expect(204)
        val seen = get("/v1/erasures/hidden", tech.token).expect(200).body().first { it["worker_id"].asText() == "$id" }
        assertFalse(seen["name"].asText().contains("***")); assertFalse(seen["asked"].asBoolean())
        assertTrue(get("/v1/erasures/hidden", newTechIn().token).expect(200).body().none { it["worker_id"].asText() == "$id" })
        for (t in listOf(sup, stateToken())) get("/v1/erasures/hidden", t).expect(403)

        // 2. the family, before a field tech of this area who has seen the papers; no admin before that
        assertEquals("erasure_not_found", code(approve(sup), 404)); assertEquals("checks_missing", code(erase(sup)))
        family(id, sup).expect(403); family(id, newTechIn().token).expect(404)
        for ((k, v) in listOf("papers" to listOf("family_proof"), "papers" to listOf("death_certificate"), "papers" to listOf("family_proof", "death_certificate", "a letter"), "name" to " ", "relation" to "friend", "cannot" to "busy")) {
            assertEquals(k, problemFields(family(id, tech.token, mapOf(k to v))).single().first)
        }
        val asked = family(id, tech.token).expect(200).body()
        assertEquals("family", asked["path"].asText()); assertEquals("Sample Laxmi", asked["family"]["name"].asText()); assertEquals(listOf("first_admin"), asked["missing"].map { it.asText() })
        assertEquals("already_asked", code(family(id, tech.token)))
        assertTrue(get("/v1/admin/workers/hidden", sup).expect(200).body().first { it["worker_id"].asText() == "$id" }["asked"].asBoolean())
        val office = get("/v1/erasures", sup).expect(200)
        assertFalse(office.text().contains("Sample Laxmi"))
        assertTrue(office.body().first { it["worker_id"].asText() == "$id" }["family"]["name"].asText().contains("***"))

        // 3. one admin, who cannot be the second one too
        assertEquals(listOf("first_admin"), erase(sup).expect(409).body()["missing"].map { it.asText() })
        for (t in listOf(tech.token, stateToken())) approve(t).expect(403)
        assertTrue(approve(sup).expect(200).body()["you_approved"].asBoolean()); approve(sup).expect(200)
        assertEquals("same_person", code(erase(sup)))
        assertEquals("approved_already", code(approve(second)))
        assertFalse(get("/v1/erasures", second).expect(200).body().first { it["worker_id"].asText() == "$id" }["you_approved"].asBoolean())

        // 4. another admin
        assertTrue(erase(second).expect(200).body()["keys_destroyed"].asInt() > 0)
        erase(second).expect(200)                                                                                        // a repeat changes nothing
        assertTrue(get("/v1/erasures/hidden", tech.token).expect(200).body().none { it["worker_id"].asText() == "$id" })
        assertNull(owner.queryForObject("SELECT family_name_enc FROM erase_request WHERE worker_id = ? AND status = 'done'", ByteArray::class.java, id))
        family(id, tech.token).expect(404)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM audit_log WHERE detail::text LIKE '%Laxmi%' OR reason LIKE '%Laxmi%'", Int::class.java))
    }

    @Test
    fun `the family's yes ends when the record comes back, and never replaces a worker who has answered`() {
        val phone = randomPhone(); val tech = newTechIn(); val sup = superToken()
        val id = workerId(createWorker(tech, workerBody(phone = phone))); giveConsents(tech, id); activate(tech, id).expect(200)
        delete("/v1/workers/$id", tech.token, "reason" to "moved away").expect(204)
        val away = mapOf("cannot" to "cannot_reach", "papers" to listOf("family_proof"))
        family(id, tech.token, away).expect(200); post("/v1/admin/workers/$id/erasure/approve", sup).expect(200)

        // the worker turns up: the office brings the record back, and all of it starts again
        post("/v1/admin/workers/$id/restore", sup).expect(200)
        assertTrue(get("/v1/erasures", sup).expect(200).body().none { it["worker_id"].asText() == "$id" })
        val me = workerLogin(phone)["access_token"].asText()
        assertFalse(get("/v1/me/erasure", me).expect(200).body()["open"].asBoolean())
        post("/v1/me/erasure", me).expect(200)
        assertEquals("not_family", post("/v1/admin/workers/$id/erasure/approve", sup).expect(409).body()["code"].asText())
        delete("/v1/workers/$id", tech.token, "reason" to "entered twice").expect(204)
        assertEquals("already_asked", family(id, tech.token, away).expect(409).body()["code"].asText())                  // the worker's own yes stands

        // a request that only waited for the worker gives way to the family
        val other = workerId(createWorker(tech))
        post("/v1/workers/$other/erasure", tech.token, mapOf("reason" to "asked at the site")).expect(200)
        delete("/v1/workers/$other", tech.token, "reason" to "died").expect(204)
        assertEquals("family", family(other, tech.token).expect(200).body()["path"].asText())
        delete("/v1/workers/$other/erasure", sup).expect(204)                                                            // an admin says no: it stays hidden
        assertFalse(get("/v1/admin/workers/hidden", sup).expect(200).body().first { it["worker_id"].asText() == "$other" }["asked"].asBoolean())
    }

    @Test
    fun `on the family's way too, one person is one check, and the database holds the order`() {
        val region = newRegion(); val phone = randomPhone()
        addPerson(phone, roleId("Field tech"), region)
        val t = token(phone, "field"); val colleague = newTechIn(region)
        val id = workerId(createWorker(colleague, workerBody(phone = phone)))
        delete("/v1/workers/$id", colleague.token, "reason" to "test").expect(204)
        assertEquals("same_person", family(id, t).expect(409).body()["code"].asText())                                   // hiding gave the mobile back, and still it is theirs
        // a field tech who is an admin as well cannot approve what they checked
        val both = randomPhone(); addPerson(both, roleId("Field tech"), region); addPerson(both, roleId("Admin"), name = "Second Admin")
        family(id, token(both, "field")).expect(200)
        assertEquals("same_person", post("/v1/admin/workers/$id/erasure/approve", token(both, "office")).expect(409).body()["code"].asText())

        val done = "UPDATE erase_request SET status = 'done', admin_id = (SELECT id FROM admin_user WHERE role = 'super_admin' LIMIT 1) WHERE worker_id = ?"
        assertTrue(runCatching { owner.update(done, id) }.isFailure, "no first admin")
        assertTrue(runCatching { owner.update(done.replace("SET ", "SET first_admin_at = now(), first_admin_id = (SELECT id FROM admin_user WHERE role = 'super_admin' LIMIT 1), "), id) }.isFailure, "one admin twice")
        assertTrue(runCatching { owner.update("UPDATE erase_request SET family_papers = '{death_certificate}' WHERE worker_id = ?", id) }.isFailure, "papers")
        val shown = newWorker(region = region)
        assertTrue(runCatching { owner.update("INSERT INTO erase_request (id, worker_id, asked_by, asked_by_role, path, cannot, family_relation, family_papers, family_confirmed_at, tech_id, tech_confirmed_at, expires_at) SELECT gen_random_uuid(), ?, asked_by, asked_by_role, path, cannot, family_relation, family_papers, now(), tech_id, now(), expires_at FROM erase_request WHERE worker_id = ?", shown, id) }.isFailure, "not hidden")
        assertTrue(runCatching { keyService.destroyKeys(id) }.isFailure)
    }
}
