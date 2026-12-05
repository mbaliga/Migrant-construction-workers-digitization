package org.bocw.platform.common

import org.springframework.http.HttpStatus
import org.springframework.security.core.context.SecurityContextHolder

class UnauthorizedException(message: String = "Authentication required", code: String = "unauthenticated") :
    ApiException(HttpStatus.UNAUTHORIZED, code, message)

class TooManyRequestsException(message: String, code: String = "too_many_requests", retryAfterSeconds: Long? = null) :
    ApiException(HttpStatus.TOO_MANY_REQUESTS, code, message, retryAfterSeconds?.let { mapOf("retry_after_seconds" to it) } ?: emptyMap())

/**
 * The authenticated caller ([AuthenticatedPrincipal], put in the SecurityContext by the identity module's JWT filter).
 * Controllers/services use this instead of touching SecurityContextHolder; RLS context and audit actor derive from it.
 */
object CurrentActor {
    fun orNull(): AuthenticatedPrincipal? =
        SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal

    fun require(): AuthenticatedPrincipal = orNull() ?: throw UnauthorizedException()

    fun require(vararg roles: Role): AuthenticatedPrincipal =
        require().also { if (it.role !in roles) throw ForbiddenException("Role not permitted") }

    fun requirePerm(perm: String): AuthenticatedPrincipal =
        require().also { if (perm !in it.perms) throw ForbiddenException("Permission required") }
}
