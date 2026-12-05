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
}
