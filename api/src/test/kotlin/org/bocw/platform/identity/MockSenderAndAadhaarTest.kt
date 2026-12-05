package org.bocw.platform.identity

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import java.time.Clock
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

class MockSenderAndAadhaarTest {
    private fun captured(logBody: Boolean, block: (MockOtpSender) -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(MockOtpSender::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try { block(MockOtpSender(Clock.systemUTC(), logBody)) } finally { logger.detachAppender(appender) }
        return appender.list.map { it.formattedMessage }
    }

    @Test
    fun `outside the mock profile logs show a masked phone and never the code`() {
        val lines = captured(logBody = false) { it.send("+919876543210", "Your BOCW verification code is 482913.") }
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("+91XXXXXX3210"))
        assertFalse(lines.joinToString().contains("482913"))
        assertFalse(lines.joinToString().contains("9876543210"))
    }

    @Test
    fun `mock profile may log the body but still masks the phone`() {
        val lines = captured(logBody = true) { it.send("+919876543210", "code 482913") }
        assertTrue(lines[0].contains("482913"))
        assertFalse(lines[0].contains("9876543210"))
    }

    @Test
    fun `messages are recorded in memory for tests and bounded`() {
        val s = MockOtpSender(Clock.systemUTC(), false)
        s.send("+911", "a"); s.send("+912", "b"); s.send("+911", "c")
        assertEquals(listOf("a", "c"), s.messagesTo("+911").map { it.message })
        assertEquals("c", s.lastTo("+911")!!.message)
        assertNull(s.lastTo("+913"))
        repeat(MockOtpSender.MAX_KEPT + 10) { s.send("+914", "x") }
        assertEquals(MockOtpSender.MAX_KEPT, s.messages().size)
        s.clear(); assertTrue(s.messages().isEmpty())
        val general: SmsSender = s     // an OtpSender is usable wherever an SmsSender is (receipt SMS)
        general.send("+915", "receipt")
        assertEquals("receipt", s.lastTo("+915")!!.message)
    }

    @Test
    fun `mock aadhaar provider is deterministic, offline and consumes sessions`() {
        val p: AadhaarAuthProvider = MockAadhaarAuthProvider(Clock.systemUTC())
        val worker = UUID.randomUUID()
        val s = p.requestFaceAuth(FaceAuthRequest(worker, consentId = UUID.randomUUID()))
        val ok = p.verify(s.sessionId, "face".toByteArray())
        assertTrue(ok.success); assertNotNull(ok.token)
        assertTrue(Regex("\\d{4}").matches(ok.last4!!))
        assertFalse(p.verify(s.sessionId, "face".toByteArray()).success)             // single use
        val s2 = p.requestFaceAuth(FaceAuthRequest(worker, UUID.randomUUID()))
        val bad = p.verify(s2.sessionId, "FAIL".toByteArray())
        assertFalse(bad.success); assertNull(bad.token); assertNull(bad.last4); assertEquals("face_mismatch", bad.failureCode)
        assertEquals("unknown_session", p.verify("nope", "x".toByteArray()).failureCode)
    }
}
