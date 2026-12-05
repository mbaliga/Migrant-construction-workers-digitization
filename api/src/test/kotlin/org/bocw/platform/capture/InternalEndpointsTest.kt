package org.bocw.platform.capture

import org.bocw.platform.common.AppProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

class InternalEndpointsTest : CaptureTestBase() {
    @Test
    fun `internal endpoints require the service token and nothing else opens them`() {
        val fx = fixture()
        val tech = techTok(fx)
        val admin = superToken()
        val someJob = "01a24546-0000-7000-8000-000000000001"
        val ok = fixture("ocr_result.sample.json")

        // no credentials, wrong token (same length and different length), empty token
        for (t in listOf(null, "wrong", SERVICE_TOKEN.replaceRange(0, 1, "x"), SERVICE_TOKEN + "x", "")) {
            assertEquals(401, claim(token = t).response.status, "claim with token=$t")
            assertEquals(401, result(someJob, ok, token = t).response.status, "result with token=$t")
        }
        // user JWTs of every kind are not service credentials
        for (jwt in listOf(tech, admin)) {
            val r = mvc.perform(post("/internal/v1/jobs/claim").contentType("application/json").content("""{"worker_id":"w","kinds":["ocr"],"max":1}""").header("Authorization", "Bearer $jwt")).andReturn()
            assertEquals(401, r.response.status)
            val r2 = mvc.perform(post("/internal/v1/jobs/claim").contentType("application/json").content("""{"worker_id":"w","kinds":["ocr"],"max":1}""").header("Authorization", "Bearer $jwt").header("X-Service-Token", "nope")).andReturn()
            assertEquals(401, r2.response.status)
            assertTrue(r.response.contentType!!.startsWith("application/problem+json"))
        }
        // the right token works, with or without a (then ignored) user JWT
        assertEquals(200, claim().response.status)
        val both = mvc.perform(post("/internal/v1/jobs/claim").contentType("application/json").content("""{"worker_id":"w","kinds":["ocr"],"max":1}""").header("Authorization", "Bearer $tech").header("X-Service-Token", SERVICE_TOKEN)).andReturn()
        assertEquals(200, both.response.status)
        // and it opens nothing else: it is not a user credential
        for (path in listOf("/v1/bundles", "/v1/shifts/current", "/v1/admin/shifts", "/v1/admin/audit/verify")) {
            assertEquals(401, mvc.perform(get(path).header("X-Service-Token", SERVICE_TOKEN)).andReturn().response.status, path)
        }
        assertEquals(404, result("01a24546-0000-7000-8000-0000000000ff", ok).response.status)
    }

    @Test
    fun `internal endpoints are not part of the public OpenAPI`() {
        val doc = mvc.perform(get("/v3/api-docs")).andReturn().response.contentAsString
        assertFalse(doc.contains("/internal/"))
        assertTrue(doc.contains("/v1/bundles") && doc.contains("/v1/bundles/{id}/uploads/complete") && doc.contains("/v1/bundles/{id}/fields"))
    }

    @Test
    fun `service token comparison and configuration guards`() {
        assertTrue(ServiceAuth.matches("secret-token", "secret-token"))
        assertFalse(ServiceAuth.matches("secret-token", "secret-tokeN"))
        assertFalse(ServiceAuth.matches(null, "secret")); assertFalse(ServiceAuth.matches("", "")); assertFalse(ServiceAuth.matches("x", ""))
        val cfg = ServiceTokenConfig()
        assertThrows(IllegalStateException::class.java) { cfg.serviceTokenContributor(AppProperties(), MockEnvironment().also { it.setActiveProfiles("prod") }) }
        assertThrows(IllegalStateException::class.java) { cfg.serviceTokenContributor(AppProperties(mlWorker = AppProperties.MlWorker("")), MockEnvironment()) }
        cfg.serviceTokenContributor(AppProperties(mlWorker = AppProperties.MlWorker("a-real-random-token")), MockEnvironment().also { it.setActiveProfiles("prod") })
        cfg.serviceTokenContributor(AppProperties(), MockEnvironment())   // the dev default is fine outside prod
    }
}
