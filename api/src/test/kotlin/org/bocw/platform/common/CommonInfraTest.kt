package org.bocw.platform.common

import java.util.UUID
import org.bocw.platform.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content

@SpringBootTest
@AutoConfigureMockMvc
class CommonInfraTest : PostgresTestBase() {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var rls: RlsTransactions
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var clock: java.time.Clock

    @Test
    fun `context loads with clock bean and flyway applied as app role`() {
        assertNotNull(clock)
        assertEquals("bocw_app", jdbc.queryForObject("SELECT current_user", String::class.java))
    }

    @Test
    fun `health is public`() {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk).andExpect(jsonPath("$.status").value("UP"))
    }

    @Test
    fun `unauthenticated request yields problem json with request id`() {
        mvc.perform(get("/v1/anything").header("X-Request-Id", "test-request-0001"))
            .andExpect(status().isUnauthorized)
            .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
            .andExpect(header().string("X-Request-Id", "test-request-0001"))
            .andExpect(jsonPath("$.request_id").value("test-request-0001"))
            .andExpect(jsonPath("$.code").value("unauthenticated"))
    }

    @Test
    fun `generated request id when none supplied or invalid`() {
        mvc.perform(get("/v1/anything").header("X-Request-Id", "bad id with spaces"))
            .andExpect(header().exists("X-Request-Id"))
            .andExpect(jsonPath("$.request_id").exists())
    }

    @Test
    fun `docs ui and api docs are public`() {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk)
        val s = mvc.perform(get("/docs")).andReturn().response.status
        assert(s in 200..399) { "docs status $s" }
    }

    @Test
    fun `rls settings are transaction local`() {
        val region = UUID.randomUUID()
        val seen = rls.run(RlsContext(Role.DISTRICT_COORDINATOR, listOf(region), actorId = region)) {
            jdbc.queryForObject("SELECT current_setting('app.role') || '|' || current_setting('app.region_ids')", String::class.java)
        }
        assertEquals("district_coordinator|$region", seen)
        // after commit the setting is gone (empty string or null), never leaked to the pooled connection
        val after = jdbc.queryForObject("SELECT coalesce(current_setting('app.role', true), '')", String::class.java)
        assertEquals("", after)
    }
}
