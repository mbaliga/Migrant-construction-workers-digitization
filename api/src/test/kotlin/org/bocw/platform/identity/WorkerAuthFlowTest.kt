package org.bocw.platform.identity

import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

class WorkerAuthFlowTest : IdentityTestBase() {

    private fun requestOtp(phone: String, ip: String? = testIp, purpose: String? = null) =
        mvc.perform(postJson("/v1/auth/worker/otp/request", listOfNotNull("phone" to phone, purpose?.let { "purpose" to it }).toMap(), ip = ip)).andReturn()

    private fun verify(phone: String, code: String) =
        mvc.perform(postJson("/v1/auth/worker/otp/verify", mapOf("phone" to phone, "code" to code))).andReturn()

    private fun wrongCode(real: String) = if (real == "000000") "000001" else "000000"

    @Test
    fun `otp request and verify issues a worker jwt that works on me`() {
        val phone = randomPhone()
        val worker = newWorker(phone)
        val rq = requestOtp(phone)
        assertEquals(202, rq.response.status)
        val msg = sms.lastTo(phone)!!.message
        val code = MockOtpSender.codeOf(msg)
        assertEquals(6, code.length)
        val r = verify(phone, code)
        assertEquals(200, r.response.status)
        val tokens = json(r)
        assertEquals("worker", tokens["role"].asText())
        assertEquals("Bearer", tokens["token_type"].asText())
        assertNotNull(tokens["refresh_token"])
        mvc.perform(get("/v1/auth/me").header("Authorization", "Bearer ${tokens["access_token"].asText()}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sub").value(worker.toString()))
            .andExpect(jsonPath("$.role").value("worker"))
            .andExpect(jsonPath("$.perms[?(@ == 'view_pii')]").exists())
        // the code is single use
        assertEquals(401, verify(phone, code).response.status)
    }

    @Test
    fun `otp is hashed at rest`() {
        val phone = randomPhone(); newWorker(phone)
        requestOtp(phone)
        val code = MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
        val hash = owner.queryForObject("SELECT code_hash FROM otp_challenge ORDER BY created_at DESC LIMIT 1", ByteArray::class.java)!!
        assertEquals(32, hash.size)
        assertNotEquals(code, String(hash))
    }

    @Test
    fun `expired code is rejected`() {
        val phone = randomPhone(); newWorker(phone)
        requestOtp(phone)
        val code = MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
        owner.update("UPDATE otp_challenge SET expires_at = now() - interval '1 second' WHERE created_at = (SELECT max(created_at) FROM otp_challenge)")
        val r = verify(phone, code)
        assertEquals(401, r.response.status)
        assertEquals("invalid_otp", json(r)["code"].asText())
    }

    @Test
    fun `five wrong attempts lock the challenge even for the right code`() {
        val phone = randomPhone(); newWorker(phone)
        requestOtp(phone)
        val code = MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
        repeat(5) { assertEquals(401, verify(phone, wrongCode(code)).response.status) }
        val r = verify(phone, code)
        assertEquals(401, r.response.status)
        assertEquals("invalid_otp", json(r)["code"].asText())
    }

