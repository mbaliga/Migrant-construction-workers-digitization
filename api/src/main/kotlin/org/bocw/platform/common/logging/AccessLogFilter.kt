package org.bocw.platform.common.logging

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * One line per request: method, path, status, duration. Deliberately never reads the body, query string or headers
 * (they can carry personal data or credentials). request_id is added by the JSON layout from MDC.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class AccessLogFilter : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger("access")

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val start = System.nanoTime()
        try {
            chain.doFilter(request, response)
        } finally {
            val ms = (System.nanoTime() - start) / 1_000_000
            log.info("{} {} -> {} in {} ms", request.method, request.requestURI, response.status, ms)
        }
    }
}
