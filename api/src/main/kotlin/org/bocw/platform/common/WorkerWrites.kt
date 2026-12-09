package org.bocw.platform.common

/**
 * The admin "add / override a worker" context (plan §6.3). The `/v1/admin/workers...` endpoints run the normal worker, family, consent and
 * enrollment services inside [run] with the admin's reason: the services then admit an admin holding `override_worker` and stamp
 * `record_source = admin_direct | admin_override`. Outside this context a state admin or district coordinator cannot write worker data.
 */
object AdminOverride {
    private val reason = ThreadLocal<String?>()

    fun <T> run(why: String, block: () -> T): T {
        val previous = reason.get()
        reason.set(why)
        try {
            return block()
        } finally {
            if (previous == null) reason.remove() else reason.set(previous)
        }
    }

    fun active(): Boolean = reason.get() != null
}

/** Who wrote the current state of a worker, dependant, nominee or enrollment row (column `record_source`, V72). */
object RecordSource {
    const val TECH_CAPTURE = "tech_capture"
    const val TECH_TYPED = "tech_typed"
    const val ADMIN_DIRECT = "admin_direct"
    const val ADMIN_OVERRIDE = "admin_override"
    const val SELF_SERVICE = "self_service"
    const val IMPORT = "import"

    /** [captured]: the write carries capture-bundle evidence. [creating]: an insert (admin_direct) rather than an update (admin_override). */
    fun of(p: AuthenticatedPrincipal, creating: Boolean, captured: Boolean = false): String = when (p.role) {
        Role.FIELD_TECH -> if (captured) TECH_CAPTURE else TECH_TYPED
        Role.WORKER -> SELF_SERVICE
        Role.SYSTEM -> IMPORT
        Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR -> if (creating) ADMIN_DIRECT else ADMIN_OVERRIDE
    }
}

/**
 * The single capability check for writes to worker data (worker, dependants, nominees, consents, enrollments). Replaces the old per-service
 * role lists. A write is allowed for:
 *  - a field tech with a real (non-emulation) token: their region is enforced by RLS;
 *  - the super admin (as before);
 *  - a state admin / district coordinator inside the admin override context ([AdminOverride]) holding `override_worker`, or inside a
 *    conflict-resolution [WriteDelegation];
 *  - the worker, only where [allowWorker] (their own nominees, consents and the self-editable fields; RLS limits them to their record).
 * Emulation ("view as tech") tokens can never write.
 */
object WorkerWrites {
    private val SCOPED_ADMINS = setOf(Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)

    fun canWriteWorker(p: AuthenticatedPrincipal, allowWorker: Boolean = false): Boolean {
        if (p.isEmulation) return false
        return when (p.role) {
            Role.FIELD_TECH, Role.SUPER_ADMIN -> true
            Role.WORKER -> allowWorker
            Role.SYSTEM -> false
            else -> p.role in SCOPED_ADMINS &&
                (WriteDelegation.current() != null || (AdminOverride.active() && Perms.OVERRIDE_WORKER in p.perms))
        }
    }

    /** The caller, or 403 (`emulation_read_only` for emulation tokens). */
    fun require(allowWorker: Boolean = false): AuthenticatedPrincipal {
        val p = CurrentActor.require()
        if (p.isEmulation) throw ForbiddenException("Emulation sessions are read-only", "emulation_read_only")
        if (!canWriteWorker(p, allowWorker)) throw ForbiddenException("Role not permitted")
        return p
    }
}
