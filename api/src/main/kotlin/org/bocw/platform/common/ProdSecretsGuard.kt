package org.bocw.platform.common

import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.context.annotation.Bean

/**
 * Under profile `prod`, database and object-store credentials must be supplied and must not be the well-known dev values.
 * Never logs the values.
 */
@Configuration
class ProdSecretsGuard {
    @Bean
    fun prodSecretsCheck(env: Environment, props: AppProperties): Any {
        if (env.acceptsProfiles(Profiles.of("prod"))) {
            val dbPassword = env.getProperty("spring.datasource.password").orEmpty()
            val flywayPassword = env.getProperty("spring.flyway.password").orEmpty()
            val storage = props.storage
            val weak = setOf("bocw_app_dev", "bocw_dev", "minioadmin")
            val bad = buildList {
                if (dbPassword.isBlank() || dbPassword in weak) add("DB_APP_PASSWORD")
                if (flywayPassword.isBlank() || flywayPassword in weak) add("DB_OWNER_PASSWORD")
                if (storage.accessKey.isNullOrBlank() || storage.accessKey in weak) add("S3_ACCESS_KEY")
                if (storage.secretKey.isNullOrBlank() || storage.secretKey in weak) add("S3_SECRET_KEY")
            }
            check(bad.isEmpty()) { "Refusing to start under profile prod: unset or dev-default credentials: ${bad.joinToString()}" }
        }
        return Any()
    }
}
