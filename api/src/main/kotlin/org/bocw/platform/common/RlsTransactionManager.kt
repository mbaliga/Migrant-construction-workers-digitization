package org.bocw.platform.common

import javax.sql.DataSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Applies the RLS settings of the authenticated principal at the start of EVERY transaction (@Transactional,
 * TransactionTemplate, RlsTransactions), so a service that forgets to ask for the context still runs scoped.
 * Without a principal nothing is set and RLS fails closed (no rows). RlsTransactions.run(ctx) overrides afterwards,
 * which is how login/system work widens or narrows the context explicitly. Statements run outside a transaction
 * (autocommit) never carry the context: wrap DB access to RLS-protected tables in a transaction.
 */
class RlsAwareTransactionManager(private val ds: DataSource) : JdbcTransactionManager(ds) {
    override fun doBegin(transaction: Any, definition: TransactionDefinition) {
        super.doBegin(transaction, definition)
        val principal = CurrentActor.orNull() ?: return
        val holder = TransactionSynchronizationManager.getResource(ds) as? ConnectionHolder ?: return
        RlsContext.of(principal).applyTo(holder.connection)
    }
}

@Configuration
class TransactionConfig {
    @Bean
    fun transactionManager(ds: DataSource): RlsAwareTransactionManager = RlsAwareTransactionManager(ds)
}
