package org.bocw.platform.common

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/** Values for the transaction-local settings read by the RLS policies (see V1/V7 migrations). */
data class RlsContext(
    val role: Role,
    val regionIds: List<UUID> = emptyList(),
    val actorId: UUID? = null,
    val userId: UUID? = null,
) {
    companion object {
        fun system(): RlsContext = RlsContext(Role.SYSTEM)

        fun of(p: AuthenticatedPrincipal): RlsContext = RlsContext(
            role = p.role,
            regionIds = p.regionIds,
            actorId = p.subject,
            userId = if (p.role == Role.WORKER) p.subject else null,
        )
    }
}

/**
 * The single hook for request-scoped DB work: opens a transaction and sets app.role / app.region_ids /
 * app.actor_id / app.user_id with set_config(..., is_local = true) so they vanish at commit/rollback.
 */
@Component
class RlsTransactions(
    private val jdbc: JdbcTemplate,
    private val tx: TransactionTemplate,
) {
    @Suppress("UNCHECKED_CAST")
    fun <T> run(ctx: RlsContext, block: () -> T): T = tx.execute {
        apply(ctx)
        block()
    } as T

    /** Runs as the principal in the Spring SecurityContext; fails closed (no context, no access). */
    fun <T> runAsCurrent(block: () -> T): T {
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
            ?: throw IllegalStateException("no authenticated principal")
        return run(RlsContext.of(principal), block)
    }

    /** Must be called inside an existing transaction. */
    fun apply(ctx: RlsContext) {
        jdbc.queryForList(
            """SELECT set_config('app.role', ?, true), set_config('app.region_ids', ?, true),
                      set_config('app.actor_id', ?, true), set_config('app.user_id', ?, true)""",
            ctx.role.wire,
            ctx.regionIds.joinToString(","),
            ctx.actorId?.toString() ?: "",
            ctx.userId?.toString() ?: "",
        )
    }
}
