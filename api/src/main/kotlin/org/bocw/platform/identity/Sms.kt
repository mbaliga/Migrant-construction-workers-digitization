package org.bocw.platform.identity

import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedDeque
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles

/** General SMS gateway port (OTP now; receipt/acknowledgement SMS and notifications later). [phone] is E.164 (+91XXXXXXXXXX). */
interface SmsSender {
    fun send(phone: String, message: String)
}

/** The sender used for login OTPs. It IS an [SmsSender]: the receipt SMS of the enrollment module injects either type. */
interface OtpSender : SmsSender

data class SentSms(val phone: String, val message: String, val at: Instant)

object PhoneMask {
    /** "+919876543210" -> "+91XXXXXX3210" (last 4 digits only). */
    fun mask(phone: String): String = if (phone.length <= 4) "XXXX" else "+91XXXXXX" + phone.takeLast(4)
}

/**
 * Dev/test sender: keeps messages in memory (bounded) and logs only a masked phone number. The message body (which
 * contains the OTP) is logged only when the `mock` profile is active. Selected automatically when no real
 * provider bean exists; refuses to start under profile `prod`.
 */
class MockOtpSender(private val clock: Clock, private val logBody: Boolean) : OtpSender {
    private val log = LoggerFactory.getLogger(javaClass)
    private val sent = ConcurrentLinkedDeque<SentSms>()

    override fun send(phone: String, message: String) {
        sent.addLast(SentSms(phone, message, clock.instant()))
        while (sent.size > MAX_KEPT) sent.pollFirst()
        if (logBody) log.info("MOCK SMS to {}: {}", PhoneMask.mask(phone), message)
        else log.info("MOCK SMS sent to {} (body not logged)", PhoneMask.mask(phone))
    }

    /** Test-only accessors. */
    fun messages(): List<SentSms> = sent.toList()
    fun messagesTo(phone: String): List<SentSms> = sent.filter { it.phone == phone }
    fun lastTo(phone: String): SentSms? = sent.lastOrNull { it.phone == phone }
    fun clear() = sent.clear()

    companion object {
        const val MAX_KEPT = 1000
        private val DIGITS = Regex("\\b\\d{6}\\b")
        /** Extracts the 6-digit code from a message built by [OtpService]; test helper. */
        fun codeOf(message: String): String = DIGITS.find(message)!!.value
    }
}

@Configuration
class SmsConfig {
    @Bean
    @ConditionalOnMissingBean(OtpSender::class)
    fun mockOtpSender(clock: Clock, env: Environment): MockOtpSender {
        check(!env.acceptsProfiles(Profiles.of("prod"))) { "MockOtpSender must not be used in production: provide a real OtpSender bean" }
        LoggerFactory.getLogger(SmsConfig::class.java).warn("Using MockOtpSender: no SMS is delivered")
        return MockOtpSender(clock, logBody = env.acceptsProfiles(Profiles.of("mock")))
    }
}
