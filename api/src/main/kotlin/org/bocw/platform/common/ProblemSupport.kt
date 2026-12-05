package org.bocw.platform.common

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.net.URI
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail

object ProblemSupport {
    const val MEDIA_TYPE = "application/problem+json"

    fun problem(status: HttpStatus, code: String, detail: String, requestId: String? = RequestIdFilter.current()): ProblemDetail =
        ProblemDetail.forStatusAndDetail(status, detail).apply {
            type = URI.create("https://bocw.example/problems/$code")
            title = status.reasonPhrase
            setProperty("code", code)
            setProperty("request_id", requestId)
        }

    /** Writes a problem+json body from servlet-level handlers (security entry point / access denied). */
    fun write(mapper: ObjectMapper, request: HttpServletRequest, response: HttpServletResponse, status: HttpStatus, code: String, detail: String) {
        val id = (request.getAttribute(RequestIdFilter.ATTRIBUTE) as? String) ?: RequestIdFilter.current()
        response.status = status.value()
        response.contentType = MEDIA_TYPE
        mapper.writeValue(response.outputStream, problem(status, code, detail, id))
    }
}
