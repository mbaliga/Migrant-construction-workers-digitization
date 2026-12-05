package org.bocw.platform.crypto

import java.time.Clock
import java.util.Base64
import org.bocw.platform.common.AppProperties
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

@Configuration
class CryptoConfig {

    @Bean
    @ConditionalOnProperty(name = ["bocw.crypto.provider"], havingValue = "local", matchIfMissing = true)
    fun localKeyService(props: AppProperties, jdbc: JdbcTemplate, tx: PlatformTransactionManager, clock: Clock, env: Environment): KeyService {
        val prod = env.acceptsProfiles(Profiles.of("prod"))
        val defaults = AppProperties.Crypto()
        val master = resolveSecret("master key (BOCW_MASTER_KEY)", props.crypto.localMasterKey, defaults.localMasterKey, prod)
        val blind = resolveSecret("blind-index key (BOCW_BLIND_INDEX_KEY)", props.crypto.blindIndexKey, defaults.blindIndexKey, prod)
        return LocalKeyService(
            jdbc, tx,
            masterKey = Base64.getDecoder().decode(master),
            blindIndexKey = Base64.getDecoder().decode(blind),
            clock = clock,
        )
    }

    /** Fails startup under profile prod when a secret is unset or equals the public dev default; outside prod blank falls back to the dev default. */
    private fun resolveSecret(what: String, value: String, devDefault: String, prod: Boolean): String {
        if (prod) check(value.isNotBlank() && value != devDefault) { "Refusing to start under profile prod: $what is unset or is the public dev default" }
        return value.ifBlank { devDefault }
    }

    @Bean
    @ConditionalOnProperty(name = ["bocw.crypto.provider"], havingValue = "aws-kms")
    fun awsKmsKeyService(props: AppProperties): KeyService = AwsKmsKeyService(props.crypto.kmsKeyId)

    @Bean
    fun fieldCipher(keys: KeyService) = FieldCipher(keys)

    @Bean
    fun blindIndex(keys: KeyService) = BlindIndex(keys)
}
