package org.bocw.platform

import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.postgresql.ds.PGSimpleDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/**
 * Shared base for DB-backed tests: ONE postgis/postgis:16-3.4 container per JVM, migrated once by the owner role.
 * Spring tests extending this class get datasource (bocw_app) and flyway (owner) properties injected.
 *
 * Note: the container's `bocw` user is a superuser (like POSTGRES_USER in docker-compose) and therefore bypasses RLS.
 * Tests that exercise RLS must use [appConnection] / [withRls], which connect as the restricted `bocw_app` role.
 */
abstract class PostgresTestBase {
    companion object {
        const val OWNER_USER = "bocw"
        const val OWNER_PASSWORD = "bocw_dev"
        const val APP_USER = "bocw_app"
        const val APP_PASSWORD = "bocw_app_dev"

        val postgres: PostgreSQLContainer<*> by lazy {
            PostgreSQLContainer(DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("bocw")
                .withUsername(OWNER_USER)
                .withPassword(OWNER_PASSWORD)
                // many cached Spring contexts (each with a Hikari pool) share this one container
                .withCommand("postgres", "-c", "max_connections=400")
                .also { it.start() }
        }

        private val migrated: Boolean by lazy {
            Flyway.configure()
                .dataSource(postgres.jdbcUrl, OWNER_USER, OWNER_PASSWORD)
                .placeholders(mapOf("app_db_password" to APP_PASSWORD))
                .load()
                .migrate()
            // off since V92, until the NGO has asked the board; kept working by the tests, which switch it on again the way the NGO would
            ownerConnection("UPDATE scheme SET deleted_at = NULL WHERE code = 'EDU_SCHOLARSHIP'")
            true
        }

        private fun ownerConnection(sql: String) {
            java.sql.DriverManager.getConnection(postgres.jdbcUrl, OWNER_USER, OWNER_PASSWORD).use { c -> c.createStatement().use { it.executeUpdate(sql) } }
        }

        private fun ensureReady() {
            check(migrated)
        }

        fun ownerDataSource(): DataSource {
            ensureReady()
            return PGSimpleDataSource().apply {
                setURL(postgres.jdbcUrl); user = OWNER_USER; password = OWNER_PASSWORD
            }
        }

        fun appDataSource(): DataSource {
            ensureReady()
            return PGSimpleDataSource().apply {
                setURL(postgres.jdbcUrl); user = APP_USER; password = APP_PASSWORD
            }
        }

        fun ownerConnection(): Connection = ownerDataSource().connection
        fun appConnection(): Connection = appDataSource().connection

        /** Runs [block] on a bocw_app connection inside a transaction with the RLS settings applied; always rolls back. */
        fun <T> withRls(
            role: String,
            regionIds: List<UUID> = emptyList(),
            userId: UUID? = null,
            block: (Connection) -> T,
        ): T = appConnection().use { c ->
            c.autoCommit = false
            try {
                c.prepareStatement(
                    "SELECT set_config('app.role', ?, true), set_config('app.region_ids', ?, true), " +
                        "set_config('app.actor_id', ?, true), set_config('app.user_id', ?, true)",
                ).use { ps ->
                    ps.setString(1, role)
                    ps.setString(2, regionIds.joinToString(","))
                    ps.setString(3, userId?.toString() ?: "")
                    ps.setString(4, userId?.toString() ?: "")
                    ps.execute()
                }
                block(c)
            } finally {
                c.rollback()
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun datasourceProperties(registry: DynamicPropertyRegistry) {
            ensureReady()
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { APP_USER }
            registry.add("spring.datasource.password") { APP_PASSWORD }
            registry.add("spring.flyway.url") { postgres.jdbcUrl }
            registry.add("spring.flyway.user") { OWNER_USER }
            registry.add("spring.flyway.password") { OWNER_PASSWORD }
            registry.add("spring.flyway.placeholders.app_db_password") { APP_PASSWORD }
            // Cached Spring contexts outlive their test class; their pollers would otherwise recover/claim jobs of other tests in the shared database.
            registry.add("bocw.jobs.runner-enabled") { "false" }
        }
    }
}