    @Test
    fun `unknown phone is indistinguishable from a registered one`() {
        val known = randomPhone(); newWorker(known)
        val unknown = randomPhone()
        val a = requestOtp(known); val b = requestOtp(unknown)
        assertEquals(a.response.status, b.response.status)
        assertEquals(a.response.contentAsString, b.response.contentAsString)
        assertNull(sms.lastTo(unknown), "no SMS is sent to unregistered numbers")
        assertNotNull(sms.lastTo(known))
        // verify: wrong code for known and any code for unknown give the same answer
        val v1 = verify(known, "123456"); val v2 = verify(unknown, "123456")
        assertEquals(v1.response.status, v2.response.status)
        assertEquals(json(v1)["code"], json(v2)["code"])
        assertEquals(json(v1)["detail"], json(v2)["detail"])
        // pin login likewise
        val p1 = mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to known, "pin" to "4821"))).andReturn()
        val p2 = mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to unknown, "pin" to "4821"))).andReturn()
        assertEquals(401, p1.response.status)
        assertEquals(p1.response.contentAsString.replace(Regex("\"request_id\":\"[^\"]*\""), ""), p2.response.contentAsString.replace(Regex("\"request_id\":\"[^\"]*\""), ""))
    }

    @Test
    fun `deceased workers cannot log in and malformed phone is a 400`() {
        val phone = randomPhone(); newWorker(phone, status = "deceased")
        requestOtp(phone)
        assertNull(sms.lastTo(phone))
        assertEquals(400, requestOtp("12345").response.status)
    }

    @Test
    fun `otp requests are rate limited per phone and per ip`() {
        val phone = randomPhone(); newWorker(phone)
        repeat(5) { assertEquals(202, requestOtp(phone).response.status) }
        val r = requestOtp(phone)
        assertEquals(429, r.response.status)
        assertEquals("otp_rate_limited", json(r)["code"].asText())
        // per address: far above what a whole camp needs
        val ip = "10.9." + (1..200).random() + "." + (1..200).random()
        assertEquals(202, requestOtp(randomPhone(), ip = ip).response.status)
        owner.update(
            """INSERT INTO otp_challenge (id, phone_bidx, purpose, code_hash, expires_at, max_attempts, ip, created_at)
               SELECT gen_random_uuid(), decode(md5(n::text), 'hex'), 'login', decode('00', 'hex'), now(), 5, ?::inet, now() FROM generate_series(1, 600) n""", ip,
        )
        assertEquals(429, requestOtp(randomPhone(), ip = ip).response.status)
    }

    @Test
    fun `a whole camp behind one address can sign in within the hour`() {
        val ip = "10.8." + (1..200).random() + "." + (1..200).random()
        repeat(60) {
            val phone = randomPhone(); newWorker(phone)
            assertEquals(202, requestOtp(phone, ip = ip).response.status, "worker ${it + 1}")
            val code = MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
            assertEquals(200, mvc.perform(postJson("/v1/auth/worker/otp/verify", mapOf("phone" to phone, "code" to code), ip = ip)).andReturn().response.status, "worker ${it + 1}")
        }
    }

    @Test
    fun `wrong pins also count for the address they come from, whoever they were for`() {
        val phone = randomPhone(); newWorker(phone)
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4821"), workerLogin(phone)["access_token"].asText())).andExpect(status().isNoContent)
        val ip = "10.7." + (1..200).random() + "." + (1..200).random()
        fun login(p: String, pin: String, from: String) = mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to p, "pin" to pin), ip = from)).andReturn()
        repeat(29) { assertEquals(401, login(randomPhone(), "7391", ip).response.status) }
        assertEquals(200, login(phone, "4821", ip).response.status, "a right pin does not count")
        assertEquals(401, login(randomPhone(), "7391", ip).response.status)
        val paused = login(phone, "4821", ip)
        assertEquals(429, paused.response.status, "thirty wrong ones: this address waits, even with a right pin")
        assertEquals("sign_in_paused", json(paused)["code"].asText())
        assertEquals(200, login(phone, "4821", "10.6.1.1").response.status, "everybody else is let in")
        // the way in by code stays open for the people behind that address
        assertEquals(202, requestOtp(phone, ip = ip).response.status)
        assertEquals(200, mvc.perform(postJson("/v1/auth/worker/otp/verify", mapOf("phone" to phone, "code" to MockOtpSender.codeOf(sms.lastTo(phone)!!.message)), ip = ip)).andReturn().response.status)
        // an hour later the address may try again, until the limit for the day
        owner.update("UPDATE signin_try SET at = at - interval '61 minutes' WHERE address = ?", ip)
        assertEquals(200, login(phone, "4821", ip).response.status)
        owner.update("INSERT INTO signin_try (kind, address, at) SELECT 'pin', ?, now() - interval '5 hours' FROM generate_series(1, 70)", ip)
        assertEquals(429, login(phone, "4821", ip).response.status)
    }

    @Test
    fun `many wrong pins from everywhere leave fewer tries for each address, and shut nobody out`() {
        val phone = randomPhone(); newWorker(phone)
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4821"), workerLogin(phone)["access_token"].asText())).andExpect(status().isNoContent)
        try {
            owner.update("INSERT INTO signin_try (kind, address, at) SELECT 'pin', '10.5.0.' || n, now() FROM generate_series(1, 500) n")
            fun login(pin: String, from: String) = mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to phone, "pin" to pin), ip = from)).andReturn().response.status
            assertEquals(200, login("4821", "10.8.1.1"), "somebody who types their PIN right is let in, whatever the others do")
            repeat(5) { assertEquals(401, mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to randomPhone(), "pin" to "7391"), ip = "10.8.1.2")).andReturn().response.status) }
            assertEquals(429, login("4821", "10.8.1.2"), "five wrong ones are enough for one address now")
            assertEquals(200, login("4821", "10.8.1.1"))
            workerLogin(phone)   // by code
        } finally { owner.update("DELETE FROM signin_try WHERE address LIKE '10.5.0.%'") }
        repeat(100) { assertEquals(401, mvc.perform(postJson("/v1/auth/worker/otp/verify", mapOf("phone" to randomPhone(), "code" to "123456"))).andReturn().response.status) }
        assertEquals(429, mvc.perform(postJson("/v1/auth/worker/otp/verify", mapOf("phone" to phone, "code" to "123456"))).andReturn().response.status)
    }

    @Test
    fun `an address is one ipv4 number or one ipv6 network`() {
        assertEquals("203.0.113.9", SignInGuard.address("203.0.113.9"))
        assertEquals("203.0.113.9", SignInGuard.address("::ffff:203.0.113.9"))
        assertEquals("2001:db8:1:2::/64", SignInGuard.address("2001:db8:1:2:aaaa::1"))
        assertEquals(SignInGuard.address("2001:db8:1:2::1"), SignInGuard.address("2001:db8:1:2:ffff:1:2:3"))
        assertEquals("unknown", SignInGuard.address(null)); assertEquals("unknown", SignInGuard.address("not-an-address.example"))
    }

    @Test
    fun `pin set login and lockout with backoff`() {
        val phone = randomPhone(); val worker = newWorker(phone)
        val token = workerLogin(phone)["access_token"].asText()
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4821"), token)).andExpect(status().isNoContent)
        val hash = owner.queryForObject("SELECT pin_hash FROM worker_pin WHERE worker_id = ?", String::class.java, worker)!!
        assertTrue(hash.startsWith("\$2"), "bcrypt hash, not the PIN")
        fun login(pin: String) = mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to phone, "pin" to pin))).andReturn()
        assertEquals(200, login("4821").response.status)
        repeat(5) { assertEquals(401, login("1357").response.status) }
        // locked: even the right PIN is refused, with the same generic answer
        val locked = login("4821")
        assertEquals(401, locked.response.status)
        assertEquals("invalid_credentials", json(locked)["code"].asText())
        val until = owner.queryForObject("SELECT locked_until FROM worker_pin WHERE worker_id = ?", java.sql.Timestamp::class.java, worker)!!.toInstant()
        assertTrue(until.isAfter(Instant.now()))
        // the lock expires; failures keep doubling the next lock
        owner.update("UPDATE worker_pin SET locked_until = now() - interval '1 second' WHERE worker_id = ?", worker)
        assertEquals(401, login("1357").response.status)   // 6th failure -> 2 minute lock
        val second = owner.queryForObject("SELECT locked_until FROM worker_pin WHERE worker_id = ?", java.sql.Timestamp::class.java, worker)!!.toInstant()
        assertTrue(second.isAfter(Instant.now().plusSeconds(90)))
        owner.update("UPDATE worker_pin SET locked_until = NULL WHERE worker_id = ?", worker)
        assertEquals(200, login("4821").response.status)
        assertEquals(0, owner.queryForObject("SELECT failed_attempts FROM worker_pin WHERE worker_id = ?", Int::class.java, worker))
    }

    @Test
    fun `a burst of parallel wrong pins is cut off by the atomic lock`() {
        val phone = randomPhone(); val worker = newWorker(phone)
        val token = workerLogin(phone)["access_token"].asText()
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4821"), token)).andExpect(status().isNoContent)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(24)
        try {
            val futures = (1..48).map { n -> pool.submit<Int> { mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to phone, "pin" to "1357"), ip = "10.4.${n % 8}.1")).andReturn().response.status } }
            futures.forEach { assertEquals(401, it.get()) }
        } finally { pool.shutdown() }
        // only the attempts that won the reservation before the lock was written were evaluated: no more than the threshold
        assertEquals(5, owner.queryForObject("SELECT failed_attempts FROM worker_pin WHERE worker_id = ?", Int::class.java, worker))
        assertEquals(401, mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to phone, "pin" to "4821"))).andReturn().response.status)
    }

    @Test
    fun `pin set needs a worker token and rejects weak or malformed pins`() {
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4821"))).andExpect(status().isUnauthorized)
        val phone = randomPhone(); newWorker(phone)
        val token = workerLogin(phone)["access_token"].asText()
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "1234"), token)).andExpect(status().isBadRequest).andExpect(jsonPath("$.code").value("weak_pin"))
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "12a4"), token)).andExpect(status().isBadRequest).andExpect(jsonPath("$.code").value("invalid_pin"))
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "123"), token)).andExpect(status().isUnprocessableEntity)
        // an admin cannot set a worker pin
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4821"), superToken())).andExpect(status().isForbidden)
    }

    @Test
    fun `pin reset only through an otp and it clears a lock`() {
        val phone = randomPhone(); val worker = newWorker(phone)
        val token = workerLogin(phone)
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4821"), token["access_token"].asText())).andExpect(status().isNoContent)
        repeat(5) { mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to phone, "pin" to "9999"))) }
        // a login-purpose code cannot reset the pin
        requestOtp(phone)
        val loginCode = MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
        mvc.perform(postJson("/v1/auth/worker/pin/reset", mapOf("phone" to phone, "code" to loginCode, "new_pin" to "7390"))).andExpect(status().isUnauthorized)
        requestOtp(phone, purpose = "pin_reset")
        val code = MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
        mvc.perform(postJson("/v1/auth/worker/pin/reset", mapOf("phone" to phone, "code" to code, "new_pin" to "7390"))).andExpect(status().isNoContent)
        mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to phone, "pin" to "7390"))).andExpect(status().isOk)
        mvc.perform(postJson("/v1/auth/worker/pin/login", mapOf("phone" to phone, "pin" to "4821"))).andExpect(status().isUnauthorized)
        // sessions from before the reset are revoked
        mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to token["refresh_token"].asText()))).andExpect(status().isUnauthorized)
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM worker_pin WHERE worker_id = ?", Int::class.java, worker))
    }

    @Test
    fun `refresh rotates, reuse revokes the whole session, logout revokes`() {
        val phone = randomPhone(); val worker = newWorker(phone)
        val t1 = workerLogin(phone)
        val r1 = t1["refresh_token"].asText()
        val stored = owner.queryForObject("SELECT count(*) FROM refresh_token WHERE token_hash = sha256(?::bytea)", Int::class.java, r1.toByteArray())
        assertEquals(1, stored, "stored as SHA-256 hash only")
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM refresh_token WHERE encode(token_hash, 'escape') = ?", Int::class.java, r1))
        val t2 = json(mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to r1))).andExpect(status().isOk).andReturn())
        assertNotEquals(r1, t2["refresh_token"].asText())
        assertEquals(worker.toString(), t1["subject"].asText(), "the app needs no second call to know who signed in")
        // the answer got lost on the way: the phone asks again with the token it has, and the one nobody ever used is out
        val again = json(mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to r1))).andExpect(status().isOk).andReturn())
        val next = json(mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to again["refresh_token"].asText()))).andExpect(status().isOk).andReturn())
        // from then on the old one is a copy in somebody else's hands: refused, AND the newest token dies too
        mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to r1))).andExpect(status().isUnauthorized)
        mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to next["refresh_token"].asText()))).andExpect(status().isUnauthorized)
        mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to t2["refresh_token"].asText()))).andExpect(status().isUnauthorized)
        // logout
        val t3 = workerLogin(phone)
        mvc.perform(postJson("/v1/auth/logout", mapOf("refresh_token" to t3["refresh_token"].asText()), t3["access_token"].asText())).andExpect(status().isNoContent)
        mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to t3["refresh_token"].asText()))).andExpect(status().isUnauthorized)
        mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to "garbage"))).andExpect(status().isUnauthorized)
    }

    @Test
    fun `a copied refresh token is found out when the phone asks next`() {
        val phone = randomPhone(); newWorker(phone); val t1 = workerLogin(phone)
        fun ask(token: String) = mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to token))).andReturn()
        val phoneHas = json(ask(t1["refresh_token"].asText()))["refresh_token"].asText()
        val thief = ask(t1["refresh_token"].asText()); assertEquals(200, thief.response.status)
        assertEquals(401, ask(phoneHas).response.status)
        assertEquals(401, ask(json(thief)["refresh_token"].asText()).response.status, "the thief is out as well")
    }

    @Test
    fun `a new PIN signs the worker's other phones out, and not this one`() {
        val phone = randomPhone(); newWorker(phone)
        fun works(t: com.fasterxml.jackson.databind.JsonNode) = mvc.perform(postJson("/v1/auth/refresh", mapOf("refresh_token" to t["refresh_token"].asText()))).andReturn().response.status == 200
        val lost = workerLogin(phone); val here = workerLogin(phone)
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4826", "refresh_token" to here["refresh_token"].asText()), here["access_token"].asText())).andExpect(status().isNoContent)
        assertFalse(works(lost)); assertTrue(works(here))
        // a token that is not theirs ends nothing
        val other = randomPhone(); newWorker(other); val mine = workerLogin(phone)
        mvc.perform(postJson("/v1/auth/worker/pin/set", mapOf("pin" to "4827", "refresh_token" to workerLogin(other)["refresh_token"].asText()), mine["access_token"].asText())).andExpect(status().isNoContent)
        assertTrue(works(mine))
    }

    @Test
    fun `worker cannot reach admin endpoints and unauthenticated gets 401`() {
        val phone = randomPhone(); newWorker(phone)
        val token = workerLogin(phone)["access_token"].asText()
        mvc.perform(postJson("/v1/admin/techs/${UUID.randomUUID()}/enrollment-code", emptyMap<String, String>(), token)).andExpect(status().isForbidden)
        mvc.perform(postJson("/v1/admin/devices/${UUID.randomUUID()}/revoke", emptyMap<String, String>(), token)).andExpect(status().isForbidden)
        mvc.perform(get("/v1/admin/audit/verify").header("Authorization", "Bearer $token")).andExpect(status().isForbidden)
        mvc.perform(postJson("/v1/admin/devices/${UUID.randomUUID()}/revoke", emptyMap<String, String>())).andExpect(status().isUnauthorized)
    }
}
