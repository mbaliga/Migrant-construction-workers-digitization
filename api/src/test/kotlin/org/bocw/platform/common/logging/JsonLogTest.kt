package org.bocw.platform.common.logging

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import net.logstash.logback.argument.StructuredArguments.kv
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.MDC

/** Loads the real logback-spring.xml into a private context and inspects the JSON lines it prints. */
class JsonLogTest {
    private fun capture(block: (org.slf4j.Logger) -> Unit): List<String> {
        val buf = ByteArrayOutputStream()
        val ctx = LoggerContext()
        ctx.mdcAdapter = MDC.getMDCAdapter()   // share the global MDC so request_id set by the test is visible
        try {
            val jc = JoranConfigurator()
            jc.context = ctx
            jc.doConfigure(javaClass.classLoader.getResource("logback-spring.xml"))
            ctx.start()
            @Suppress("UNCHECKED_CAST")
            val appender = ctx.getLogger("ROOT").getAppender("JSON") as ch.qos.logback.core.OutputStreamAppender<ch.qos.logback.classic.spi.ILoggingEvent>
            appender.outputStream = buf   // capture instead of the console; encoder + decorator are the real configured ones
            block(ctx.getLogger("test.logger"))
        } finally {
            ctx.stop()
        }
        return buf.toString("UTF-8").lines().filter { it.isNotBlank() }
    }

    private val mapper = ObjectMapper()

    @Test
    fun `line is json with request_id from MDC`() {
        MDC.put("request_id", "req-json-0001")
        val lines = try { capture { it.info("hello world") } } finally { MDC.remove("request_id") }
        val json = mapper.readTree(lines.single())
        assertEquals("req-json-0001", json["request_id"].asText())
        assertEquals("hello world", json["msg"].asText())
        assertEquals("INFO", json["level"].asText())
        assertTrue(json.has("ts"))
    }

    @Test
    fun `message, arguments and exception messages are scrubbed in the output`() {
        MDC.put("request_id", "req-json-0002")
        val lines = try {
            capture { log ->
                log.info("lookup for +91 98765 43210 aadhaar 2345 6789 0124 mail ramesh@example.com")
                log.info("saved {} {}", kv("full_name", "Ramesh Kumar"), kv("social_category", "OBC"))
                log.warn("failed for name=Ramesh", IllegalArgumentException("bad value 234567890124 for phone=9876543210"))
                log.info("auth Bearer abc123def456ghi789")
            }
        } finally { MDC.remove("request_id") }
        val all = lines.joinToString("\n")
        for (secret in listOf("98765", "2345 6789", "234567890124", "ramesh@example.com", "Ramesh", "OBC", "abc123def456ghi789", "9876543210")) {
            assertFalse(all.contains(secret), "leaked $secret in $all")
        }
        assertEquals(4, lines.size)
        lines.forEach { assertEquals("req-json-0002", mapper.readTree(it)["request_id"].asText()) }
        // exception class is still visible for debugging
        assertTrue(all.contains("IllegalArgumentException"))
    }

    @Test
    fun `structured field named like personal data is masked whole`() {
        val lines = capture { it.info("event {}", kv("phone", "anything-at-all")) }
        assertFalse(lines.single().contains("anything-at-all"))
    }
}
