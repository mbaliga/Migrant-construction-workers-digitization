package org.bocw.platform.capture

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.identity.RolePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/** A form filled in on a field tech's phone ends as a worker who can sign in, or waits where somebody sees it. Made-up people only. */
class FormIntakeTest : CaptureTestBase() {
    // the same made-up name in two tests would be somebody in another district
    private val tag = (1..8).map { ('a'..'z').random() }.joinToString("")
    private val ravi = "Test Mason Ravi$tag"
    private val lakshmi = "Test Painter Lakshmi$tag"

    private fun phone10() = randomPhone().removePrefix("+91")

    /** The fields the Field app sends. */
    private fun typed(phone: String?, name: String = "Test Mason ${UUID.randomUUID().toString().filter { it.isLetter() }.take(6)}", vararg more: Pair<String, String>, drop: Set<String> = emptySet()) = (
        listOf(
            "worker.full_name" to name, "worker.age_declared" to "34", "worker.preferred_language" to "te", "enrollment.membership_term" to "1y",
            "consent.enrollment" to "given", "consent.benefit_tracking" to "given", "consent.notice_version" to "2026-12-draft-1", "consent.language" to "te", "consent.method" to "app_tap",
        ) + listOfNotNull(phone?.let { "worker.phone" to it }) + more
        ).filter { it.first !in drop }.map { Triple(it.first, it.second, "typed") }

