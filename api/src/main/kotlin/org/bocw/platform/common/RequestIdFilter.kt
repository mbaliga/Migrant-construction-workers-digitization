package org.bocw.platform.common

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/** Assigns every request an id (accepts a sane inbound X-Request-Id), exposes it via MDC, request attribute and response header. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val inbound = request.getHeader(HEADER)
        val id = if (inbound != null && VALID.matches(inbound)) inbound else UUID.randomUUID().toString()
        request.setAttribute(ATTRIBUTE, id)
        response.setHeader(HEADER, id)
        MDC.put(MDC_KEY, id)
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove(MDC_KEY)
        }
    }

    companion object {
        const val HEADER = "X-Request-Id"
        const val ATTRIBUTE = "bocw.requestId"
        const val MDC_KEY = "request_id"
        private val VALID = Regex("^[A-Za-z0-9._-]{8,64}$")

        fun current(): String? = MDC.get(MDC_KEY)
    }
}
