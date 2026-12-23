package org.bocw.platform.crypto

import java.time.Clock
import java.util.Base64
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.DeployProfiles
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties
import org.springframework.jdbc.datasource.SimpleDriverDataSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

@Configuration
class CryptoConfig {

    @Bean
    @ConditionalOnProperty(name = ["bocw.crypto.provider"], havingValue = "local", matchIfMissing = true)
    fun localKeyService(props: AppProperties, jdbc: JdbcTemplate, tx: PlatformTransactionManager, clock: Clock, env: Environment): KeyService {
        val strict = DeployProfiles.isPublic(env)
        val defaults = AppProperties.Crypto()
        val master = resolveSecret("master key (BOCW_MASTER_KEY)", props.crypto.localMasterKey, defaults.localMasterKey, strict)
        val blind = resolveSecret("blind-index key (BOCW_BLIND_INDEX_KEY)", props.crypto.blindIndexKey, defaults.blindIndexKey, strict)
        return LocalKeyService(
            jdbc, tx,
            masterKey = Base64.getDecoder().decode(master),
            blindIndexKey = Base64.getDecoder().decode(blind),
            clock = clock,
        )
    }

    /** Fails startup under profile prod or beta when a secret is unset or equals the public dev default; elsewhere blank falls back to the dev default. */
    private fun resolveSecret(what: String, value: String, devDefault: String, strict: Boolean): String {
        if (strict) check(value.isNotBlank() && value != devDefault) { "Refusing to start under profile prod or beta: $what is unset or is the public dev default" }
        return value.ifBlank { devDefault }
    }

    /**
     * Cross-node cache eviction for [LocalKeyService] (LISTEN/NOTIFY). Uses its own unpooled connection (from the datasource settings) so
     * it never holds a pool slot. `bocw.crypto.cache-eviction-listener=false` turns it off; the cache then stays trusted for its TTL
     * (single-node development only).
     */
    @Bean
    @ConditionalOnProperty(name = ["bocw.crypto.cache-eviction-listener"], havingValue = "true", matchIfMissing = true)
    fun keyEvictionListener(keys: KeyService, dsProps: DataSourceProperties): KeyEvictionListener? {
        val local = keys as? LocalKeyService ?: return null
        val ds = dsProps.initializeDataSourceBuilder().type(SimpleDriverDataSource::class.java).build()
        return KeyEvictionListener(ds, local)
    }

    @Bean
    @ConditionalOnProperty(name = ["bocw.crypto.provider"], havingValue = "aws-kms")
    fun awsKmsKeyService(props: AppProperties): KeyService = AwsKmsKeyService(props.crypto.kmsKeyId)

    @Bean
    fun fieldCipher(keys: KeyService) = FieldCipher(keys)

    @Bean
    fun blindIndex(keys: KeyService) = BlindIndex(keys)
}
