package org.bocw.platform.common

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.config.Customizer
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain

/**
 * Extension point: the identity module registers a bean that installs its JWT bearer filter
 * (and anything else) on the shared chain.
 */
fun interface SecurityContributor {
    fun contribute(http: HttpSecurity)
}

@Configuration
@EnableMethodSecurity
class SecurityConfig {

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        mapper: ObjectMapper,
        contributors: ObjectProvider<SecurityContributor>,
    ): SecurityFilterChain {
        http
            .csrf { it.disable() }                       // stateless bearer-token API
            .cors(Customizer.withDefaults())
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                // authenticated even though they live under the public /v1/auth/** tree (first match wins)
                it.requestMatchers("/v1/auth/worker/pin/set", "/v1/auth/logout", "/v1/auth/me").authenticated()
                    .requestMatchers(
                    "/docs", "/docs/**", "/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/**",
                    "/actuator/health", "/actuator/health/**",
                    "/v1/auth/**",
                    "/v1/devices/enroll",     // authenticated by the one-time enrolment code, not a JWT
                ).permitAll()
                    // ml-worker: X-Service-Token only (capture.ServiceTokenFilter); no user JWT of any role qualifies
                    .requestMatchers("/internal/**").hasAuthority("SERVICE_ML_WORKER")
                    .requestMatchers("/v1/admin/**").access { auth, _ ->
                        // decided from the principal's role (not granted authorities) so any authenticated admin principal works
                        val role = (auth.get().principal as? AuthenticatedPrincipal)?.role
                        AuthorizationDecision(role == Role.SUPER_ADMIN || role == Role.STATE_ADMIN || role == Role.DISTRICT_COORDINATOR)
                    }
                    .anyRequest().authenticated()
            }
            .exceptionHandling {
                it.authenticationEntryPoint { req, res, _ ->
                    ProblemSupport.write(mapper, req, res, HttpStatus.UNAUTHORIZED, "unauthenticated", "Authentication required")
                }
                it.accessDeniedHandler { req, res, _ ->
                    ProblemSupport.write(mapper, req, res, HttpStatus.FORBIDDEN, "forbidden", "Access denied")
                }
            }
        contributors.orderedStream().forEach { it.contribute(http) }
        return http.build()
    }
}
