package org.bocw.platform.identity

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.time.Clock
import java.time.Duration
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.SecurityContributor
import org.bocw.platform.fieldops.identity.DeviceSignatureVerifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.web.filter.OncePerRequestFilter

@Configuration
class IdentityConfig {

    @Bean
    fun jwtKeys(props: AppProperties, env: Environment): JwtKeys =
        JwtKeys.load(props.jwt.privateKeyPem, allowEphemeral = !env.acceptsProfiles(Profiles.of("prod")))

    @Bean
    fun jwtService(keys: JwtKeys, props: AppProperties, clock: Clock): JwtService =
        JwtService(keys, props.jwt.issuer, Duration.ofMinutes(props.jwt.accessTtlMinutes), clock)

    @Bean
    fun deviceSignatureVerifier() = DeviceSignatureVerifier()

    /** Hash for worker PINs (bcrypt via Spring Security crypto; strength configurable, tests use a low one). */
    @Bean
    fun pinEncoder(props: AppProperties) = BCryptPasswordEncoder(props.identity.pinBcryptStrength)

    /** Installs the stateless bearer-JWT filter and, right after it, the read-only guard for emulation tokens. */
    @Bean
    fun jwtSecurityContributor(jwt: JwtService, subjects: SubjectLookup, audit: AuditService, mapper: ObjectMapper): SecurityContributor =
        SecurityContributor { http ->
            http.addFilterBefore(JwtAuthenticationFilter(jwt, subjects), UsernamePasswordAuthenticationFilter::class.java)
            http.addFilterAfter(EmulationGuardFilter(audit, mapper), JwtAuthenticationFilter::class.java)
        }
}

/**
 * Authenticates `Authorization: Bearer <jwt>`. An absent/invalid token simply leaves the request anonymous (public
 * endpoints keep working; protected ones answer 401 via the entry point). Tokens bound to a device die as soon as the
 * device is revoked; emulation tokens die as soon as their session ends (checked in the database on every request, never from
 * the verify cache). Authorities: `ROLE_<role>` and `PERM_<perm>`.
 */
class JwtAuthenticationFilter(private val jwt: JwtService, private val subjects: SubjectLookup) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val header = request.getHeader(HttpHeaders.AUTHORIZATION)
        if (header != null && header.startsWith("Bearer ", ignoreCase = true)) {
            try {
                val p = jwt.verify(header.substring(7).trim())
                val sid = p.emulationSessionId
                val live = when {
                    sid != null -> subjects.emulationActive(sid, p.impersonator!!.subject, p.subject)
                    p.deviceId != null -> subjects.deviceActive(p.deviceId!!)
                    else -> true
                }
                if (live) {
                    val authorities = listOf(SimpleGrantedAuthority("ROLE_${p.role.wire}")) + p.perms.map { SimpleGrantedAuthority("PERM_$it") }
                    SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(p, null, authorities)
                }
            } catch (e: InvalidTokenException) {
                // anonymous
            }
        }
        try {
            chain.doFilter(request, response)
        } finally {
            SecurityContextHolder.clearContext()
        }
    }
}
