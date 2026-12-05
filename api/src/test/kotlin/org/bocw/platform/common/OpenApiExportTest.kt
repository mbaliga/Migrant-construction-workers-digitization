package org.bocw.platform.common

import java.nio.file.Files
import java.nio.file.Path
import org.bocw.platform.PostgresTestBase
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
 */
@SpringBootTest
@AutoConfigureMockMvc
class OpenApiExportTest : PostgresTestBase() {
    @Autowired lateinit var mvc: MockMvc

    @Test
    fun `openapi yaml is served and optionally exported`() {
        val yaml = mvc.perform(get("/v3/api-docs.yaml")).andReturn().response.contentAsString
        assertTrue(yaml.startsWith("openapi: "), "unexpected OpenAPI document")
        assertTrue(yaml.contains("BOCW Welfare Platform API"))
        System.getProperty("openapi.export.path")?.let { target ->
            val path = Path.of(target)
            Files.createDirectories(path.parent)
            Files.writeString(path, yaml)
        }
    }
}
