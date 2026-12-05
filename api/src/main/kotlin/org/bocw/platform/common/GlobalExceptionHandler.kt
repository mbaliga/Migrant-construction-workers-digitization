package org.bocw.platform.common

import jakarta.validation.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.AccessDeniedException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/**
 * RFC 7807 problem+json for every error, always with `request_id`.
 * Validation errors list `field` + `code` only and never echo the rejected (possibly personal) value.
 */
@RestControllerAdvice
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiException::class)
    fun handleApi(e: ApiException): ResponseEntity<ProblemDetail> {
        val body = ProblemSupport.problem(e.status, e.code, e.message ?: e.status.reasonPhrase)
        e.extra.forEach { (k, v) -> body.setProperty(k, v) }
        return respond(body)
    }

    @ExceptionHandler(ConstraintViolationException::class)
    fun handleConstraint(e: ConstraintViolationException): ResponseEntity<ProblemDetail> {
        val errors = e.constraintViolations.map {
            mapOf("field" to it.propertyPath.toString().substringAfterLast('.'), "code" to codeOf(it.constraintDescriptor.annotation.annotationClass.simpleName))
        }
        return respond(validation(errors))
    }

    @ExceptionHandler(AccessDeniedException::class)
    fun handleDenied(e: AccessDeniedException): ResponseEntity<ProblemDetail> =
        respond(ProblemSupport.problem(HttpStatus.FORBIDDEN, "forbidden", "Access denied"))

    @ExceptionHandler(Exception::class)
    fun handleAny(e: Exception): ResponseEntity<ProblemDetail> {
        // Log the exception type only: messages may contain personal data.
        log.error("unhandled exception type={}", e.javaClass.name)
        return respond(ProblemSupport.problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Unexpected error"))
    }

    override fun handleMethodArgumentNotValid(
        ex: MethodArgumentNotValidException, headers: HttpHeaders, status: HttpStatusCode, request: WebRequest,
    ): ResponseEntity<Any> {
        val errors = ex.bindingResult.fieldErrors.map { mapOf("field" to it.field, "code" to codeOf(it.code)) } +
            ex.bindingResult.globalErrors.map { mapOf("field" to it.objectName, "code" to codeOf(it.code)) }
        return respondAny(validation(errors))
    }

    override fun handleHttpMessageNotReadable(
        ex: HttpMessageNotReadableException, headers: HttpHeaders, status: HttpStatusCode, request: WebRequest,
    ): ResponseEntity<Any> = respondAny(ProblemSupport.problem(HttpStatus.BAD_REQUEST, "malformed_body", "Request body is missing or malformed"))

    override fun handleExceptionInternal(
        ex: Exception, body: Any?, headers: HttpHeaders, statusCode: HttpStatusCode, request: WebRequest,
    ): ResponseEntity<Any> {
        val status = HttpStatus.resolve(statusCode.value()) ?: HttpStatus.INTERNAL_SERVER_ERROR
        val problem = ProblemSupport.problem(status, status.name.lowercase(), status.reasonPhrase)
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem)
    }

    private fun validation(errors: List<Map<String, String>>): ProblemDetail =
        ProblemSupport.problem(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed")
            .also { it.setProperty("errors", errors) }

    private fun codeOf(raw: String?): String = (raw ?: "invalid").replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase()

    private fun respond(body: ProblemDetail): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(body.status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body)

    private fun respondAny(body: ProblemDetail): ResponseEntity<Any> =
        ResponseEntity.status(body.status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body)
}
