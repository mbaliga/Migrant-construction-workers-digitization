package org.bocw.platform.common

import org.springframework.http.HttpStatus

/** Base for errors that map straight to problem+json. `code` is a stable machine-readable identifier. */
open class ApiException(
    val status: HttpStatus,
    val code: String,
    message: String,
    val extra: Map<String, Any?> = emptyMap(),
) : RuntimeException(message)

class NotFoundException(message: String = "Resource not found", code: String = "not_found") :
    ApiException(HttpStatus.NOT_FOUND, code, message)

class BadRequestException(message: String, code: String = "bad_request") :
    ApiException(HttpStatus.BAD_REQUEST, code, message)

class ForbiddenException(message: String = "Forbidden", code: String = "forbidden") :
    ApiException(HttpStatus.FORBIDDEN, code, message)

/** Optimistic-concurrency failure (stale `version`). */
class ConflictException(message: String, code: String = "version_conflict", extra: Map<String, Any?> = emptyMap()) :
    ApiException(HttpStatus.CONFLICT, code, message, extra)
