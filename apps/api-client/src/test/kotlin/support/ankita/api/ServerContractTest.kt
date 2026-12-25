package support.ankita.api

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import support.ankita.api.model.BundleCreated
import support.ankita.api.model.DashboardResponse
import support.ankita.api.model.EmulationStartResponse
import support.ankita.api.model.ListenResponse
import support.ankita.api.model.OidcLoginBody
import support.ankita.api.model.OidcStartResponse
import support.ankita.api.model.PushOperation
import support.ankita.api.model.TechSummary
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Decodes the server-shaped samples in docs/contracts/app (the api's AppContractSamplesTest checks they are what the server DTOs
 * serialise to). A field renamed or moved on either side fails here instead of decoding silently to defaults on the phone.
 */
class ServerContractTest {
    private val dir: File = listOf("../../docs/contracts/app", "../docs/contracts/app", "docs/contracts/app").map(::File).first { it.isDirectory }
    private inline fun <reified T> decode(name: String): T = ApiJson.decodeFromString(File(dir, name).readText())

    @Test
    fun `emulation start - session id, expiry and employee code come from the nested session`() {
        val r = decode<EmulationStartResponse>("emulation_start.sample.json")
        assertEquals("0190a1b2-0000-7000-8000-000000000001", r.session.id)
        assertEquals("2026-12-09T10:10:00Z", r.session.expiresAt)
        assertEquals("EMP-0007", r.session.techEmployeeCode)
        assertEquals("eyJ.fake.token", r.accessToken)
        assertEquals(600, r.expiresIn)
    }

    @Test
    fun `a sent form - the record it became is inside the bundle`() {
        val r = decode<BundleCreated>("bundle_created.sample.json")
        assertEquals("0190a1b2-0000-7000-8000-000000000001", r.bundle.id)
        assertEquals("0190a1b2-0000-7000-8000-000000000002", r.bundle.workerId)
        assertEquals(2, r.bundle.version)
        assertNull(r.bundle.recordProblem)
        assertTrue(r.uploads.isEmpty())
    }

    @Test
    fun `dashboard - tiles with columns and rows`() {
        val d = decode<DashboardResponse>("dashboard.sample.json")
        assertEquals("overview", d.name)
        val t = d.tiles.single()
        assertEquals(listOf("bucket", "workers"), t.columns.map { it.name })
        assertEquals(2, t.rows.size)
        assertEquals("<10", (t.rows[0][1] as JsonPrimitive).content)
        assertEquals(42, t.rows[1][1].jsonPrimitive.int)
        assertEquals(1, t.suppressedGroups)
        assertEquals(listOf("category_totals"), d.omittedTiles)
    }

    @Test
    fun `listen - playable clip urls from the segments, segments without a clip skipped`() {
        val l = decode<ListenResponse>("listen.sample.json")
        assertEquals(2, l.segments.size)
        assertEquals(listOf("https://storage.example.test/tts/p/abc.wav?X-Amz-Signature=fake"), l.playableUrls())
        assertNull(l.segments[1].clip)
        assertEquals(1800L, l.segments[0].clip?.durationMs)
    }

    @Test
    fun `tech summary - every number arrives`() {
        val s = decode<TechSummary>("tech_summary.sample.json")
        assertEquals(3, s.shiftsThisWeek); assertEquals(14.5, s.hoursOnSiteThisWeek); assertTrue(s.onShiftNow)
        assertEquals(4, s.workersRegisteredThisWeek); assertEquals(6, s.enrollmentsThisWeek); assertEquals(120, s.enrollmentsTotal)
        assertEquals(12.5, s.correctionRatePct); assertEquals(1, s.flaggedCheckIns); assertEquals(9, s.renewalsDue30d); assertEquals(2, s.openConflicts)
        assertEquals("2026-12-07", s.weekStart)
    }

    @Test
    fun `oidc start and login body carry the server nonce and binding`() {
        val st = decode<OidcStartResponse>("oidc_start.sample.json")
        val body = ApiJson.parseToJsonElement(ApiJson.encodeToString(OidcLoginBody.serializer(), OidcLoginBody("tok", st.nonce, st.loginBinding))).jsonObject
        assertEquals(setOf("id_token", "nonce", "login_binding"), body.keys)
        assertEquals("YmluZGluZy1mYWtl", body["login_binding"]!!.jsonPrimitive.content)
    }

    @Test
    fun `offline create operations carry op, worker_id and data, patches stay as before`() {
        val data = kotlinx.serialization.json.buildJsonObject { put("full_name", JsonPrimitive("Test Person")) }
        val create = ApiJson.parseToJsonElement(ApiJson.encodeToString(PushOperation.serializer(), PushOperation.create("op-1", "dependant", "d-1", data, workerId = "w-1"))).jsonObject
        assertEquals(setOf("op_id", "entity", "entity_id", "op", "worker_id", "data"), create.keys)
        assertEquals("create", create["op"]!!.jsonPrimitive.content)
        val patch = ApiJson.parseToJsonElement(ApiJson.encodeToString(PushOperation.serializer(), PushOperation("op-2", "worker", "w-1", 3, data))).jsonObject
        assertEquals(setOf("op_id", "entity", "entity_id", "base_version", "patch"), patch.keys)
    }

    @Test
    fun `the PINs this app refuses are the ones the server refuses`() {
        val shared = (kotlinx.serialization.json.Json.parseToJsonElement(File(dir, "weak_pins.json").readText()) as kotlinx.serialization.json.JsonArray)
            .map { (it as kotlinx.serialization.json.JsonPrimitive).content }.toSet()
        assertEquals(shared, support.ankita.api.validation.FormRules.WEAK_PINS)
    }

    @Test
    fun `whose token it is can be read, and rubbish is nobody's`() {
        val token = listOf("{}", "{\"sub\":\"t-1\",\"role\":\"field_tech\"}", "x").joinToString(".") { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray()) }
        assertEquals("t-1", support.ankita.api.http.subjectOf(token))
        for (bad in listOf("", "a.b.c", "one")) assertEquals(null, support.ankita.api.http.subjectOf(bad))
    }
}
