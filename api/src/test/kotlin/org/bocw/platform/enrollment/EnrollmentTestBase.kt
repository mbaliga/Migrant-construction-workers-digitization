package org.bocw.platform.enrollment

import com.fasterxml.jackson.databind.JsonNode
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.crypto.KeyService
import org.bocw.platform.fieldops.FieldopsTestBase
import org.bocw.platform.identity.AdminDemo
import org.bocw.platform.todayInIndia
import org.bocw.shared.enums.DocumentAttached
import org.bocw.shared.enums.DurationUnit
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.SignatureType
import org.bocw.shared.enums.SocialCategory
import org.bocw.shared.form.FormAcknowledgement
import org.bocw.shared.form.FormAddress
import org.bocw.shared.form.FormDeclaration
import org.bocw.shared.form.FormDependantRow
import org.bocw.shared.form.FormEnclosures
import org.bocw.shared.form.FormHeader
import org.bocw.shared.form.FormItem11Bank
import org.bocw.shared.form.FormItem12Insurance
import org.bocw.shared.form.FormItem13Migrant
import org.bocw.shared.form.FormItem1Name
import org.bocw.shared.form.FormItem2Caste
import org.bocw.shared.form.FormItem3Age
import org.bocw.shared.form.FormItem4Guardian
import org.bocw.shared.form.FormItem6Nominee
import org.bocw.shared.form.FormItem9Employer
import org.bocw.shared.form.FormXXVII
import org.bocw.shared.validation.Verhoeff
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders

/** Helpers for the enrollment tests: tokens per role, calls with JSON bodies, synthetic Form XXVII data. All values are fake. */
abstract class EnrollmentTestBase : FieldopsTestBase() {
    @Autowired lateinit var cipher: FieldCipher
    @Autowired lateinit var keyService: KeyService

    /** A region with a tech + device, plus the tech's token. */
    inner class Tech(val fx: Fx) {
        val token: String = techToken(fx.techId, fx.deviceId, fx.region)
        val region: UUID get() = fx.region
    }

    fun newTechIn(region: UUID = newRegion()): Tech = Tech(fixture(region))

    fun hydToken() = adminToken("hyd@demo.bocw.example", "dev-hyd-1234")
    fun wglToken() = adminToken("wgl@demo.bocw.example", "dev-wgl-1234")
    fun stateToken() = adminToken("state@demo.bocw.example", "dev-state-1234")

    /** [params] are query parameters passed as-is (MockMvc would double-encode a hand-written query string). */
    fun call(method: HttpMethod, path: String, token: String?, body: Any? = null, params: List<Pair<String, String>> = emptyList()): MvcResult {
        val b = MockMvcRequestBuilders.request(method, path).contentType(MediaType.APPLICATION_JSON)
        params.forEach { (k, v) -> b.param(k, v) }
        if (token != null) b.header("Authorization", "Bearer $token")
        if (body != null) b.content(if (body is String) body else mapper.writeValueAsString(body))
        return mvc.perform(b).andReturn()
    }

    fun get(path: String, token: String?, vararg params: Pair<String, String>) = call(HttpMethod.GET, path, token, null, params.toList())
    fun post(path: String, token: String?, body: Any? = emptyMap<String, Any>()) = call(HttpMethod.POST, path, token, body)
    fun patch(path: String, token: String?, body: Any) = call(HttpMethod.PATCH, path, token, body)
    fun put(path: String, token: String?, body: Any) = call(HttpMethod.PUT, path, token, body)
    fun delete(path: String, token: String?, vararg params: Pair<String, String>) = call(HttpMethod.DELETE, path, token, null, params.toList())

    fun MvcResult.status() = response.status
    fun MvcResult.body(): JsonNode = mapper.readTree(response.contentAsString)
    fun MvcResult.text(): String = response.contentAsString
    fun MvcResult.expect(status: Int): MvcResult { check(response.status == status) { "expected $status but was ${response.status}: ${response.contentAsString.take(600)}" }; return this }

    var nameCounter = 0
    fun uniqueName(): String = "Fakeperson${UUID.randomUUID().toString().replace("-", "").take(8)} Testsurname"

    fun today(): LocalDate = todayInIndia()
    fun dobYearsAgo(years: Int): String = today().minusYears(years.toLong()).toString()

    fun workerBody(name: String = uniqueName(), phone: String? = randomPhone(), extra: Map<String, Any?> = emptyMap()): MutableMap<String, Any?> {
        val m = linkedMapOf<String, Any?>("full_name" to name, "dob" to dobYearsAgo(35), "gender" to "male", "trade" to "mason", "present_district" to "Hyderabad",
            "father_or_husband" to "Fake Father", "present_address" to "Plot 1, Fake Colony", "preferred_language" to "te")
        if (phone != null) m["phone"] = phone
        m.putAll(extra)
        return m
    }

    /** Creates a worker through the API as [tech] and returns the response JSON. */
    fun createWorker(tech: Tech, body: Map<String, Any?> = workerBody()): JsonNode = post("/v1/workers", tech.token, body).expect(201).body()

