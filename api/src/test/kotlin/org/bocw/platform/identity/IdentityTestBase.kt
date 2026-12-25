package org.bocw.platform.identity

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import org.bocw.platform.PostgresTestBase
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.crypto.WorkerPiiTestRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/** Spring + Testcontainers base for identity flows: `dev` profile (demo admins), cheap bcrypt, helpers to create test subjects. */
@SpringBootTest(properties = ["bocw.identity.pin-bcrypt-strength=4", "bocw.unlinked-bundle-erasure=true"])
@AutoConfigureMockMvc
@ActiveProfiles("dev")
abstract class IdentityTestBase : PostgresTestBase() {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var columns: EncryptedColumns
    @Autowired lateinit var sms: MockOtpSender

    /** The worker's and a field tech's checks for deleting [worker] for good, straight into the database; the admin's own is the erase call. */
    fun twoChecks(worker: UUID) {
        owner.update(
            "INSERT INTO erase_request (id, worker_id, asked_by, asked_by_role, worker_confirmed_at, tech_id, tech_confirmed_at, expires_at) VALUES (?, ?, ?, 'worker', now(), ?, now(), now() + interval '30 days')",
            UUID.randomUUID(), worker, worker, newTech().first,
        )
    }

    /** All three, for tests that destroy a worker's keys without going through the API. */
    fun allChecks(worker: UUID) {
        twoChecks(worker)
        owner.update("UPDATE erase_request SET status = 'done', ended_at = now(), admin_id = (SELECT id FROM admin_user WHERE role = 'super_admin' LIMIT 1) WHERE worker_id = ? AND status = 'open'", worker)
    }

    val owner: JdbcTemplate by lazy { JdbcTemplate(ownerDataSource()) }
    private val workers by lazy { WorkerPiiTestRepository(owner, columns) }

    fun randomPhone(): String = "+919" + (100_000_000 + ThreadLocalRandom.current().nextInt(899_999_999)).toString().padStart(9, '0').take(9)

    fun newRegion(name: String = "R-" + UUID.randomUUID().toString().take(6), parent: UUID? = null): UUID {
        val id = UUID.randomUUID()
        owner.update("INSERT INTO region (id, state, district, parent_id) VALUES (?, 'TS', ?, ?)", id, name, parent)
        return id
    }

    fun newWorker(phone: String = randomPhone(), region: UUID = newRegion(), status: String = "active"): UUID {
        val id = UUID.randomUUID()
        workers.insert(id, region, "Test Worker", phone, null, null)
        // the database refuses 'active' without the worker's own enrollment + benefit_tracking consents (V30)
        if (status == "active") giveRequiredConsents(id)
        owner.update("UPDATE worker SET status = ? WHERE id = ?", status, id)
        return id
    }

    fun giveRequiredConsents(workerId: UUID) {
        listOf("enrollment", "benefit_tracking").forEach {
            owner.update(
                "INSERT INTO consent (id, worker_id, purpose, notice_version, language, given_at, method) VALUES (?, ?, ?, 'v1', 'en', now(), 'app_tap')",
                UUID.randomUUID(), workerId, it,
            )
        }
    }

    fun newTech(code: String = "T-" + UUID.randomUUID().toString().take(8), region: UUID? = null, status: String = "active"): Pair<UUID, String> {
        val id = UUID.randomUUID()
        owner.update("INSERT INTO field_tech (id, employee_code, full_name, role, assigned_region_id, status) VALUES (?, ?, 'Tech', 'field_tech', ?, ?)", id, code, region, status)
        return id to code
    }

    fun json(r: MvcResult): JsonNode = mapper.readTree(r.response.contentAsString)

    /** Each test calls from an address of its own, so that failed sign-ins of one test never count against another. */
    val testIp: String = "10.${(20..250).random()}.${(1..250).random()}.${(1..250).random()}"

    fun postJson(path: String, body: Any, token: String? = null, ip: String? = testIp) =
        post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)).apply {
            if (token != null) header("Authorization", "Bearer $token")
            if (ip != null) with { it.remoteAddr = ip; it }
        }

    fun adminToken(email: String, password: String): String {
        val r = mvc.perform(postJson("/v1/auth/admin/login", mapOf("username" to email, "password" to password))).andReturn()
        check(r.response.status == 200) { "admin login failed ${r.response.status}" }
        return json(r)["access_token"].asText()
    }

    fun superToken() = adminToken("super@demo.bocw.example", "dev-super-1234")

    /** Worker login through the real OTP flow; returns the token JSON. */
    fun workerLogin(phone: String): JsonNode {
        mvc.perform(postJson("/v1/auth/worker/otp/request", mapOf("phone" to phone))).andReturn()
        val code = MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
        val r = mvc.perform(postJson("/v1/auth/worker/otp/verify", mapOf("phone" to phone, "code" to code))).andReturn()
        check(r.response.status == 200) { "otp login failed ${r.response.status}" }
        return json(r)
    }

    fun newEcKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun sign(kp: KeyPair, message: ByteArray): String =
        Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(message) }.sign())

    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
