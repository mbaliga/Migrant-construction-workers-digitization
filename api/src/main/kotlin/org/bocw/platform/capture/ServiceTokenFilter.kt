package org.bocw.platform.capture

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.security.MessageDigest
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.SecurityContributor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.web.filter.OncePerRequestFilter

/** Name of the service principal and the only authority `/internal/` paths accepts (SecurityConfig). */
object ServiceAuth {
    const val HEADER = "X-Service-Token"

    /** Sent by the ml-worker on content downloads: the `worker_id` it claimed with (must hold the job's lease). */
    const val WORKER_HEADER = "X-Ml-Worker-Id"
    const val AUTHORITY = "SERVICE_ML_WORKER"
    const val PREFIX = "/internal/"
    const val DEV_DEFAULT_TOKEN = "dev-ml-service-token"

    /** Constant-time comparison: both sides are hashed first so neither length nor content leaks through timing. */
    fun matches(provided: String?, expected: String): Boolean {
        if (provided.isNullOrEmpty() || expected.isEmpty()) return false
        val sha = MessageDigest.getInstance("SHA-256")
        return MessageDigest.isEqual(sha.digest(provided.toByteArray(Charsets.UTF_8)), sha.digest(expected.toByteArray(Charsets.UTF_8)))
    }
}

/**
 * Authenticates `/internal/` paths by the shared `X-Service-Token` ONLY. Whatever a user JWT established earlier in the chain is
 * discarded for these paths, so user tokens (any role) can never reach the ml-worker endpoints, and a service token carries no
 * user authorities anywhere else (the filter does nothing outside `/internal/`). An absent/wrong token leaves the request
 * anonymous, which the entry point answers with 401.
 */
class ServiceTokenFilter(private val expectedToken: String) : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest): Boolean = !request.requestURI.startsWith(ServiceAuth.PREFIX)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        SecurityContextHolder.clearContext()
        if (ServiceAuth.matches(request.getHeader(ServiceAuth.HEADER), expectedToken)) {
            SecurityContextHolder.getContext().authentication =
                UsernamePasswordAuthenticationToken("ml-worker", null, listOf(SimpleGrantedAuthority(ServiceAuth.AUTHORITY)))
        }
        try {
            chain.doFilter(request, response)
        } finally {
            SecurityContextHolder.clearContext()
        }
    }
}

@Configuration
class ServiceTokenConfig {
    @Bean
    fun serviceTokenContributor(props: AppProperties, env: Environment): SecurityContributor {
        val token = props.mlWorker.serviceToken
        check(token.isNotBlank()) { "bocw.ml-worker.service-token (ML_SERVICE_TOKEN) must be set" }
        check(!(env.acceptsProfiles(Profiles.of("prod")) && token == ServiceAuth.DEV_DEFAULT_TOKEN)) { "ML_SERVICE_TOKEN must not be the development default under profile prod" }
        return SecurityContributor { http ->
            http.addFilterAfter(ServiceTokenFilter(token), UsernamePasswordAuthenticationFilter::class.java)
        }
    }
}
