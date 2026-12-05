package org.bocw.platform.common

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.headers.Header
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.ArraySchema
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.servers.Server
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class OpenApiConfig {
    @Bean
    fun openApi(): OpenAPI = OpenAPI()
        .info(Info().title("BOCW Welfare Platform API").version("0.1.0")
            .description(
                "Backend for the worker app, field tech app and admin console. Errors are RFC 7807 `application/problem+json` (schema `Problem`). " +
                    "Authentication is a bearer JWT (ES256) from the `Auth:` endpoints; device-signed requests are described in docs/signing.md, " +
                    "offline sync in docs/sync.md. Schemes and amounts in responses marked placeholder are NOT verified.",
            ))
        .servers(listOf(Server().url("http://localhost:8080").description("Local development")))
        .components(Components().addSecuritySchemes("bearerAuth",
            SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")
                .description("Access token from /v1/auth/worker/*, /v1/auth/tech/login or /v1/auth/admin/*; claims: sub, role, region_ids, perms, device_id.")))

    /**
     * Cross-cutting parts of the contract that cannot live on single controllers: the shared problem+json error model on every operation,
     * `401`/`403` on secured ones, an `X-Request-Id` description, and a de-duplicated tag list (two controllers share the "Sync" tag).
     */
    @Bean
    fun errorModelCustomizer(): OpenApiCustomizer = OpenApiCustomizer { api ->
        val comps = api.components ?: Components().also { api.components = it }
        comps.addSchemas("ProblemFieldError", ObjectSchema().description("One invalid field. Never echoes the submitted value.")
            .addProperty("field", StringSchema().example("worker.phone"))
            .addProperty("code", StringSchema().example("phone.format")))
        comps.addSchemas("Problem", ObjectSchema().description("RFC 7807 problem details with this API's extensions.")
            .addProperty("type", StringSchema().example("https://bocw.example/problems/validation_failed"))
            .addProperty("title", StringSchema().example("Unprocessable Entity"))
            .addProperty("status", Schema<Int>().type("integer").example(422))
            .addProperty("detail", StringSchema().example("Request validation failed"))
            .addProperty("code", StringSchema().description("Stable machine-readable error code (see docs/api-overview.md)").example("validation_failed"))
            .addProperty("request_id", StringSchema().description("Correlates with server logs and the audit log; quote it in support requests"))
            .addProperty("errors", ArraySchema().items(Schema<Any>().`$ref`("#/components/schemas/ProblemFieldError")).description("Present on 422: one entry per invalid field")))
        fun problem(description: String) = ApiResponse().description(description).content(
            Content().addMediaType(ProblemSupport.MEDIA_TYPE, MediaType().schema(Schema<Any>().`$ref`("#/components/schemas/Problem"))),
        )
        comps.addResponses("Unauthorized", problem("Missing, expired or invalid bearer token (`unauthorized` / `invalid_token`)"))
        comps.addResponses("Forbidden", problem("Authenticated but not allowed: wrong role, missing permission or outside the caller's regions"))
        comps.addResponses("Error", problem("Any other error: 400 malformed request, 404 not found (also for rows hidden by region), 409 conflict or state error, 422 validation, 429 throttled, 5xx server error"))
        comps.addResponses("InternalError", problem("Unexpected server error (`internal_error`); the body never contains stack traces or personal data"))
        api.paths?.values?.forEach { item ->
            item.readOperationsMap().values.forEach { op: Operation ->
                val responses = op.responses ?: io.swagger.v3.oas.models.responses.ApiResponses().also { op.responses = it }
                val secured = !op.security.isNullOrEmpty()
                if (secured) {
                    if (!responses.containsKey("401")) responses.addApiResponse("401", ApiResponse().`$ref`("#/components/responses/Unauthorized"))
                    if (!responses.containsKey("403")) responses.addApiResponse("403", ApiResponse().`$ref`("#/components/responses/Forbidden"))
                }
                if (!responses.containsKey("default")) responses.addApiResponse("default", ApiResponse().`$ref`("#/components/responses/Error"))
            }
        }
        api.tags = api.tags?.distinctBy { it.name }?.sortedBy { it.name }
    }
}
