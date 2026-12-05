package org.bocw.platform.crypto

import java.time.Clock
import java.util.Base64
import org.bocw.platform.common.AppProperties
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

@Configuration
class CryptoConfig {

    @Bean
    @ConditionalOnProperty(name = ["bocw.crypto.provider"], havingValue = "local", matchIfMissing = true)
    fun localKeyService(props: AppProperties, jdbc: JdbcTemplate, tx: PlatformTransactionManager, clock: Clock): KeyService =
        LocalKeyService(
            jdbc, tx,
            masterKey = Base64.getDecoder().decode(props.crypto.localMasterKey),
            blindIndexKey = Base64.getDecoder().decode(props.crypto.blindIndexKey),
            clock = clock,
        )

    @Bean
    @ConditionalOnProperty(name = ["bocw.crypto.provider"], havingValue = "aws-kms")
    fun awsKmsKeyService(props: AppProperties): KeyService = AwsKmsKeyService(props.crypto.kmsKeyId)

    @Bean
    fun fieldCipher(keys: KeyService) = FieldCipher(keys)

    @Bean
    fun blindIndex(keys: KeyService) = BlindIndex(keys)
}