    private fun record(id: UUID, token: String, worker: UUID? = null, sure: Boolean = false, shared: Boolean = false, version: Int? = null, notListed: Boolean = false, ends: String? = null): MvcResult =
        mvc.perform(post("/v1/bundles/$id/record").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(mapOf("worker_id" to worker, "same_person" to sure, "shared_phone" to shared, "version" to version, "not_listed" to notListed, "card_ends" to ends))).header("Authorization", "Bearer $token")).andReturn()

    private fun open(token: String): List<JsonNode> = json(mvc.perform(get("/v1/bundles?open=true&limit=200").header("Authorization", "Bearer $token")).andReturn())["items"].toList()

    private fun coordinator(region: UUID, id: UUID = UUID.randomUUID()) = jwt.issue(AuthenticatedPrincipal(id, Role.DISTRICT_COORDINATOR, listOf(region), RolePermissions.forRole(Role.DISTRICT_COORDINATOR))).token

    private fun workers(region: UUID): Int = owner.queryForObject("SELECT count(*) FROM worker WHERE region_id = ?", Int::class.java, region)!!

    @Test
    fun `a typed form becomes a worker with consents and an enrolment, who signs in with their mobile`() {
        val fx = fixture(); val phone = phone10()
        val spec = BundleSpec(fields = typed(phone, ravi, "dependant[0].name" to "Test Daughter", "dependant[0].relation" to "daughter", "dependant[0].age" to "9"))
        val body = bundleBody(spec, fx.kp)
        val r = json(postBundle(fx, body))["bundle"]
        assertEquals("accepted", r["status"].asText(), r.toString()); assertNull(r["record_problem"])
        val worker = UUID.fromString(r["worker_id"].asText())
        val row = owner.queryForMap("SELECT status, region_id, age_declared, preferred_language, record_source, created_by FROM worker WHERE id = ?", worker)
        assertEquals("active", row["status"]); assertEquals(fx.region, row["region_id"]); assertEquals(34, (row["age_declared"] as Number).toInt()); assertEquals("te", row["preferred_language"])
        assertEquals(fx.techId, row["created_by"])
        // the consents carry the notice, its language and the time of the form, not of the upload
        val consents = owner.queryForList("SELECT purpose, notice_version, language, method, given_at, given_by FROM consent WHERE worker_id = ? ORDER BY purpose", worker)
        assertEquals(listOf("benefit_tracking", "enrollment"), consents.map { it["purpose"] })
        assertTrue(consents.all { it["notice_version"] == "2026-12-draft-1" && it["language"] == "te" && it["method"] == "app_tap" && it["given_by"] == "self" })
        val e = owner.queryForMap("SELECT status, membership_term, capture_bundle_id FROM enrollment WHERE worker_id = ?", worker)
        assertEquals("captured", e["status"]); assertEquals("1y", e["membership_term"]); assertEquals(spec.id, e["capture_bundle_id"])
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM dependant WHERE worker_id = ?", Int::class.java, worker))
        // the worker signs in and reads their own record
        val tokens = workerLogin("+91$phone")
        val me = json(mvc.perform(get("/v1/workers/$worker").header("Authorization", "Bearer ${tokens["access_token"].asText()}")).andReturn())
        assertEquals(ravi, me["full_name"].asText())
        // the form's own key is gone, its values are under the worker's now and still readable for the tech
        assertEquals(ravi, field(json(getBundle(spec.id, techTok(fx))), "worker.full_name")!!["value"].asText())
        assertEquals("worker", keyInfoOf(owner.queryForObject("SELECT value_enc FROM field_value WHERE bundle_id = ? LIMIT 1", ByteArray::class.java, spec.id)!!).first)
        assertEquals(1, bundleAudit("bundle.record", spec.id))
        // a phone that lost the answer sends the same form again: the same worker, nothing twice
        val again = postBundle(fx, body)
        assertEquals(200, again.response.status); assertEquals(worker.toString(), json(again)["bundle"]["worker_id"].asText())
        assertEquals(worker.toString(), json(record(spec.id, techTok(fx)))["worker_id"].asText()); assertFalse(json(record(spec.id, techTok(fx)))["created"].asBoolean())
        assertEquals(1, workers(fx.region)); assertTrue(open(techTok(fx)).isEmpty())
    }

    @Test
    fun `a form for a mobile that is taken waits with the reason, and the office adds it to that person or the tech corrects it`() {
        val fx = fixture(); val phone = phone10(); val name = "$ravi Kumar"
        val first = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone, name))))["bundle"]["worker_id"].asText())
        val same = BundleSpec(fields = typed(phone, name)); val other = BundleSpec(fields = typed(phone))
        for (s in listOf(same, other)) json(createBundle(fx, s))["bundle"].let { assertNull(it["worker_id"]); assertEquals("duplicate_phone", it["record_problem"].asText()) }
        assertEquals(1, workers(fx.region))
        // both lists show them, with who filled them in and where; other districts and other techs do not see them
        val office = coordinator(fx.region)
        assertEquals(setOf(same.id.toString(), other.id.toString()), open(office).map { it["id"].asText() }.toSet())
        assertEquals(setOf(fx.employeeCode), open(techTok(fx)).map { it["tech_code"].asText() }.toSet())
        assertTrue(open(coordinator(newRegion())).isEmpty())
        val elsewhere = fixture()
        assertEquals(404, record(same.id, techTok(elsewhere)).response.status); assertEquals(404, record(same.id, coordinator(newRegion())).response.status)
        // tried again as it is: the same answer, naming the record that has the number
        val clash = record(same.id, office)
        assertEquals(409, clash.response.status); assertEquals("duplicate_phone", json(clash)["code"].asText()); assertEquals(first.toString(), json(clash)["existing_worker_id"].asText())
        assertEquals("T. M. R. K.", json(clash)["existing_initials"].asText()); assertEquals(34, json(clash)["existing_age"].asInt()); assertFalse(clash.response.contentAsString.contains("Ravi"))
        // the office knows them: the form goes to the record that is there
        val added = json(record(same.id, office, first))
        assertEquals(first.toString(), added["worker_id"].asText()); assertFalse(added["created"].asBoolean()); assertEquals("phone", added["sign_in"].asText())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM enrollment WHERE worker_id = ?", Int::class.java, first), "no second enrolment")
        assertEquals(409, record(same.id, office, newWorker(region = fx.region)).response.status, "one form, one worker")
        // the other one was a typing mistake: corrected by the tech, it becomes a worker of its own
        val right = phone10()
        val v = json(getBundle(other.id, techTok(fx)))["version"].asInt()
        assertEquals(200, patchFields(other.id, techTok(fx), mapOf("version" to v, "fields" to listOf(mapOf("field_key" to "worker.phone", "value" to right)))).response.status)
        val made = json(record(other.id, techTok(fx)))
        assertTrue(made["created"].asBoolean()); assertNotEquals(first.toString(), made["worker_id"].asText())
        assertTrue(workerLogin("+91$right").has("access_token"))
        assertTrue(open(office).isEmpty())
    }

    @Test
    fun `somebody with a name from the NGO's list is asked about before there are two records of one person`() {
        val fx = fixture(); val name = "Test Listed ${UUID.randomUUID().toString().filter { it.isLetter() }.take(6)}"
        val listed = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone10(), name))))["bundle"]["worker_id"].asText())
        owner.update("INSERT INTO camp_record (id, worker_id, card_status, card_received, source_mark, imported_at) VALUES (gen_random_uuid(), ?, 'approved', 'unknown', '\\x00', now())", listed)
        val new = phone10(); val same = BundleSpec(fields = typed(new, name)); val other = BundleSpec(fields = typed(phone10(), name))
        for (s in listOf(same, other)) assertEquals("maybe_listed", json(createBundle(fx, s))["bundle"]["record_problem"].asText())
        val asked = record(same.id, techTok(fx))
        assertEquals(409, asked.response.status); assertEquals(listOf(listed.toString()), json(asked)["listed"].map { it["worker_id"].asText() }); assertFalse(asked.response.contentAsString.contains("Test Listed"))
        // it is that person, with a new number
        assertEquals(listed.toString(), json(record(same.id, techTok(fx), listed))["worker_id"].asText())
        assertTrue(workerLogin("+91$new").has("access_token"))
        // and this one is somebody else
        val made = json(record(other.id, techTok(fx), notListed = true))
        assertTrue(made["created"].asBoolean()); assertNotEquals(listed.toString(), made["worker_id"].asText())
    }

    @Test
    fun `a renewal form of somebody without a mobile does not make a second person`() {
        val fx = fixture(); val name = "Test Renewer ${UUID.randomUUID().toString().filter { it.isLetter() }.take(6)}"
        val worker = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(null, name))))["bundle"]["worker_id"].asText())
        owner.update("UPDATE enrollment SET status = 'approved', registration_no = 'TEST/RENEW/4711', enrolled_on = current_date - 400, valid_until = current_date - 35, renewal_due_on = current_date - 65 WHERE worker_id = ?", worker)
        val again = BundleSpec(fields = typed(null, name))
        assertEquals("maybe_listed", json(createBundle(fx, again))["bundle"]["record_problem"].asText())
        val asked = json(record(again.id, techTok(fx)))["listed"].single()
        assertEquals(worker.toString(), asked["worker_id"].asText()); assertEquals("4711", asked["card_ends"].asText()); assertEquals(34, asked["age"].asInt())
        assertEquals(worker.toString(), json(record(again.id, techTok(fx), worker))["worker_id"].asText())
        assertEquals(listOf("approved", "captured"), owner.queryForList("SELECT status FROM enrollment WHERE worker_id = ? ORDER BY created_at", String::class.java, worker))
        assertEquals(1, workers(fx.region))
    }

    @Test
    fun `somebody who has moved to another district keeps their one record, and it goes along with them`() {
        val before = fixture(); val here = fixture(); val phone = phone10()
        val worker = UUID.fromString(json(createBundle(before, BundleSpec(fields = typed(phone, ravi, "dependant[0].name" to "Test Daughter", "dependant[0].relation" to "daughter", "dependant[0].age" to "9"))))["bundle"]["worker_id"].asText())
        val form = BundleSpec(fields = typed(phone, ravi)); val without = BundleSpec(fields = typed(null, ravi))
        for (f in listOf(form, without)) assertEquals("other_district", json(createBundle(here, f))["bundle"]["record_problem"].asText())
        for ((f, by) in listOf(form to "mobile", without to "name")) record(f.id, techTok(here)).let {
            assertEquals(409, it.response.status); assertEquals(by, json(it)["by"].asText()); assertFalse(it.response.contentAsString.contains(worker.toString()), "not who, only that there is somebody")
        }
        // the same name with "never here before", asked on the form: no question is left for later, when the worker has gone
        assertEquals("other_district", json(createBundle(here, BundleSpec(fields = typed(null, ravi, "worker_says.new_here" to "no"))))["bundle"]["record_problem"].asText())
        val new = json(createBundle(fixture(), BundleSpec(fields = typed(null, ravi, "worker_says.new_here" to "yes"))))["bundle"]
        assertNotNull(new["worker_id"], new.toString()); assertNotEquals(worker.toString(), new["worker_id"].asText())
        assertEquals("other_district", json(createBundle(here, BundleSpec(fields = typed(phone, ravi, "worker_says.new_here" to "yes"))))["bundle"]["record_problem"].asText(), "the same mobile says otherwise")
        assertEquals(422, record(form.id, techTok(here), worker).response.status, "nobody takes a record from a district they do not see")
        // somebody who sees both districts adds the form, and the record belongs to the new one
        val both = jwt.issue(AuthenticatedPrincipal(UUID.randomUUID(), Role.STATE_ADMIN, listOf(before.region, here.region), RolePermissions.forRole(Role.STATE_ADMIN))).token
        assertEquals(worker.toString(), json(record(form.id, both))["existing_worker_id"].asText())
        val added = json(record(form.id, both, worker))
        assertEquals(worker.toString(), added["worker_id"].asText()); assertEquals(owner.queryForObject("SELECT district FROM region WHERE id = ?", String::class.java, here.region), added["moved_to"].asText())
        assertEquals(here.region, owner.queryForObject("SELECT region_id FROM worker WHERE id = ?", UUID::class.java, worker))
        assertEquals(setOf(here.region), owner.queryForList("SELECT region_id FROM capture_bundle WHERE worker_id = ?", UUID::class.java, worker).toSet(), "the forms go along")
        fun seen(fx: Fx) = mvc.perform(get("/v1/workers/$worker/record").header("Authorization", "Bearer ${techTok(fx)}")).andReturn().response.status
        assertEquals(404, seen(before)); assertEquals(200, seen(here))
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'worker.move' AND entity_id = ?", Int::class.java, worker))
        // the tech here can go on by themselves now
        assertEquals("maybe_listed", json(record(without.id, techTok(here)))["code"].asText())
        // this form says that they have no mobile, and their record has one: somebody asks them
        fun mobile(said: String?) = json(mvc.perform(postJson("/v1/bundles/${without.id}/record", mapOf("worker_id" to worker, "old_mobile" to said), techTok(here))).andReturn())
        mobile(null).let { assertEquals("old_mobile", it["code"].asText()); assertEquals(phone.takeLast(3), it["phone_ends"].asText()) }
        mobile("keep").let { assertEquals(worker.toString(), it["worker_id"].asText()); assertEquals("phone", it["sign_in"].asText()) }
        assertEquals(1, workers(here.region)); assertEquals(0, workers(before.region))
        assertTrue(workerLogin("+91$phone").has("access_token"))
    }

    @Test
    fun `whoever says that they were here before gets no second record because of another spelling`() {
        val fx = fixture(); val old = phone10()
        val worker = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(old, ravi))))["bundle"]["worker_id"].asText())
        assertEquals(owner.queryForObject("SELECT district FROM region WHERE id = ?", String::class.java, fx.region), owner.queryForObject("SELECT present_district FROM worker WHERE id = ?", String::class.java, worker), "the office's tables go by it")
        val form = BundleSpec(fields = typed(phone10(), "Raavi " + ravi.substringAfter(' '), "worker_says.new_here" to "no"))
        assertEquals("said_before", json(createBundle(fx, form))["bundle"]["record_problem"].asText())
        fun ask(vararg said: Pair<String, Any>) = json(mvc.perform(postJson("/v1/bundles/${form.id}/record", said.toMap(), techTok(fx))).andReturn())
        assertFalse(ask()["looked"].asBoolean())
        ask("look_for" to "Somebody Else").let { assertEquals("said_before", it["code"].asText()); assertTrue(it["looked"].asBoolean()) }
        assertEquals("said_before", ask("look_for" to "ALOCSE/2019/1").get("code").asText())
        for (typed in listOf(ravi, old, "+91 $old")) ask("look_for" to typed).let { assertEquals("maybe_listed", it["code"].asText(), it.toString()); assertEquals(worker.toString(), it["listed"].single()["worker_id"].asText()) }
        // the name is another one: asked twice, and then it is their record. Nobody fits: a new one
        assertEquals("person_differs", ask("worker_id" to worker.toString())["code"].asText())
        assertEquals(worker.toString(), ask("worker_id" to worker.toString(), "same_person" to true)["worker_id"].asText())
        val other = BundleSpec(fields = typed(phone10(), "Nobody " + UUID.randomUUID().toString().filter { it.isLetter() }, "worker_says.new_here" to "no")); createBundle(fx, other)
        val made = json(mvc.perform(postJson("/v1/bundles/${other.id}/record", mapOf("not_listed" to true), techTok(fx))).andReturn())
        assertTrue(made["created"].asBoolean(), made.toString())
    }

    @Test
    fun `with a common name the card number narrows it down`() {
        val fx = fixture()
        val people = (1..8).map { val f = BundleSpec(fields = typed(null, ravi)); createBundle(fx, f); UUID.fromString(json(record(f.id, techTok(fx), notListed = true))["worker_id"].asText()) }
        owner.update("UPDATE enrollment SET registration_no = 'TEST/MANY/8822' WHERE worker_id = ?", people[7])
        val form = BundleSpec(fields = typed(null, ravi)); createBundle(fx, form)
        json(record(form.id, techTok(fx))).let { assertEquals(6, it["listed"].size()); assertTrue(it["more"].asBoolean()); assertFalse(it["elsewhere"].asBoolean()) }
        json(record(form.id, techTok(fx), ends = "8822")).let { assertEquals(listOf(people[7].toString()), it["listed"].map { p -> p["worker_id"].asText() }); assertFalse(it["more"].asBoolean()) }
        json(record(form.id, techTok(fx), ends = "0000")).let { assertEquals("maybe_listed", it["code"].asText()); assertEquals(0, it["listed"].size()) }
        // another district has one too: said, but not who
        val far = fixture(); val there = BundleSpec(fields = typed(null, ravi)); createBundle(far, there); record(there.id, techTok(far), notListed = true)
        assertTrue(json(record(form.id, techTok(fx)))["elsewhere"].asBoolean())
    }

    @Test
    fun `the office finishes a form in its districts under its own name, and only with the right to work on forms`() {
        val fx = fixture(); val taken = phone10(); createBundle(fx, BundleSpec(fields = typed(taken)))
        val spec = BundleSpec(fields = typed(taken)); createBundle(fx, spec)
        val admin = UUID.randomUUID(); val office = coordinator(fx.region, admin)
        val v = json(getBundle(spec.id, office))["version"].asInt()
        assertEquals(200, patchFields(spec.id, office, mapOf("version" to v, "fields" to listOf(mapOf("field_key" to "worker.phone", "value" to phone10())))).response.status)
        val reader = jwt.issue(AuthenticatedPrincipal(admin, Role.DISTRICT_COORDINATOR, listOf(fx.region), setOf("view_pii"))).token
        assertEquals(403, record(spec.id, reader).response.status)
        val worker = UUID.fromString(json(record(spec.id, office))["worker_id"].asText())
        val audit = owner.queryForMap("SELECT actor_id, detail->>'via' AS via FROM audit_log WHERE action = 'worker.create' AND entity_id = ?", worker)
        assertEquals(admin, audit["actor_id"]); assertEquals("form_intake", audit["via"])
        // outside a form the coordinator still cannot create workers
        assertEquals(403, mvc.perform(postJson("/v1/workers", mapOf("full_name" to "Nobody", "region_id" to fx.region), office)).andReturn().response.status)
    }

    @Test
    fun `without consent or with a wrong value there is no record at all, and nothing half made`() {
        val fx = fixture()
        val silent = json(createBundle(fx, BundleSpec(fields = typed(phone10(), drop = setOf("consent.benefit_tracking")))))["bundle"]
        assertEquals("consent_missing", silent["record_problem"].asText())
        val young = BundleSpec(fields = typed(phone10(), drop = setOf("worker.age_declared")) + Triple("worker.age_declared", "many", "typed"))
        assertEquals("validation_failed", json(createBundle(fx, young))["bundle"]["record_problem"].asText())
        assertEquals("worker.age_declared", json(record(young.id, techTok(fx)))["errors"][0]["field"].asText())
        // the worker would be fine, but not the nominee: neither is kept
        val nominee = BundleSpec(fields = typed(phone10(), more = arrayOf("nominee[0].name" to "Test Nominee", "nominee[0].relation" to "")))
        assertEquals("validation_failed", json(createBundle(fx, nominee))["bundle"]["record_problem"].asText())
        assertEquals(0, workers(fx.region))
        assertEquals(3, open(techTok(fx)).size)
        // and the form can still be read: its key is destroyed only after the record is there
        assertEquals("Test Nominee", field(json(getBundle(nominee.id, techTok(fx))), "nominee[0].name")!!["value"].asText())
    }

    @Test
    fun `a worker without a mobile gets a record too, and signs in with a code from staff`() {
        val fx = fixture()
        val spec = BundleSpec(fields = typed(null)); createBundle(fx, spec)
        val r = json(record(spec.id, techTok(fx)))
        assertEquals("staff_code", r["sign_in"].asText())
        val code = json(mvc.perform(postJson("/v1/workers/${r["worker_id"].asText()}/sign-in-code", emptyMap<String, Any>(), techTok(fx))).andReturn())["code"].asText()
        assertEquals(200, mvc.perform(postJson("/v1/auth/worker/code/login", mapOf("code" to code))).andReturn().response.status)
    }

    @Test
    fun `scanned forms are not finished by themselves`() {
        val fx = fixture()
        val spec = BundleSpec(scans = listOf(scan()), fields = typed(phone10()))
        val b = json(createBundle(fx, spec))["bundle"]
        assertNull(b["worker_id"]); assertNull(b["record_problem"])
        assertEquals("not_ready_for_acceptance", json(record(spec.id, techTok(fx)))["code"].asText())
    }

    @Test
    fun `a worker who has lost the mobile in their record is not sent away with it`() {
        val fx = fixture(); val old = phone10(); val name = ravi
        val worker = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(old, name))))["bundle"]["worker_id"].asText())
        val finder = workerLogin("+91$old")
        val form = BundleSpec(fields = typed(null, name)); createBundle(fx, form)
        assertEquals("old_mobile", json(record(form.id, techTok(fx), worker))["code"].asText())
        val done = json(mvc.perform(postJson("/v1/bundles/${form.id}/record", mapOf("worker_id" to worker, "old_mobile" to "gone"), techTok(fx))).andReturn())
        assertEquals(worker.toString(), done["worker_id"].asText()); assertEquals("staff_code", done["sign_in"].asText())
        assertNull(owner.queryForObject("SELECT phone_bidx FROM worker WHERE id = ?", ByteArray::class.java, worker))
        assertEquals(401, mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to finder["refresh_token"].asText()))).andReturn().response.status)
    }

    @Test
    fun `a form for somebody with another name goes to their record only when staff have looked twice`() {
        val fx = fixture(); val phone = phone10()
        val owner1 = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone, ravi))))["bundle"]["worker_id"].asText())
        val spec = BundleSpec(fields = typed(phone, lakshmi)); createBundle(fx, spec)
        val asked = record(spec.id, techTok(fx), owner1)
        assertEquals(409, asked.response.status); assertEquals("person_differs", json(asked)["code"].asText())
        assertEquals(listOf("full_name"), json(asked)["differs"].map { it.asText() }); assertEquals("T. M. R.", json(asked)["existing_initials"].asText())
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM capture_bundle WHERE worker_id = ? AND id = ?", Int::class.java, owner1, spec.id))
        assertEquals(owner1.toString(), json(record(spec.id, techTok(fx), owner1, sure = true))["worker_id"].asText())
        assertEquals("true", owner.queryForObject("SELECT detail->>'differs_confirmed' FROM audit_log WHERE action = 'bundle.record' AND entity_id = ?", String::class.java, spec.id))
    }

    @Test
    fun `a form that is older than the worker's own no does not open their record again`() {
        val fx = fixture(); val phone = phone10(); val name = ravi
        val worker = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone, name))))["bundle"]["worker_id"].asText())
        val late = BundleSpec(fields = typed(phone, name)); createBundle(fx, late)
        val me = workerLogin("+91$phone")["access_token"].asText()
        val consent = owner.queryForObject("SELECT id FROM consent WHERE worker_id = ? AND purpose = 'benefit_tracking'", UUID::class.java, worker)
        assertEquals(200, mvc.perform(postJson("/v1/workers/$worker/consents/$consent/withdraw", emptyMap<String, Any>(), me)).andReturn().response.status)
        owner.update("UPDATE consent SET withdrawn_at = ? WHERE id = ?", java.sql.Timestamp.from(clock.now.plusSeconds(60)), consent)      // the test's own time
        val r = record(late.id, techTok(fx), worker)
        assertEquals("consent_withdrawn", json(r)["code"].asText(), r.response.contentAsString)
        assertEquals("draft", owner.queryForObject("SELECT status FROM worker WHERE id = ?", String::class.java, worker))
    }

    @Test
    fun `two people on one mobile both get a record, and each signs in to their own`() {
        val fx = fixture(); val phone = phone10()
        val husband = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone, ravi))))["bundle"]["worker_id"].asText())
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4826"), workerLogin("+91$phone")["access_token"].asText()))
        // his number is his alone until staff say that she uses it too; a tech of another district can say so as well
        val far = fixture(); val spec = BundleSpec(fields = typed(phone, lakshmi)); createBundle(far, spec)
        json(record(spec.id, techTok(far))).let { assertEquals("other_district", it["code"].asText()); assertEquals("mobile", it["by"].asText()); assertNull(it["existing_initials"], "nothing about a worker of another district") }
        val made = json(record(spec.id, techTok(far), shared = true))
        assertTrue(made["created"].asBoolean(), made.toString()); assertEquals("staff_code", made["sign_in"].asText()); assertEquals(0, made["shares_with"].size(), "who is in another district is not named")
        val wife = UUID.fromString(made["worker_id"].asText())
        assertEquals(listOf(true, true), owner.queryForList("SELECT phone_shared FROM worker WHERE id IN (?, ?)", Boolean::class.java, husband, wife))
        // the first time with a code from staff, where she makes her PIN
        val code = json(mvc.perform(postJson("/v1/workers/$wife/sign-in-code", emptyMap<String, Any>(), techTok(far))).andReturn())["code"].asText()
        val hers = json(mvc.perform(postJson("/v1/auth/worker/code/login", mapOf("code" to code))).andReturn())["access_token"].asText()
        assertEquals(204, mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "7319"), hers)).andReturn().response.status)
        // from then on by SMS and PIN; neither has a card number yet
        fun byPin(pin: String): MvcResult {
            sms.clear(); mvc.perform(postJson("/v1/auth/worker/otp/request", mapOf("phone" to "+91$phone"))).andReturn()
            val again = mvc.perform(postJson("/v1/auth/worker/otp/verify", mapOf("phone" to "+91$phone", "code" to org.bocw.platform.identity.MockOtpSender.codeOf(sms.lastTo("+91$phone")!!.message)))).andReturn()
            assertEquals("worker_choice_needed", json(again)["code"].asText())
            return mvc.perform(postJson("/v1/auth/worker/otp/choose", mapOf("choice_ticket" to json(again)["choice_ticket"].asText(), "pin" to pin))).andReturn()
        }
        fun whose(r: MvcResult) = json(mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer ${json(r)["access_token"].asText()}")).andReturn())["sub"].asText()
        assertEquals(wife.toString(), whose(byPin("7319"))); assertEquals(husband.toString(), whose(byPin("4826")))
        assertEquals("wrong_digits", json(byPin("5555"))["code"].asText())
    }

    @Test
    fun `wrong PINs after the SMS code count for the worker and for the mobile, however many codes are asked for`() {
        val fx = fixture(); val phone = phone10()
        val first = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone, ravi))))["bundle"]["worker_id"].asText())
        val spec = BundleSpec(fields = typed(phone, lakshmi)); createBundle(fx, spec)
        val stale = json(getBundle(spec.id, techTok(fx)))["version"].asInt() - 1
        assertEquals("version_conflict", json(record(spec.id, techTok(fx), shared = true, version = stale))["code"].asText(), "somebody changed the form after it was looked at")
        val made = json(record(spec.id, techTok(fx), shared = true, version = stale + 1)); val second = UUID.fromString(made["worker_id"].asText())
        assertEquals(listOf(first.toString()), made["shares_with"].map { it.asText() }, "the tech hears who else needs a code now")
        val code = json(mvc.perform(postJson("/v1/workers/$second/sign-in-code", emptyMap<String, Any>(), techTok(fx))).andReturn())["code"].asText()
        val hers = json(mvc.perform(postJson("/v1/auth/worker/code/login", mapOf("code" to code))).andReturn())["access_token"].asText()
        assertEquals(204, mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "7319"), hers)).andReturn().response.status)

        // what a right code by SMS gives each time, without waiting for five hours of codes
        fun ticket(): String = UUID.randomUUID().toString().also {
            owner.update("INSERT INTO worker_choice (ticket_hash, phone_bidx, expires_at) SELECT ?, phone_bidx, ? FROM worker WHERE id = ?",
                java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()), java.sql.Timestamp.from(clock.now.plusSeconds(600)), second)
        }
        fun choose(pin: String): String = json(mvc.perform(postJson("/v1/auth/worker/otp/choose", mapOf("choice_ticket" to ticket(), "pin" to pin)).with { it.remoteAddr = "198.51.100.77"; it }).andReturn()).let { it["code"]?.asText() ?: "in" }
        assertEquals("in", choose("7319"))
        repeat(5) { assertEquals("wrong_digits", choose("5555")) }
        assertEquals("wrong_digits", choose("7319"), "the PIN rests, also with a new ticket")
        val seen = json(mvc.perform(get("/v1/workers/$second/record").header("Authorization", "Bearer ${techTok(fx)}")).andReturn())
        assertTrue(seen["pin_paused"].asBoolean(), "staff see it: $seen")
        repeat(9) { assertEquals("wrong_digits", choose("5555")) }
        assertEquals("too_many_tries", choose("7319"), "fifteen in a day for one mobile")
        // a day later there are tries again, and the right PIN still opens it
        val before = clock.now
        try {
            clock.now = before.plusSeconds(25 * 3600)
            assertEquals("in", choose("7319"))
        } finally { clock.now = before }
    }

    @Test
    fun `from the form to the card, each step written down by the tech`() {
        val fx = fixture(); val phone = phone10()
        val worker = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone))))["bundle"]["worker_id"].asText())
        fun state() = json(mvc.perform(get("/v1/workers/$worker/record").header("Authorization", "Bearer ${techTok(fx)}")).andReturn())["card_status"].asText()
        fun step(vararg v: Pair<String, Any>): Int {
            val e = owner.queryForMap("SELECT id, version FROM enrollment WHERE worker_id = ?", worker)
            return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/v1/enrollments/${e["id"]}").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("version" to e["version"]) + v)).header("Authorization", "Bearer ${techTok(fx)}")).andReturn().response.status
        }
        assertEquals("filled", state(), "nobody has sent it yet")
        assertEquals(409, step("status" to "approved"), "not before it was sent")
        assertEquals(200, step("status" to "submitted")); assertEquals("waiting", state())
        val on = java.time.LocalDate.now().minusDays(3).toString()
        assertEquals(422, step("status" to "approved", "enrolled_on" to on), "an approval has a number")
        assertEquals(200, step("status" to "approved", "enrolled_on" to on, "registration_no" to "ALOTST/2026/0" + (10000..99999).random())); assertEquals("approved", state())
        assertTrue(owner.queryForObject("SELECT valid_until IS NOT NULL AND renewal_due_on IS NOT NULL FROM enrollment WHERE worker_id = ?", Boolean::class.java, worker)!!)
    }

    @Test
    fun `a form in the renewal month goes to the board, and one before that says that nothing new was sent`() {
        val fx = fixture(); val phone = phone10(); val name = ravi
        val worker = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone, name))))["bundle"]["worker_id"].asText())
        val number = "ALOTST/2026/0" + (10000..99999).random()
        fun card(on: java.time.LocalDate, renewed: Boolean = false) = mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/v1/workers/$worker/card").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("registration_no" to number, "approved_on" to on, "renewed" to renewed))).header("Authorization", "Bearer ${techTok(fx)}"),
        ).andReturn().response.status
        fun another(): com.fasterxml.jackson.databind.JsonNode { val spec = BundleSpec(fields = typed(phone, name)); createBundle(fx, spec); return json(record(spec.id, techTok(fx), worker)) }
        fun forms() = owner.queryForList("SELECT status FROM enrollment WHERE worker_id = ? ORDER BY created_at, id", String::class.java, worker)
        fun right(on: java.time.LocalDate) = mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/v1/workers/$worker/card").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("registration_no" to number, "approved_on" to on, "right" to true))).header("Authorization", "Bearer ${techTok(fx)}"),
        ).andReturn().response.status
        val today = java.time.LocalDate.now()
        assertEquals(409, right(today.minusDays(100)), "no card yet, so nothing to put right: the form stays with the board")
        assertEquals(200, card(today.minusDays(100)), "the form was with the board: this is its answer"); assertEquals(listOf("approved"), forms())
        assertFalse(another()["new_form"].asBoolean(), "the card is good for months"); assertEquals(1, forms().size)
        // the date was a slip of the pen: the card ends next week
        assertEquals(200, card(today.minusDays(358))); assertEquals(listOf("approved"), forms())
        assertTrue(another()["new_form"].asBoolean()); assertEquals(listOf("approved", "captured"), forms())
        assertFalse(another()["new_form"].asBoolean(), "one form is on its way already")
        assertEquals(200, card(today.minusDays(357)), "the current card can still be put right"); assertEquals(listOf("approved", "captured"), forms())
        // over already, and the renewal is with the board: putting the old card right does not answer the board's question
        owner.update("UPDATE enrollment SET status = CASE status WHEN 'captured' THEN 'submitted' ELSE 'lapsed' END WHERE worker_id = ?", worker)
        assertEquals(200, right(today.minusDays(356))); assertEquals(listOf("approved", "submitted"), forms())
        assertEquals(200, card(today, renewed = true)); assertEquals(listOf("lapsed", "approved"), forms())
        assertEquals(422, card(today.minusDays(400), renewed = true), "a renewal is never older than the card before")
    }

    @Test
    fun `a worker without a mobile signs in with the number on the card and a PIN`() {
        val fx = fixture()
        val spec = BundleSpec(fields = typed(null)); val worker = UUID.fromString(json(createBundle(fx, spec))["bundle"]["worker_id"].asText())
        val code = json(mvc.perform(postJson("/v1/workers/$worker/sign-in-code", emptyMap<String, Any>(), techTok(fx))).andReturn())["code"].asText()
        val token = json(mvc.perform(postJson("/v1/auth/worker/code/login", mapOf("code" to code))).andReturn())["access_token"].asText()
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "7319"), token))
        val number = "ALOTST/2026/0" + (10000..99999).random()
        fun login(no: String) = mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("registration_no" to no, "pin" to "7319"))).andReturn().response.status
        assertEquals(401, login(number))
        val e = owner.queryForMap("SELECT id, version FROM enrollment WHERE worker_id = ?", worker)
        assertEquals(200, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/v1/enrollments/${e["id"]}").contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("version" to e["version"], "registration_no" to number))).header("Authorization", "Bearer ${techTok(fx)}")).andReturn().response.status)
        assertEquals(200, login(number)); assertEquals(200, login(number.lowercase().replace("/0", " / ")), "written a little differently")
        // the same number on somebody else's record is a slip of the pen, and is refused; where it is there all the same, it opens neither
        val twin = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(null))))["bundle"]["worker_id"].asText())
        val t = owner.queryForMap("SELECT id, version FROM enrollment WHERE worker_id = ?", twin)
        assertEquals("registration_no_in_use", json(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/v1/enrollments/${t["id"]}").contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("version" to t["version"], "registration_no" to number.lowercase()))).header("Authorization", "Bearer ${techTok(fx)}")).andReturn())["code"].asText())
        owner.update("UPDATE enrollment SET registration_key = (SELECT registration_key FROM enrollment WHERE worker_id = ?) WHERE worker_id = ?", worker, twin)
        assertEquals(401, login(number))
    }

    @Test
    fun `the office cannot say yes for a worker, and only case workers change or open a waiting form`() {
        val fx = fixture()
        val spec = BundleSpec(fields = typed(phone10(), drop = setOf("consent.benefit_tracking"))); createBundle(fx, spec)
        val office = coordinator(fx.region); val v = json(getBundle(spec.id, office))["version"].asInt()
        val yes = mapOf("version" to v, "fields" to listOf(mapOf("field_key" to "consent.benefit_tracking", "value" to "given")))
        val r = patchFields(spec.id, office, yes)
        assertEquals(403, r.response.status); assertEquals("consent_from_worker_only", json(r)["code"].asText())
        val reader = jwt.issue(AuthenticatedPrincipal(UUID.randomUUID(), Role.DISTRICT_COORDINATOR, listOf(fx.region), setOf("view_pii"))).token
        assertEquals(403, getBundle(spec.id, reader).response.status)
        assertEquals(403, patchFields(spec.id, reader, mapOf("version" to v, "fields" to listOf(mapOf("field_key" to "worker.full_name", "value" to "Test Other")))).response.status)
        assertEquals(403, attach(spec.id, reader, newWorker(region = fx.region)).response.status)
        // the tech asks the worker again: the consent carries the time of that yes, not of the form
        clock.now = clock.now.plusSeconds(60)
        assertEquals(200, patchFields(spec.id, techTok(fx), yes).response.status)
        val worker = UUID.fromString(json(record(spec.id, techTok(fx)))["worker_id"].asText())
        val at = owner.queryForList("SELECT purpose, given_at FROM consent WHERE worker_id = ? ORDER BY purpose", worker).associate { it["purpose"] to (it["given_at"] as java.sql.Timestamp).toInstant() }
        assertTrue(at.getValue("benefit_tracking") > at.getValue("enrollment"), at.toString())
    }

    @Test
    fun `the list says why a form waits now`() {
        val fx = fixture(); val taken = phone10(); createBundle(fx, BundleSpec(fields = typed(taken)))
        val spec = BundleSpec(fields = typed(taken)); createBundle(fx, spec)
        val v = json(getBundle(spec.id, techTok(fx)))["version"].asInt()
        patchFields(spec.id, techTok(fx), mapOf("version" to v, "fields" to listOf(mapOf("field_key" to "worker.phone", "value" to phone10()), mapOf("field_key" to "worker.age_declared", "value" to "old"))))
        assertEquals(422, record(spec.id, techTok(fx)).response.status)
        assertEquals("validation_failed", open(techTok(fx)).single()["record_problem"].asText())
    }

    @Test
    fun `a form signed before the phone got a new key is taken, and one signed by a revoked key is not`() {
        val fx = fixture(); val token = techTok(fx)
        val (_, earlier) = newDevice(fx.techId); val (_, lost) = newDevice(fx.techId, revoked = true)
        assertEquals(201, postBundle(fx, bundleBody(BundleSpec(fields = typed(phone10())), earlier)).response.status)
        assertEquals("invalid_signature", json(postBundle(fx, bundleBody(BundleSpec(fields = typed(phone10())), lost)))["code"].asText())
    }
}
