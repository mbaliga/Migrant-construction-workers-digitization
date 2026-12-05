package org.bocw.platform.common

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.servers.Server
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class OpenApiConfig {
    @Bean
    fun openApi(): OpenAPI = OpenAPI()
        .info(Info().title("BOCW Welfare Platform API").version("0.1.0")
            .description("Backend for the worker app, field tech app and admin console. Errors are RFC 7807 problem+json."))
        .servers(listOf(Server().url("http://localhost:8080").description("Local development")))
        .components(Components().addSecuritySchemes("bearerAuth",
            SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
}
