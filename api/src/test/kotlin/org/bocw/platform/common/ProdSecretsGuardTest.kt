package org.bocw.platform.common

import org.bocw.platform.crypto.CryptoConfig
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment

class ProdSecretsGuardTest {
    private fun prod() = MockEnvironment().also { it.setActiveProfiles("prod") }

    private fun props(master: String, blind: String) = AppProperties(crypto = AppProperties.Crypto(localMasterKey = master, blindIndexKey = blind))

    @Test
    fun `prod refuses the dev or blank master and blind index keys`() {
        val dev = AppProperties.Crypto()
        val real = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it * 7 + 3).toByte() })
        val cfg = CryptoConfig()
        val jdbc = org.springframework.jdbc.core.JdbcTemplate()
        val txm = org.springframework.jdbc.datasource.DataSourceTransactionManager()
        assertThrows<IllegalStateException> { cfg.localKeyService(props(dev.localMasterKey, real), jdbc, txm, java.time.Clock.systemUTC(), prod()) }
        assertThrows<IllegalStateException> { cfg.localKeyService(props(real, dev.blindIndexKey), jdbc, txm, java.time.Clock.systemUTC(), prod()) }
        assertThrows<IllegalStateException> { cfg.localKeyService(props("", real), jdbc, txm, java.time.Clock.systemUTC(), prod()) }
        // non-prod falls back to the dev default when blank
        assertDoesNotThrow { cfg.localKeyService(props("", ""), jdbc, txm, java.time.Clock.systemUTC(), MockEnvironment()) }
    }

    @Test
    fun `prod refuses unset or dev db and object store credentials`() {
        val guard = ProdSecretsGuard()
        val storage = AppProperties.Storage(accessKey = "AKIAREAL", secretKey = "realsecret")
        val env = prod().withProperty("spring.datasource.password", "x-real-1").withProperty("spring.flyway.password", "x-real-2")
        assertDoesNotThrow { guard.prodSecretsCheck(env, AppProperties(storage = storage)) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(prod().withProperty("spring.flyway.password", "x-real-2"), AppProperties(storage = storage)) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(env, AppProperties(storage = AppProperties.Storage(accessKey = "minioadmin", secretKey = "minioadmin"))) }
        assertDoesNotThrow { guard.prodSecretsCheck(MockEnvironment(), AppProperties()) }
    }

    private fun beta(vararg more: String) = MockEnvironment().also { it.setActiveProfiles("beta", *more) }
        .withProperty("spring.datasource.password", "x-real-1").withProperty("spring.flyway.password", "x-real-2")

    private fun signIn(password: String = "", otp: String = "") = AppProperties(
        storage = AppProperties.Storage(accessKey = "AKIAREAL", secretKey = "realsecret"),
        identity = AppProperties.Identity(
            testerOtp = otp,
            devAdminLogin = AppProperties.DevAdminLogin(password.isNotEmpty(), listOf(AppProperties.DevAdmin("a@example.test", password))),
        ),
    )

    @Test
    fun `beta refuses the published secrets just like prod`() {
        val guard = ProdSecretsGuard()
        assertDoesNotThrow { guard.prodSecretsCheck(beta(), signIn()) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(beta(), AppProperties(storage = AppProperties.Storage(accessKey = "minioadmin", secretKey = "minioadmin"))) }
        val cfg = CryptoConfig()
        assertThrows<IllegalStateException> {
            cfg.localKeyService(props("", ""), org.springframework.jdbc.core.JdbcTemplate(), org.springframework.jdbc.datasource.DataSourceTransactionManager(), java.time.Clock.systemUTC(), beta())
        }
    }

    @Test
    fun `test sign-ins work only on a beta server and never with published values`() {
        val guard = ProdSecretsGuard()
        assertDoesNotThrow { guard.prodSecretsCheck(beta(), signIn(password = "a-long-generated-password", otp = "407153")) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(beta(), signIn(password = "dev-super-1234")) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(beta(), signIn(password = "short")) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(beta(), signIn(otp = "12345")) }
        fun staff(pin: String) = signIn().copy(identity = AppProperties.Identity(devAdminLogin = AppProperties.DevAdminLogin(true, listOf(AppProperties.DevAdmin("a@example.test", "a-long-generated-password", phone = "6000009101")), pin)))
        assertDoesNotThrow { guard.prodSecretsCheck(beta(), staff("730461")) }
        for (pin in listOf("", "482159", "12345")) assertThrows<IllegalStateException> { guard.prodSecretsCheck(beta(), staff(pin)) }
        // prod wins when both profiles are set, and a tester code outside beta is a configuration error
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(beta("prod"), signIn(otp = "407153")) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(beta("prod"), signIn(password = "a-long-generated-password")) }
        assertThrows<IllegalStateException> { guard.prodSecretsCheck(MockEnvironment(), signIn(otp = "407153")) }
    }
}
