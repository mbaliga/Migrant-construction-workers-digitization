package support.ankita.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import support.ankita.api.http.ApiException
import support.ankita.api.http.EtagCache
import support.ankita.api.http.Fetched
import support.ankita.api.http.HeadersInterceptor
import support.ankita.api.http.OfflineException
import support.ankita.api.http.Problem
import support.ankita.api.http.Session
import support.ankita.api.http.TokenRefreshAuthenticator
import support.ankita.api.http.TokenStore
import support.ankita.api.http.toSession
import support.ankita.api.model.*
import support.ankita.api.routing.RoleRouter
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.signing.ShiftEventSigning
import support.ankita.api.signing.Signer
import support.ankita.api.signing.TechLoginSigning
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Typed client for the endpoints the worker and field apps use (`docs/openapi.yaml`, `docs/api-overview.md`).
 * Hand-written (see DECISIONS.md): problem+json errors become [ApiException], network failures [OfflineException];
 * tokens refresh on 401; every request carries `Accept-Language`. Calls run on [Dispatchers.IO].
 *
 * Never logs bodies: requests and responses carry personal data.
 */
class BocwApi(
    val config: Config,
    private val tokens: TokenStore,
    private val etags: EtagCache,
    private val language: () -> String = { "en" },
    private val onSessionExpired: () -> Unit = {},
    private val nowMs: () -> Long = System::currentTimeMillis,
    baseClient: OkHttpClient? = null,
) {
    data class Config(
        val baseUrl: String,
        val userAgent: String = "ankita-app",
        val connectTimeoutSeconds: Long = 15,
        val readTimeoutSeconds: Long = 30,
    )

    private val base: HttpUrl = config.baseUrl.toHttpUrl()

    private val plain: OkHttpClient = (baseClient ?: OkHttpClient()).newBuilder()
        .connectTimeout(config.connectTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(config.readTimeoutSeconds, TimeUnit.SECONDS)
        .build()

    private val http: OkHttpClient = plain.newBuilder()
        .addInterceptor(HeadersInterceptor(tokens, language, config.userAgent))
        .authenticator(TokenRefreshAuthenticator(tokens, config.baseUrl, { refreshClient }, nowMs, onSessionExpired))
        .build()

    private val refreshClient: OkHttpClient by lazy {
        plain.newBuilder().addInterceptor(HeadersInterceptor(tokens, language, config.userAgent)).build()
    }

    // ---------------------------------------------------------------- worker login

    suspend fun requestOtp(phoneE164: String, purpose: String = "login"): OtpAccepted =
        send("POST", "/v1/auth/worker/otp/request", body(OtpRequestBody(phoneE164, purpose)), auth = false)

    suspend fun verifyOtp(phoneE164: String, code: String): AuthTokens =
        login(send("POST", "/v1/auth/worker/otp/verify", body(OtpVerifyBody(phoneE164, code)), auth = false))

    suspend fun pinLogin(phoneE164: String, pin: String): AuthTokens =
        login(send("POST", "/v1/auth/worker/pin/login", body(PinLoginBody(phone = phoneE164, pin = pin)), auth = false))

    /** For a worker who shares a phone or has none: the number on the labour card and the PIN. */
    suspend fun pinLoginWithCard(registrationNo: String, pin: String): AuthTokens =
        login(send("POST", "/v1/auth/worker/pin/login", body(PinLoginBody(registrationNo = registrationNo, pin = pin)), auth = false))

    /** After `worker_choice_needed`: the last digits of the worker's card or receipt say whose record it is. */
    suspend fun chooseWorker(ticket: String, lastDigits: String = "", pin: String? = null): AuthTokens =
        login(send("POST", "/v1/auth/worker/otp/choose", body(WorkerChoiceBody(ticket, lastDigits, pin)), auth = false))

    /** A one-time code handed over by staff, for a worker without a phone of their own. */
    suspend fun codeLogin(code: String): AuthTokens =
        login(send("POST", "/v1/auth/worker/code/login", body(WorkerCodeLoginBody(code, attempt)), auth = false)).also { attempt = UUID.randomUUID().toString() }

    /** The code works once. When the answer gets lost on the way, the server takes the same code again from this phone, because it knows this word. */
    @Volatile private var attempt = UUID.randomUUID().toString()

    /** Who is signed in, as the sign-in itself said: no second call, which could get lost. */
    fun signedInAs(): MeResponse? = tokens.current()?.let { s -> s.subject?.let { MeResponse(sub = it, role = s.role) } }

    suspend fun setPin(pin: String) = sendUnit("POST", "/v1/auth/worker/pin/set", body(PinSetBody(pin, tokens.current()?.refreshToken)))

    suspend fun resetPin(phoneE164: String, code: String, newPin: String) =
        sendUnit("POST", "/v1/auth/worker/pin/reset", body(PinResetBody(phoneE164, code, newPin)), auth = false)

    // ---------------------------------------------------------------- tech and admin login

    /** One-time device enrolment with the invite code; the public key comes from the Keystore signer. */
    suspend fun enrollDevice(employeeCode: String, enrollmentCode: String, signer: Signer, model: String?, androidVersion: String?): EnrollDeviceResponse =
        send(
            "POST", "/v1/devices/enroll",
            body(EnrollDeviceBody(employeeCode, enrollmentCode, Base64.getEncoder().encodeToString(signer.publicKeySpki), model, androidVersion)),
            auth = false,
        )

    /** Challenge, sign with the device key (biometric prompt on the phone), log in. */
    suspend fun techLogin(employeeCode: String, deviceId: String, signer: Signer): AuthTokens {
        val ch: TechChallengeResponse = send("POST", "/v1/auth/tech/challenge", body(TechChallengeBody(employeeCode)), auth = false)
        val sig = TechLoginSigning.signature(signer, ch.challengeId, ch.nonce, deviceId, employeeCode)
        return login(send("POST", "/v1/auth/tech/login", body(TechLoginBody(employeeCode, deviceId, ch.challengeId, sig)), auth = false))
    }

    /** The code sent to a staff number (asked for with [requestOtp]); what opens is what an admin has granted. */
    suspend fun staffVerify(phoneE164: String, code: String): StaffTicket =
        send("POST", "/v1/auth/staff/verify", body(StaffVerifyBody(phoneE164, code)), auth = false)

    /** The PIN. For field work [signer]'s public key is registered here, and [techLogin] works with it from then on. */
    suspend fun staffLogin(ticket: StaffTicket, pin: String, signer: Signer?, model: String?, androidVersion: String?): StaffSession {
        val key = signer?.let { Base64.getEncoder().encodeToString(it.publicKeySpki) }
        val s: StaffSession = send("POST", "/v1/auth/staff/login", body(StaffLoginBody(ticket.ticket, pin, key, model, androidVersion)), auth = false)
        login(AuthTokens(s.accessToken, s.refreshToken, s.expiresIn, s.tokenType, s.role))
        return s
    }

    /** Step 1 of admin OIDC sign-in: a server-issued nonce (goes into the authorization request) and its binding (kept here). */
    suspend fun adminOidcStart(): OidcStartResponse = send("POST", "/v1/auth/admin/oidc/start", "{}".toRequestBody(JSON), auth = false)

    /** Step 2: exchange the id_token (from AppAuth, PKCE) with the nonce and binding from [adminOidcStart]; each pair works once. */
    suspend fun adminOidcLogin(idToken: String, start: OidcStartResponse): AuthTokens =
        login(send("POST", "/v1/auth/admin/oidc", body(OidcLoginBody(idToken, start.nonce, start.loginBinding)), auth = false))

    /** Dev profile only on the server; the field app offers it in debug builds only. */
    suspend fun adminDevLogin(username: String, password: String): AuthTokens =
        login(send("POST", "/v1/auth/admin/login", body(AdminLoginBody(username, password)), auth = false))

    suspend fun logout() {
        val refresh = tokens.current()?.refreshToken
        try {
            if (refresh != null) sendUnit("POST", "/v1/auth/logout", body(RefreshBody(refresh)))
        } finally {
            tokens.save(null)
            etags.clear()
        }
    }

    fun isSignedIn(): Boolean = tokens.current() != null

    suspend fun me(): MeResponse = send("GET", "/v1/auth/me")

    /** `GET /v1/me/profile`, falling back to `/v1/auth/me` while the profile endpoint is not deployed (404). */
    suspend fun profile(): Profile = try {
        send("GET", "/v1/me/profile")
    } catch (e: ApiException) {
        if (e.status == 404 || e.status == 405) RoleRouter.profileFromMe(me()) else throw e
    }

    // ---------------------------------------------------------------- worker app

    /** Home screen. ETag + `If-None-Match`; offline returns the last good list marked stale. */
    suspend fun mySchemes(): Fetched<List<SchemeChip>> =
        cachedGet("me.schemes." + language(), "/v1/me/schemes", ListSerializer(SchemeChip.serializer()))

    /** Server-rendered "Listen" clips for one scheme: fallback when on-device text-to-speech lacks the language. */
    suspend fun listen(schemeCode: String, lang: String): ListenResponse =
        send("GET", url("/v1/me/schemes/${seg(schemeCode)}/listen") { addQueryParameter("lang", lang) })

    /** The signed-in worker's own record; the server picks it from the sign-in. */
    suspend fun myRecord(): Fetched<WorkerRecord> = cachedGet("me.record", "/v1/me/record", WorkerRecord.serializer())

    // ---------------------------------------------------------------- hiding, and deleting for good

    suspend fun myErasure(): MyErasure = send("GET", "/v1/me/erasure")

    /** The worker's own yes. It can be taken back with [keepMyRecord] until an admin has finished. */
    suspend fun confirmMyErasure(): MyErasure = send("POST", "/v1/me/erasure", "{}".toRequestBody(JSON))

    suspend fun keepMyRecord(): MyErasure = send("DELETE", "/v1/me/erasure")

    suspend fun erasures(): List<ErasureItem> = send("GET", "/v1/erasures", serializer = ListSerializer(ErasureItem.serializer()))

    /** A field tech who asks has said yes for the field team with it. */
    suspend fun askErasure(workerId: String, reason: String): ErasureItem = send("POST", "/v1/workers/${seg(workerId)}/erasure", body(ErasureAsk(reason)))

    suspend fun confirmErasure(workerId: String): ErasureItem = send("POST", "/v1/workers/${seg(workerId)}/erasure/confirm", "{}".toRequestBody(JSON))

    /** Hidden records in this area: where the family of a worker who cannot answer is written down. */
    suspend fun hiddenRecords(): List<HiddenRecord> = send("GET", "/v1/erasures/hidden", serializer = ListSerializer(HiddenRecord.serializer()))

    /** The family's yes, with the papers this field tech has seen. Two admins have to approve after it. */
    suspend fun familyErasure(workerId: String, yes: FamilyYes): ErasureItem = send("POST", "/v1/workers/${seg(workerId)}/erasure/family", body(yes))

    suspend fun refuseErasure(workerId: String) = sendUnit("DELETE", "/v1/workers/${seg(workerId)}/erasure", null)

    /** Takes the record out of sight. Nothing is deleted: the office can bring it back. */
    suspend fun hideWorker(workerId: String, reason: String) {
        execute(request("DELETE", url("/v1/workers/${seg(workerId)}") { addQueryParameter("reason", reason) }, null, true, null)) { }
    }

    suspend fun worker(id: String): Fetched<WorkerDetail> = cachedGet("worker.$id", "/v1/workers/${seg(id)}", WorkerDetail.serializer())

    suspend fun patchWorker(id: String, version: Int, fields: WorkerFields): WorkerWriteResponse =
        send("PATCH", "/v1/workers/${seg(id)}", body(fields.copy(version = null)), ifMatch = version)

    suspend fun nominees(workerId: String): Fetched<NomineesResponse> =
        cachedGet("nominees.$workerId", "/v1/workers/${seg(workerId)}/nominees", NomineesResponse.serializer())

    suspend fun validateNominees(workerId: String, nominees: List<NomineeRequest>): NomineeValidationResponse =
        send("POST", "/v1/workers/${seg(workerId)}/nominees/validate", body(NomineesReplaceRequest(nominees)))

    /** Replace-all; shares must total exactly 100 (checked on the phone with shared-model first). */
    suspend fun replaceNominees(workerId: String, version: Int, nominees: List<NomineeRequest>): NomineesResponse =
        send("PUT", "/v1/workers/${seg(workerId)}/nominees", body(NomineesReplaceRequest(nominees)), ifMatch = version)

    suspend fun dependants(workerId: String): Fetched<List<DependantView>> =
        cachedGet("dependants.$workerId", "/v1/workers/${seg(workerId)}/dependants", ListSerializer(DependantView.serializer()))

    suspend fun enrollments(workerId: String): Fetched<List<EnrollmentView>> =
        cachedGet("enrollments.$workerId", "/v1/workers/${seg(workerId)}/enrollments", ListSerializer(EnrollmentView.serializer()))

    /** The number on the card, once the board has given it: with it and a PIN the worker signs in without any mobile. */
    suspend fun setCardNumber(workerId: String, number: String) = sendUnit("PUT", "/v1/workers/${seg(workerId)}/card-number", body(CardNumberBody(number)))

    /** The number and the date on the card, for whoever has one: the answer to a form, a mistake put right, or a renewal. */
    suspend fun card(workerId: String, number: String, approvedOn: String, term: String, renewed: Boolean) {
        send<JsonObject>("PUT", "/v1/workers/${seg(workerId)}/card", body(CardBody(number, approvedOn, term, renewed)))
    }

    /** What became of the form at the board: `submitted`, or `rejected`. What an approval says goes to [card]. */
    suspend fun cardStep(enrollmentId: String, version: Int, status: String) {
        send<JsonObject>("PATCH", "/v1/enrollments/${seg(enrollmentId)}", body(CardStepBody(version, status)))
    }

    /** A form that was never sent is not going to the board. */
    suspend fun takeFormBack(enrollmentId: String, reason: String) = withContext(Dispatchers.IO) {
        execute(request("DELETE", url("/v1/enrollments/${seg(enrollmentId)}") { addQueryParameter("reason", reason) }, null, true, null)) { }
    }

    suspend fun consents(workerId: String): List<ConsentView> =
        send("GET", "/v1/workers/${seg(workerId)}/consents", serializer = ListSerializer(ConsentView.serializer()))

    suspend fun giveConsent(workerId: String, req: ConsentRequest): ConsentView =
        send("POST", "/v1/workers/${seg(workerId)}/consents", body(req))

    suspend fun withdrawConsent(workerId: String, consentId: String): WithdrawResponse =
        send("POST", "/v1/workers/${seg(workerId)}/consents/${seg(consentId)}/withdraw", body(JsonObject(emptyMap())))

    suspend fun claims(workerId: String? = null, limit: Int = 50): Fetched<ClaimPage> =
        cachedGet("claims.${workerId ?: "me"}", url("/v1/claims") {
            workerId?.let { addQueryParameter("worker_id", it) }
            addQueryParameter("limit", limit.toString())
        }, ClaimPage.serializer())

    suspend fun claim(id: String): ClaimView = send("GET", "/v1/claims/${seg(id)}")

    suspend fun createClaim(req: ClaimCreateRequest): ClaimView = send("POST", "/v1/claims", body(req))

    /** For staff: every claim of their area that still waits, the longest wait first. */
    suspend fun openClaims(offset: Int = 0): ClaimPage = send("GET", url("/v1/claims") { addQueryParameter("open", "true"); addQueryParameter("limit", "50"); addQueryParameter("offset", offset.toString()) })

    suspend fun claimStep(id: String, step: ClaimStepBody): ClaimView = send("PATCH", "/v1/claims/${seg(id)}/status", body(step))

    /** A claim that was only started, and goes nowhere. */
    suspend fun dropClaim(id: String, reason: String) {
        execute(request("DELETE", url("/v1/claims/${seg(id)}") { addQueryParameter("reason", reason) }, null, true, null)) { }
    }

    // ---------------------------------------------------------------- one worker's case, for staff

    suspend fun case(workerId: String): WorkerCase = send("GET", "/v1/workers/${seg(workerId)}/case")
    suspend fun casePerson(workerId: String, person: CasePersonBody) = sendUnit("PUT", "/v1/workers/${seg(workerId)}/case/person", body(person))
    suspend fun casePhone(workerId: String, phone: CasePhoneBody) = sendUnit("PUT", "/v1/workers/${seg(workerId)}/case/phone", body(phone))
    suspend fun addRelative(workerId: String, relative: CaseRelativeBody) = sendUnit("POST", "/v1/workers/${seg(workerId)}/case/family", body(relative))
    suspend fun removeRelative(workerId: String, relativeId: String) = sendUnit("DELETE", "/v1/workers/${seg(workerId)}/case/family/${seg(relativeId)}", null)
    suspend fun caseNominee(workerId: String, nominee: CaseNomineeBody) = sendUnit("PUT", "/v1/workers/${seg(workerId)}/case/nominee", body(nominee))
    suspend fun died(workerId: String, death: CaseDeathBody) = sendUnit("PUT", "/v1/workers/${seg(workerId)}/case/death", body(death))
    suspend fun aliveAfterAll(workerId: String) = sendUnit("DELETE", "/v1/workers/${seg(workerId)}/case/death", null)

    // ---------------------------------------------------------------- field tech

    suspend fun currentShift(): ShiftDto? = try {
        send("GET", "/v1/shifts/current")
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }

    /** Signed check-in/out. Safe to retry with the same [ShiftEvent]: the server answers 200 `replayed`. */
    suspend fun shiftEvent(signer: Signer, event: ShiftEvent): ShiftEventResponse {
        val path = if (event.kind == ShiftEvent.Kind.CHECK_IN) "/v1/shifts/check-in" else "/v1/shifts/check-out"
        return shiftEventSigned(event.kind, ShiftEventSigning.signedBody(signer, event))
    }

    /** Re-send a stored signed check-in/out body byte for byte (retry after a lost response or no signal). */
    suspend fun shiftEventSigned(kind: ShiftEvent.Kind, signedBody: String): ShiftEventResponse {
        val path = if (kind == ShiftEvent.Kind.CHECK_IN) "/v1/shifts/check-in" else "/v1/shifts/check-out"
        return send("POST", path, signedBody.toRequestBody(JSON))
    }

    /** Signed capture bundle from [support.ankita.api.signing.BundleSigning.seal]; idempotent on the bundle id. */
    suspend fun createBundle(sealedBody: JsonObject): BundleCreated =
        createBundle(ApiJson.encodeToString(JsonObject.serializer(), sealedBody))

    /** The sealed body as it was stored on the phone, byte for byte. */
    suspend fun createBundle(sealedBody: String): BundleCreated = send("POST", "/v1/bundles", sealedBody.toRequestBody(JSON))

    /** The tech's own forms that are nobody's record yet. */
    suspend fun openBundles(): BundlePage = send("GET", url("/v1/bundles") { addQueryParameter("open", "true"); addQueryParameter("limit", "100") })

    suspend fun bundle(id: String): BundleDetail = send("GET", "/v1/bundles/${seg(id)}")

    suspend fun correctBundle(id: String, body: FieldsPatch) = sendUnit("PATCH", "/v1/bundles/${seg(id)}/fields", body(body))

    /** Makes the form a worker's record, or adds it to the record that [said] names. */
    suspend fun bundleRecord(id: String, said: FormRecordBody = FormRecordBody()): FormRecord = send("POST", "/v1/bundles/${seg(id)}/record", body(said))

    suspend fun sync(since: String?, limit: Int = 200): SyncPage = send("GET", url("/v1/sync") {
        since?.let { addQueryParameter("since", it) }
        addQueryParameter("limit", limit.toString())
    })

    suspend fun push(ops: List<PushOperation>): PushResponse = send("POST", "/v1/sync/push", body(PushRequest(ops)))

    suspend fun techSummary(): TechSummary = send("GET", "/v1/me/tech-summary")

    /** Regions the admin can pick (assign a tech, place a new worker): all for a super admin. */
    suspend fun regions(): List<RegionRef> = send("GET", "/v1/me/regions")

    /** Exact-match lookups (`phone`, `ration_card`, `name`); free-text search runs on the synced local copy. */
    suspend fun findWorkers(phone: String? = null, name: String? = null, limit: Int = 50, offset: Int = 0): WorkerPage =
        send("GET", url("/v1/workers") {
            phone?.let { addQueryParameter("phone", it) }
            name?.let { addQueryParameter("name", it) }
            addQueryParameter("limit", limit.toString())
            addQueryParameter("offset", offset.toString())
        })

    /** One worker by the exact phone number, card number or name, in the tech's own region. The server logs the look. */
    suspend fun findRecords(phone: String? = null, registrationNo: String? = null, name: String? = null): RecordPage = send("GET", url("/v1/records") {
        phone?.let { addQueryParameter("phone", it) }
        name?.let { addQueryParameter("name", it) }
        registrationNo?.let { addQueryParameter("registration_no", it) }
        addQueryParameter("limit", "10")
    })

    /** Forms that are filled in and that nobody has sent to the board yet, renewals too: a list to work on. */
    suspend fun formsToSend(): RecordPage = send("GET", url("/v1/records") { addQueryParameter("card_status", "filled"); addQueryParameter("limit", "100") })

    suspend fun workerRecord(id: String): WorkerRecord = send("GET", "/v1/workers/${seg(id)}/record")

    /** For a worker without a phone, with the worker in front of the tech. Shown once, works once. */
    suspend fun signInCode(workerId: String): SignInCode = send("POST", "/v1/workers/${seg(workerId)}/sign-in-code", body(JsonObject(emptyMap())))

    suspend fun workerSchemes(workerId: String): List<SchemeChip> =
        send("GET", "/v1/workers/${seg(workerId)}/schemes", serializer = ListSerializer(SchemeChip.serializer()))

    // ---------------------------------------------------------------- admin

    suspend fun techs(limit: Int = 100, offset: Int = 0): TechPage = send("GET", url("/v1/admin/techs") {
        addQueryParameter("limit", limit.toString())
        addQueryParameter("offset", offset.toString())
    })

    suspend fun createTech(req: TechCreateRequest): TechItem = send("POST", "/v1/admin/techs", body(req))

    suspend fun inviteTech(techId: String, channel: String = "sms"): TechInviteResponse =
        send("POST", "/v1/admin/techs/${seg(techId)}/invite", body(TechInviteRequest(channel)))

    suspend fun enrollmentCode(techId: String): EnrollmentCodeResponse =
        send("POST", "/v1/admin/techs/${seg(techId)}/enrollment-code", body(JsonObject(emptyMap())))

    suspend fun startEmulation(techId: String, reason: String): EmulationStartResponse =
        send("POST", "/v1/admin/emulation", body(EmulationStartRequest(techId, reason)))

    suspend fun endEmulation(sessionId: String) =
        sendUnit("POST", "/v1/admin/emulation/${seg(sessionId)}/end", body(JsonObject(emptyMap())))

    suspend fun adminOverrideWorker(id: String, version: Int, fields: WorkerFields): WorkerWriteResponse {
        require(fields.reason != null) { "reason is required" }
        return send("PATCH", "/v1/admin/workers/${seg(id)}", body(fields.copy(version = null)), ifMatch = version)
    }

    suspend fun conflicts(status: String = "open", limit: Int = 50, offset: Int = 0): ConflictPage =
        send("GET", url("/v1/admin/conflicts") {
            addQueryParameter("status", status)
            addQueryParameter("limit", limit.toString())
            addQueryParameter("offset", offset.toString())
        })

    suspend fun dashboard(name: String): DashboardResponse = send("GET", "/v1/admin/dashboard/${seg(name)}")

    suspend fun adminShifts(flagged: Boolean? = null, techId: String? = null, limit: Int = 50): ShiftPage =
        send("GET", url("/v1/admin/shifts") {
            flagged?.let { addQueryParameter("flagged", it.toString()) }
            techId?.let { addQueryParameter("tech_id", it) }
            addQueryParameter("limit", limit.toString())
        })

    // ---------------------------------------------------------------- plumbing

    private fun login(t: AuthTokens): AuthTokens {
        tokens.save(t.toSession(nowMs()))
        etags.clear()
        return t
    }

    /** Installs a short-lived session (view-as-tech) directly; it has no refresh token. */
    fun useSession(session: Session?) {
        tokens.save(session)
        etags.clear()
    }

    fun currentSession(): Session? = tokens.current()

    private fun url(path: String, query: HttpUrl.Builder.() -> Unit = {}): HttpUrl {
        require('?' !in path) { "a question belongs in query: as part of the path it is sent as %3F and nothing is found" }
        return base.newBuilder().addEncodedPathSegments(path.trimStart('/')).apply(query).build()
    }

    private fun seg(s: String): String {
        require(s.isNotEmpty() && s.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "invalid path segment" }
        return s
    }

    private inline fun <reified T> body(value: T): RequestBody = ApiJson.encodeToString(serializer<T>(), value).toRequestBody(JSON)

    private suspend inline fun <reified T> send(method: String, path: String, body: RequestBody? = null, auth: Boolean = true, ifMatch: Int? = null): T =
        send(method, url(path), body, auth, ifMatch, serializer())

    private suspend inline fun <reified T> send(method: String, path: String, serializer: KSerializer<T>): T =
        send(method, url(path), null, true, null, serializer)

    private suspend inline fun <reified T> send(method: String, url: HttpUrl): T = send(method, url, null, true, null, serializer())

    private suspend fun <T> send(method: String, url: HttpUrl, body: RequestBody?, auth: Boolean, ifMatch: Int?, serializer: KSerializer<T>): T {
        val text = execute(request(method, url, body, auth, ifMatch)) { r -> r.body?.string().orEmpty() }
        return ApiJson.decodeFromString(serializer, text)
    }

    private suspend fun sendUnit(method: String, path: String, body: RequestBody?, auth: Boolean = true) {
        execute(request(method, url(path), body, auth, null)) { }
    }

    private fun request(method: String, url: HttpUrl, body: RequestBody?, auth: Boolean, ifMatch: Int?): Request =
        Request.Builder().url(url).method(method, body).apply {
            header("Accept", "application/json, application/problem+json")
            if (!auth) header(HeadersInterceptor.NO_AUTH, "1")
            if (ifMatch != null) header("If-Match", "\"$ifMatch\"")
        }.build()

    private suspend fun <R> execute(req: Request, onSuccess: (Response) -> R): R = withContext(Dispatchers.IO) {
        val response = try {
            http.newCall(req).execute()
        } catch (e: IOException) {
            throw OfflineException(e)
        }
        response.use { r ->
            if (r.isSuccessful) onSuccess(r) else throw toApiException(r)
        }
    }

    private fun toApiException(r: Response): ApiException {
        val problem = runCatching { ApiJson.decodeFromString(Problem.serializer(), r.body?.string().orEmpty()) }.getOrNull()
        return ApiException(r.code, problem)
    }

    /**
     * GET with the local copy: sends `If-None-Match` when a cached ETag exists, keeps the last good body, and on a
     * network failure, or while the server restarts, returns the cached value marked [Fetched.Source.OFFLINE_CACHE] (rethrows if nothing is cached).
     */
    private suspend fun <T> cachedGet(key: String, path: String, serializer: KSerializer<T>): Fetched<T> =
        cachedGet(key, url(path), serializer)

    private suspend fun <T> cachedGet(key: String, url: HttpUrl, serializer: KSerializer<T>): Fetched<T> = withContext(Dispatchers.IO) {
        val cacheKey = (tokens.current()?.role ?: "anon") + ":" + key
        val cached = etags.get(cacheKey)
        val req = request("GET", url, null, true, null).newBuilder().apply {
            cached?.etag?.let { header("If-None-Match", it) }
        }.build()
        val response = try {
            http.newCall(req).execute()
        } catch (e: IOException) {
            if (cached != null) {
                return@withContext Fetched(ApiJson.decodeFromString(serializer, cached.body), Fetched.Source.OFFLINE_CACHE, cached.storedAtMs)
            }
            throw OfflineException(e)
        }
        response.use { r ->
            when {
                r.code == 304 && cached != null ->
                    Fetched(ApiJson.decodeFromString(serializer, cached.body), Fetched.Source.NOT_MODIFIED, cached.storedAtMs)
                r.isSuccessful -> {
                    val text = r.body?.string().orEmpty()
                    val value = ApiJson.decodeFromString(serializer, text)
                    val now = nowMs()
                    etags.put(cacheKey, EtagCache.Entry(r.header("ETag"), text, now))
                    Fetched(value, Fetched.Source.NETWORK, now)
                }
                else -> toApiException(r).let { e ->
                    if (!e.isServerTrouble || cached == null) throw e
                    Fetched(ApiJson.decodeFromString(serializer, cached.body), Fetched.Source.OFFLINE_CACHE, cached.storedAtMs)
                }
            }
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
    }
}
