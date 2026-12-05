package org.bocw.platform.common

import java.nio.file.Files
import java.nio.file.Path
import org.bocw.platform.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get

/**
 * Serves /v3/api-docs.yaml and, when -Dopenapi.export.path is set, writes it to that file.
 * Regenerate docs/openapi.yaml with: ./gradlew :api:exportOpenApi
 *
 * Outside an export run the same test FAILS when docs/openapi.yaml differs from what the code serves, so a controller or DTO change that is
 * not followed by `./gradlew :api:exportOpenApi` breaks CI (the file is the contract the apps are built against).
 */
@SpringBootTest(properties = ["springdoc.paths-to-exclude=/test-probe/**"])   // test-only controllers never belong in the contract
@AutoConfigureMockMvc
class OpenApiExportTest : PostgresTestBase() {
    @Autowired lateinit var mvc: MockMvc

    @Test
    fun `openapi yaml is served and optionally exported`() {
        val yaml = mvc.perform(get("/v3/api-docs.yaml")).andReturn().response.contentAsString
        assertTrue(yaml.startsWith("openapi: "), "unexpected OpenAPI document")
        assertTrue(yaml.contains("BOCW Welfare Platform API"))
        val export = System.getProperty("openapi.export.path")
        if (export != null) {
            val path = Path.of(export)
            Files.createDirectories(path.parent)
            Files.writeString(path, yaml)
            return
        }
        val committed = Path.of("../docs/openapi.yaml").takeIf { Files.exists(it) } ?: Path.of("docs/openapi.yaml")
        assertTrue(Files.exists(committed), "docs/openapi.yaml is missing: run ./gradlew :api:exportOpenApi")
        assertEquals(
            Files.readString(committed).replace("\r\n", "\n"), yaml.replace("\r\n", "\n"),
            "docs/openapi.yaml is out of date: run ./gradlew :api:exportOpenApi and commit the result",
        )
    }
}
