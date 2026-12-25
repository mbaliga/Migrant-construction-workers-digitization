package org.bocw.platform.common

import org.springframework.http.HttpStatus
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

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

    /**
     * The caller; 401 without one. An emulation ("view as tech") principal is refused here for anything but a GET/HEAD request, so every
     * service write path rejects it even if a route were missing from EmulationGuardFilter's allow-list (defence in depth).
     */
    fun require(): AuthenticatedPrincipal {
        val p = orNull() ?: throw UnauthorizedException()
        if (p.isEmulation && !safeRequest()) throw ForbiddenException("Emulation sessions are read-only", "emulation_read_only")
        return p
    }

    private fun safeRequest(): Boolean {
        val method = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.method ?: return false
        return method == "GET" || method == "HEAD"
    }

    fun require(vararg roles: Role): AuthenticatedPrincipal =
        require().also { if (it.role !in roles && !WriteDelegation.admits(it, roles)) throw ForbiddenException("Role not permitted") }

    /** Writes are never possible under an emulation ("view as tech") token; defence in depth behind EmulationGuardFilter. */
    fun requireNotEmulated(): AuthenticatedPrincipal =
        require().also { if (it.isEmulation) throw ForbiddenException("Emulation sessions are read-only", "emulation_read_only") }

    fun requirePerm(perm: String): AuthenticatedPrincipal =
        require().also { if (perm !in it.perms) throw ForbiddenException("Permission required", "permission_required") }

    /** Like `require(roles)`, and staff among them also need [perm]; a worker acts on their own record without one. */
    fun requireStaffPerm(perm: String, vararg roles: Role): AuthenticatedPrincipal =
        require(*roles).also { if (it.role != Role.WORKER && perm !in it.perms) throw ForbiddenException("Permission required", "permission_required") }
}

/**
 * A scoped capability that lets an ADMIN pass the field-tech write checks of the worker/dependant/nominee services while the
 * admin stays the principal (so RLS uses the admin's regions and the audit log names the admin). Used by conflict resolution,
 * which applies a tech's rejected patch through the normal services. Replaces the old role swap that made audit rows claim
 * `actor_type=field_tech` for an admin id.
 */
object WriteDelegation {
    private val ADMIN_ROLES = setOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
    private val purpose = ThreadLocal<String?>()

    /** Runs [block] with the write capability of an office worker who finishes a form from the field (`detail.via = form_intake`). */
    fun <T> formIntake(block: () -> T): T = scoped("form_intake", block)

    /** Runs [block] with the `conflict_resolution` write capability. */
    fun <T> conflictResolution(block: () -> T): T = scoped("conflict_resolution", block)

    /** Runs [block] with the write capability of an office worker who works a case (`detail.via = case_work`). */
    fun <T> caseWork(block: () -> T): T = scoped("case_work", block)

    private fun <T> scoped(name: String, block: () -> T): T {
        val previous = purpose.get()
        purpose.set(name)
        try {
            return block()
        } finally {
            if (previous == null) purpose.remove() else purpose.set(previous)
        }
    }

    /** Name of the active delegation (audit detail `via`), or null. */
    fun current(): String? = purpose.get()

    /** An admin (never an emulation token) inside a delegation passes a check that admits field techs. */
    fun admits(p: AuthenticatedPrincipal, roles: Array<out Role>): Boolean =
        purpose.get() != null && !p.isEmulation && p.role in ADMIN_ROLES && Role.FIELD_TECH in roles
}
