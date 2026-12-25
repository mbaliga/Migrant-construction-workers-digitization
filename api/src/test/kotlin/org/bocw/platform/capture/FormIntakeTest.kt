package org.bocw.platform.capture

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.identity.RolePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/** A form filled in on a field tech's phone ends as a worker who can sign in, or waits where somebody sees it. Made-up people only. */
class FormIntakeTest : CaptureTestBase() {
    private fun phone10() = randomPhone().removePrefix("+91")

    /** The fields the Field app sends. */
    private fun typed(phone: String?, name: String = "Test Mason ${UUID.randomUUID().toString().filter { it.isLetter() }.take(6)}", vararg more: Pair<String, String>, drop: Set<String> = emptySet()) = (
        listOf(
            "worker.full_name" to name, "worker.age_declared" to "34", "worker.preferred_language" to "te", "enrollment.membership_term" to "1y",
            "consent.enrollment" to "given", "consent.benefit_tracking" to "given", "consent.notice_version" to "2026-12-draft-1", "consent.language" to "te", "consent.method" to "app_tap",
        ) + listOfNotNull(phone?.let { "worker.phone" to it }) + more
        ).filter { it.first !in drop }.map { Triple(it.first, it.second, "typed") }

    private fun record(id: UUID, token: String, worker: UUID? = null): MvcResult =
        mvc.perform(post("/v1/bundles/$id/record").contentType(MediaType.APPLICATION_JSON).content(if (worker == null) "{}" else """{"worker_id":"$worker"}""").header("Authorization", "Bearer $token")).andReturn()

    private fun open(token: String): List<JsonNode> = json(mvc.perform(get("/v1/bundles?open=true&limit=200").header("Authorization", "Bearer $token")).andReturn())["items"].toList()

    private fun coordinator(region: UUID, id: UUID = UUID.randomUUID()) = jwt.issue(AuthenticatedPrincipal(id, Role.DISTRICT_COORDINATOR, listOf(region), RolePermissions.forRole(Role.DISTRICT_COORDINATOR))).token

    private fun workers(region: UUID): Int = owner.queryForObject("SELECT count(*) FROM worker WHERE region_id = ?", Int::class.java, region)!!

    @Test
    fun `a typed form becomes a worker with consents and an enrolment, who signs in with their mobile`() {
        val fx = fixture(); val phone = phone10()
        val spec = BundleSpec(fields = typed(phone, "Test Mason Ravi", "dependant[0].name" to "Test Daughter", "dependant[0].relation" to "daughter", "dependant[0].age" to "9"))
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
        assertEquals("Test Mason Ravi", me["full_name"].asText())
        // the form's own key is gone, its values are under the worker's now and still readable for the tech
        assertEquals("Test Mason Ravi", field(json(getBundle(spec.id, techTok(fx))), "worker.full_name")!!["value"].asText())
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
        val fx = fixture(); val phone = phone10()
        val first = UUID.fromString(json(createBundle(fx, BundleSpec(fields = typed(phone))))["bundle"]["worker_id"].asText())
        val same = BundleSpec(fields = typed(phone)); val other = BundleSpec(fields = typed(phone))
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
}
