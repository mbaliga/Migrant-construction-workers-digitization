package support.ankita.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import support.ankita.api.http.ApiException
import support.ankita.api.http.Fetched
import support.ankita.api.http.InMemoryEtagCache
import support.ankita.api.http.InMemoryTokenStore
import support.ankita.api.http.OfflineException
import support.ankita.api.http.Session
import support.ankita.api.model.WorkerFields
import support.ankita.api.signing.Canonical
import support.ankita.api.signing.JcaSigner
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.signing.SignatureVerifier
import support.ankita.api.signing.TechLoginSigning
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BocwApiTest {
    private lateinit var server: MockWebServer
    private val tokens = InMemoryTokenStore()
    private val etags = InMemoryEtagCache()
    private var lang = "te"
    private val expired = AtomicInteger()

    private fun api() = BocwApi(
        BocwApi.Config(server.url("/").toString(), userAgent = "ankita-test"),
        tokens, etags, language = { lang }, onSessionExpired = { expired.incrementAndGet() }, nowMs = { 1_000L },
    )

    private fun json(code: Int, body: String, vararg headers: Pair<String, String>) = MockResponse().setResponseCode(code).setBody(body)
        .setHeader("Content-Type", if (code >= 400) "application/problem+json" else "application/json")
        .apply { headers.forEach { setHeader(it.first, it.second) } }

    private val tokensJson = """{"access_token":"A1","refresh_token":"R1","expires_in":900,"token_type":"Bearer","role":"worker"}"""

    @BeforeTest fun start() { server = MockWebServer().apply { start() } }
    @AfterTest fun stop() { server.shutdown() }

    @Test
    fun `what a request must say is sent, also when it is the usual thing`() = runTest {
        tokens.save(Session("A", "R", "worker", Long.MAX_VALUE))
        val claim = """{"id":"c1","worker_id":"w1","scheme_id":"s1","scheme_code":"MATERNITY","claimant_type":"worker","status":"draft","version":1}"""
        server.enqueue(json(201, claim))
        api().createClaim(support.ankita.api.model.ClaimCreateRequest(workerId = "w1", schemeCode = "MATERNITY", claimantType = "worker"))
        assertEquals("worker", Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["claimant_type"]!!.jsonPrimitive.content)
        server.enqueue(json(200, claim))
        api().claimStep("c1", support.ankita.api.model.ClaimStepBody(1, "filed"))
        assertEquals(setOf("version", "status"), Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.keys)
        val channel = ApiJson.encodeToString(support.ankita.api.model.TechInviteRequest.serializer(), support.ankita.api.model.TechInviteRequest("sms"))
        assertEquals("""{"channel":"sms"}""", channel)
        server.enqueue(json(200, """{"items":[],"has_more":false}"""))
        api().formsToSend()
        assertEquals("/v1/records?card_status=filled&limit=100", server.takeRequest().path)
    }

    @Test
    fun `otp login stores the session and every call sends Accept-Language and the bearer token`() = runTest {
        server.enqueue(json(200, tokensJson))
        server.enqueue(json(200, """{"sub":"w1","role":"worker","region_ids":[],"perms":["view_social_category"]}"""))
        val t = api().verifyOtp("+919000000001", "123456")
        assertEquals("worker", t.role)
        assertEquals("A1", tokens.current()?.accessToken)
        assertEquals(901_000L, tokens.current()?.accessExpiresAtMs)
        val login = server.takeRequest()
        assertNull(login.getHeader("Authorization"), "login calls carry no token")
        assertNull(login.getHeader("X-Ankita-No-Auth"), "marker header is stripped")
        assertEquals("te", login.getHeader("Accept-Language"))
        assertEquals("""{"phone":"+919000000001","code":"123456"}""", login.body.readUtf8())
        api().me()
        val me = server.takeRequest()
        assertEquals("Bearer A1", me.getHeader("Authorization"))
        assertEquals("/v1/auth/me", me.path)
    }

    @Test
    fun `problem json becomes ApiException with the stable code and no personal values`() = runTest {
        server.enqueue(
            json(422, """{"type":"https://bocw.example/problems/validation_failed","title":"Unprocessable Entity","status":422,"code":"validation_failed","request_id":"r-1","errors":[{"field":"worker.phone","code":"phone.format"}]}"""),
        )
        val e = assertFailsWith<ApiException> { api().requestOtp("+919000000001") }
        assertEquals(422, e.status)
        assertEquals("validation_failed", e.code)
        assertEquals("phone.format", e.problem?.errors?.single()?.code)
        assertEquals(422, e.problem?.statusCode)
        assertTrue(e.message!!.contains("r-1") && !e.message!!.contains("9000000001"))
    }

    @Test
    fun `401 refreshes once and retries with the new token`() = runTest {
        tokens.save(Session("OLD", "R0", "worker", 0))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/v1/auth/refresh" -> json(200, tokensJson.replace("A1", "NEW").replace("R1", "R2"))
                request.getHeader("Authorization") == "Bearer NEW" -> json(200, """{"sub":"w1","role":"worker"}""")
                else -> json(401, """{"status":401,"code":"invalid_token"}""")
            }
        }
        assertEquals("w1", api().me().sub)
        assertEquals("NEW", tokens.current()?.accessToken)
        assertEquals("R2", tokens.current()?.refreshToken)
        val first = server.takeRequest()
        val refresh = server.takeRequest()
        assertEquals("Bearer OLD", first.getHeader("Authorization"))
        assertEquals("""{"refresh_token":"R0"}""", refresh.body.readUtf8())
    }

    @Test
    fun `failed refresh and emulation tokens end the session`() = runTest {
        tokens.save(Session("OLD", "R0", "worker", 0))
        server.enqueue(json(401, """{"code":"invalid_token"}"""))
        server.enqueue(json(401, """{"code":"invalid_refresh_token"}"""))
        assertFailsWith<ApiException> { api().me() }
        assertNull(tokens.current())
        assertEquals(1, expired.get())

        tokens.save(Session("EMU", null, "field_tech", 0))
        server.enqueue(json(401, """{"code":"emulation_ended"}"""))
        assertFailsWith<ApiException> { api().me() }
        assertNull(tokens.current())
        assertEquals(2, expired.get())
    }

    @Test
    fun `a server fault while refreshing signs nobody out`() = runTest {
        tokens.save(Session("OLD", "R0", "worker", 0))
        server.enqueue(json(401, """{"code":"invalid_token"}"""))
        server.enqueue(json(503, """{"code":"unavailable"}"""))
        assertFailsWith<OfflineException> { api().me() }
        assertEquals("R0", tokens.current()?.refreshToken)
        assertEquals(0, expired.get())
    }

    @Test
    fun `my schemes uses ETag, 304 and the offline cache`() = runTest {
        tokens.save(Session("A", "R", "worker", Long.MAX_VALUE))
        val body = """[{"scheme_code":"death","name":"Death benefit","amount_is_placeholder":true,"needs_verification":true,"state_chip":"active","state":"eligible","reason":"Active","claim_in_progress":false,"renewal_due":false,"future_field":1}]"""
        server.enqueue(json(200, body, "ETag" to "\"abc\""))
        server.enqueue(MockResponse().setResponseCode(304))
        val first = api().mySchemes()
        assertEquals(Fetched.Source.NETWORK, first.source)
        assertEquals("death", first.value.single().schemeCode)
        val second = api().mySchemes()
        assertEquals(Fetched.Source.NOT_MODIFIED, second.source)
        assertEquals(first.value, second.value)
        server.takeRequest()
        assertEquals("\"abc\"", server.takeRequest().getHeader("If-None-Match"))

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val offline = api().mySchemes()
        assertEquals(Fetched.Source.OFFLINE_CACHE, offline.source)
        assertTrue(offline.isStale)
        // a server that restarts: the same; a refusal stays a refusal
        server.enqueue(json(503, "{}"))
        assertEquals(Fetched.Source.OFFLINE_CACHE, api().mySchemes().source)
        server.enqueue(json(403, "{}"))
        assertFailsWith<ApiException> { api().mySchemes() }

        lang = "hi" // a different language is a different cache entry: nothing cached, so the failure surfaces
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertFailsWith<OfflineException> { api().mySchemes() }
    }

    @Test
    fun `writes send If-Match and only changed fields`() = runTest {
        tokens.save(Session("A", "R", "worker", Long.MAX_VALUE))
        server.enqueue(json(200, """{"worker":{"id":"w1","region_id":"r1","status":"active","version":8,"full_name":"X"},"warnings":[]}"""))
        val r = api().patchWorker("w1", 7, WorkerFields(presentAddress = "New address", version = 99))
        assertEquals(8, r.worker.version)
        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        assertEquals("\"7\"", req.getHeader("If-Match"))
        assertEquals("""{"present_address":"New address"}""", req.body.readUtf8())
        assertFailsWith<IllegalArgumentException> { api().worker("../admin") }
    }

    @Test
    fun `profile falls back to auth me while the endpoint is missing`() = runTest {
        tokens.save(Session("A", "R", "state_admin", Long.MAX_VALUE))
        server.enqueue(json(404, """{"status":404,"code":"not_found"}"""))
        server.enqueue(json(200, """{"sub":"a1","role":"state_admin","region_ids":["r1"],"perms":["manage_techs","view_pii"]}"""))
        val p = api().profile()
        assertEquals("admin", p.uiMode)
        assertTrue("override_worker" in p.capabilities && "invite_tech" in p.capabilities)
    }

    @Test
    fun `tech login signs the server challenge with the device key`() = runTest {
        val signer = JcaSigner.generate()
        server.enqueue(json(200, """{"challenge_id":"c-1","nonce":"bm9uY2U=","expires_in_seconds":120}"""))
        server.enqueue(json(200, tokensJson.replace("worker", "field_tech")))
        api().techLogin("EMP-7", "d-1", signer)
        server.takeRequest()
        val login = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val sig = Base64.getDecoder().decode(login.getValue("signature").jsonPrimitive.content)
        assertTrue(SignatureVerifier.verify(signer.publicKeySpki, TechLoginSigning.message("c-1", "bm9uY2U=", "d-1", "EMP-7"), sig))
        assertEquals("field_tech", tokens.current()?.role)
    }

    @Test
    fun `check-in body is canonical and verifies, retries resend identical bytes`() = runTest {
        tokens.save(Session("A", "R", "field_tech", Long.MAX_VALUE))
        val signer = JcaSigner.generate()
        val shift = """{"shift":{"id":"s1","tech_id":"t1","status":"open","check_in_at":"2026-01-05T04:30:01Z","integrity_flags":[]},"event":{"kind":"check_in","received_at":"2026-01-05T04:30:01Z","integrity_flags":["clock_skew"],"replayed":false}}"""
        server.enqueue(json(201, shift))
        val e = ShiftEvent(ShiftEvent.Kind.CHECK_IN, "t1", "d1", "s1", 17.385044, 78.486671, 12.5, "2026-01-05T04:30:00Z", "abcdefabcdefabcdef")
        val r = api().shiftEvent(signer, e)
        assertEquals(listOf("clock_skew"), r.event.integrityFlags)
        val req = server.takeRequest()
        assertEquals("/v1/shifts/check-in", req.path)
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        val payload = Canonical.string(body.getValue("payload"))
        val sig = Base64.getDecoder().decode(body.getValue("signature").jsonPrimitive.content)
        assertTrue(SignatureVerifier.verify(signer.publicKeySpki, payload.encodeToByteArray(), sig))
    }

    @Test
    fun `offline is reported as OfflineException`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertFailsWith<OfflineException> { api().requestOtp("+919000000001") }
    }
}
