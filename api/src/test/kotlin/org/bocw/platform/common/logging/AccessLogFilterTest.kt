package org.bocw.platform.common.logging

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class AccessLogFilterTest {
    private val logger = LoggerFactory.getLogger("access") as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach fun attach() { appender.start(); logger.addAppender(appender) }
    @AfterEach fun detach() { logger.detachAppender(appender) }

    @Test
    fun `logs method path and status but never body or query`() {
        val req = MockHttpServletRequest("POST", "/v1/workers")
        req.queryString = "phone=9876543210"
        req.setContent("""{"full_name":"Ramesh Kumar","aadhaar":"234567890124"}""".toByteArray())
        AccessLogFilter().doFilter(req, MockHttpServletResponse(), MockFilterChain())
        val msg = appender.list.single().formattedMessage
        assertFalse(msg.contains("Ramesh") || msg.contains("234567890124") || msg.contains("9876543210"), msg)
        assertEquals(true, msg.startsWith("POST /v1/workers -> 200"))
    }
}
