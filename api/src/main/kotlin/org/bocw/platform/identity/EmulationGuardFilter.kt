package org.bocw.platform.identity

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ProblemSupport
import org.springframework.http.HttpStatus
import org.springframework.util.AntPathMatcher
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Read-only enforcement for emulation ("view as tech") tokens, installed right after the JWT filter. Such a token may only
 * GET/HEAD the read endpoints a field tech's app uses ([ALLOWED]); everything else answers 403 `emulation_read_only` and is
 * audited as `emulation.denied_write` (actor = the real admin). Every response under emulation carries `X-Emulation-Session`
 * so the app can show its banner. Services that write also call `CurrentActor.requireNotEmulated()` (defence in depth), and
 * an emulation token has no `device_id`, so bundle and shift signatures are impossible anyway.
 */
class EmulationGuardFilter(private val audit: AuditService, private val mapper: ObjectMapper) : OncePerRequestFilter() {
    private val matcher = AntPathMatcher()

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val p = CurrentActor.orNull()
        val sid = p?.emulationSessionId
        if (sid == null) {
            chain.doFilter(request, response)
            return
        }
        response.setHeader(HEADER, sid.toString())
        val path = request.requestURI.removePrefix(request.contextPath.orEmpty())
        if (isAllowed(request.method, path)) {
            chain.doFilter(request, response)
            return
        }
        // path only (no query string): ids, never personal values
        audit.record("emulation.denied_write", "emulation_session", sid, detail = mapOf("method" to request.method.take(10), "path" to path.take(200)))
        ProblemSupport.write(mapper, request, response, HttpStatus.FORBIDDEN, "emulation_read_only", "Emulation sessions are read-only")
    }

    fun isAllowed(method: String, path: String): Boolean =
        (method == "GET" || method == "HEAD") && ALLOWED.any { matcher.match(it, path) } && DENIED.none { matcher.match(it, path) }

    companion object {
        const val HEADER = "X-Emulation-Session"

        /** What a tech's app reads: profile/claims, sync, the open shift, bundles, workers, claims. */
        val ALLOWED = listOf(
            "/v1/auth/me", "/v1/me/**", "/v1/sync", "/v1/shifts/current",
            "/v1/bundles", "/v1/bundles/**", "/v1/workers", "/v1/workers/**", "/v1/records", "/v1/records/**", "/v1/claims", "/v1/claims/**",
        )

        /** Never under emulation, even as GET: restricted fields (the tech lacks the permission anyway). */
        val DENIED = listOf("/v1/workers/*/social-category", "/v1/workers/*/aadhaar/**")
    }
}