    fun workerId(json: JsonNode): UUID = UUID.fromString(json["worker"]["id"].asText())

    fun consent(tech: Tech, workerId: UUID, purpose: String, extra: Map<String, Any?> = emptyMap()): MvcResult =
        post("/v1/workers/$workerId/consents", tech.token, mapOf("purpose" to purpose, "notice_version" to "v1", "language" to "te", "method" to "thumbprint_on_form") + extra)

    fun giveConsents(tech: Tech, workerId: UUID) {
        consent(tech, workerId, "enrollment").status().let { check(it == 201) { "consent failed $it" } }
        consent(tech, workerId, "benefit_tracking").status().let { check(it == 201) { "consent failed $it" } }
    }

    fun activate(tech: Tech, workerId: UUID): MvcResult {
        val v = get("/v1/workers/$workerId", tech.token).expect(200).body()["version"].asInt()
        return patch("/v1/workers/$workerId", tech.token, mapOf("version" to v, "status" to "active"))
    }

    fun version(tech: Tech, workerId: UUID): Int = get("/v1/workers/$workerId", tech.token).expect(200).body()["version"].asInt()

    fun problemFields(r: MvcResult): List<Pair<String, String>> = r.body()["errors"].map { it["field"].asText() to it["code"].asText() }

    fun auditCountFor(action: String, entityId: UUID): Int =
        owner.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_id = ?", Int::class.java, action, entityId)!!

    fun jobCount(workerId: UUID, status: String = "queued"): Int =
        owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'eligibility_recompute' AND payload->>'worker_id' = ? AND status = ?", Int::class.java, workerId.toString(), status)!!

    fun aadhaar(): String = "23456789012".let { it + Verhoeff.checkDigit(it) }

    /** Synthetic Form XXVII relative to today, so age and declaration-date rules hold whenever the suite runs. */
    fun fullForm(
        name: String = uniqueName(), phone: String? = randomPhone(), aadhaarNo: String? = aadhaar(), nomineeRelation: String = "spouse",
        nomineeName: String = "Fake Spouse One", nomineeAge: Int? = 32, guardian: String? = null, term: MembershipTerm = MembershipTerm.FIVE_YEARS, reg: Int = 50, mem: Int = 60,
        category: SocialCategory? = SocialCategory.BC, ration: String? = "WAP" + UUID.randomUUID().toString().filter { it.isDigit() }.padEnd(7, '1').take(7),
    ): FormXXVII {
        val t = today()
        val declared = org.bocw.shared.date.LocalDate(t.minusDays(3).year, t.minusDays(3).monthValue, t.minusDays(3).dayOfMonth)
        val dob = t.minusYears(35)
        return FormXXVII(
            header = FormHeader(rationCardNo = ration, aadhaarNo = aadhaarNo, voterIdNo = "ABC1234567"),
            item1 = FormItem1Name(name, phone),
            item2 = FormItem2Caste(category),
            item3 = FormItem3Age(dob = org.bocw.shared.date.LocalDate(dob.year, dob.monthValue, dob.dayOfMonth), age = 35),
            item4 = FormItem4Guardian("Fake Father One"),
            item5Dependants = listOf(FormDependantRow("Fake Spouse One", "spouse", 32), FormDependantRow("Fake Child One", "son", 8), FormDependantRow("Fake Child Two", "daughter", 20)),
            item6Nominee = FormItem6Nominee(fullName = nomineeName, fatherOrHusbandName = name, age = nomineeAge, relationship = nomineeRelation, phone = "+919812345678",
                guardianName = guardian, bankAccountNo = "998877665544", ifsc = "SBIN0001234"),
            item7PermanentAddress = FormAddress("H.No 1-2, Fake Village"),
            item8PresentAddress = FormAddress("Plot 5, Fake Colony", district = "Hyderabad"),
            item9Employer = FormItem9Employer("Fake Builders Pvt Ltd", "Fake Road"),
            item10NatureOfWork = "mason",
            item11Bank = FormItem11Bank("123456789012", "State Bank of India", "Fake Branch", "Fake Town", "SBIN0001234"),
            item12Insurance = FormItem12Insurance(false, true, true),
            item13Migrant = FormItem13Migrant(true, "Fake Village", "Fake District", "Odisha", "Came for work"),
            declaration = FormDeclaration(2, DurationUnit.YEARS, "Hyderabad", declared, SignatureType.THUMB_IMPRESSION),
            enclosures = FormEnclosures(term, reg, mem, declared, listOf(DocumentAttached.PHOTOS, DocumentAttached.RATION)),
            acknowledgement = FormAcknowledgement("ACK-0042", declared, "Fake Official"),
            gender = "male", preferredLanguage = "te",
        )
    }

    fun postForm(tech: Tech, form: FormXXVII, query: String = ""): MvcResult = post("/v1/workers/from-form$query", tech.token, FormJson.write(form))

    fun advance(d: Duration) { clock.now = clock.now.plus(d) }
}
