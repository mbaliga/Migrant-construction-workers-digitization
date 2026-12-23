package org.bocw.platform.common

import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.context.annotation.Bean

/**
 * Under the public profiles (`prod`, `beta`), database and object-store credentials must be supplied and must not be the well-known dev values.
 * The test-only sign-ins (admin password login, shared tester code) are refused under `prod`, and under `beta` they need their own values:
 * the ones in application-dev.yml are published in the repository.
 * Never logs the values.
 */
@Configuration
class ProdSecretsGuard {
    @Bean
    fun prodSecretsCheck(env: Environment, props: AppProperties): Any {
        testSignInCheck(env, props.identity)
        if (DeployProfiles.isPublic(env)) {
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
            check(bad.isEmpty()) { "Refusing to start under profile prod or beta: unset or dev-default credentials: ${bad.joinToString()}" }
        }
        return Any()
    }

    private fun testSignInCheck(env: Environment, id: AppProperties.Identity) {
        if (id.testerOtp.isNotEmpty()) {
            check(DeployProfiles.isBeta(env)) { "bocw.identity.tester-otp is allowed only under profile beta (without prod)" }
            check(id.testerOtp.matches(Regex("[0-9]{6}"))) { "BETA_TESTER_OTP must be exactly 6 digits" }
        }
        if (id.devAdminLogin.enabled && DeployProfiles.isPublic(env)) {
            check(DeployProfiles.isBeta(env)) { "The admin password login must not be enabled under profile prod" }
            val weak = id.devAdminLogin.admins.filter { it.password.length < MIN_BETA_PASSWORD || it.password.startsWith("dev-") }
            // the sample staff numbers are published and share the tester code, so this PIN is all that keeps strangers out
            if (id.devAdminLogin.admins.any { it.phone.isNotEmpty() } || id.devAdminLogin.techPhone.isNotEmpty()) {
                check(id.devAdminLogin.staffPin.matches(Regex("[0-9]{6}")) && id.devAdminLogin.staffPin != DEV_STAFF_PIN) { "BETA_STAFF_PIN must be this server's own 6 digits" }
            }
            check(weak.isEmpty()) { "Refusing to start under profile beta: unset, short or dev-default admin password for ${weak.joinToString { it.email }}" }
        }
    }

    private companion object {
        const val MIN_BETA_PASSWORD = 16
        const val DEV_STAFF_PIN = "482159"      // application-dev.yml
    }
}
