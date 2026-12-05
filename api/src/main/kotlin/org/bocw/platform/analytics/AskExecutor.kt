package org.bocw.platform.analytics

import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

data class RawColumn(val name: String, val type: String)

data class RawResult(val columns: List<RawColumn>, val rows: List<MutableList<Any?>>, val truncated: Boolean)

/** The database stopped the query (timeout, privilege, read-only violation, syntax/semantic error). [sqlState] is the Postgres SQLSTATE. */
class QueryFailed(val sqlState: String?, message: String) : RuntimeException(message) {
    val isTimeout: Boolean get() = sqlState == "57014" || sqlState == "55P03"
}

/**
 * Runs validated SQL as the restricted role. Defence in depth, independent of the SQL guard:
 *  - READ ONLY transaction (no write can succeed even if a statement slipped through);
 *  - `SET LOCAL ROLE bocw_analytics_ro`: no privilege on any table in `public`, SELECT on the analytics relations only;
 *  - `SET LOCAL search_path = analytics`: unqualified names resolve in the analytics schema only;
 *  - `statement_timeout` / `lock_timeout` (a JDBC query timeout backs them up) and a hard row limit (max rows + 1 fetched to flag truncation);
 *  - the caller's `app.*` RLS settings are applied first, so every view filters rows by the caller's region.
 * The transaction is always rolled back; nothing is ever committed from this path.
 */
@Component
class AskExecutor(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
    private val rls: RlsTransactions,
    private val props: AnalyticsProperties,
) {
    private val readOnlyTx = TransactionTemplate(txManager).apply { isReadOnly = true }

    fun execute(sql: String, ctx: RlsContext, maxRows: Int = props.maxRows): RawResult {
        try {
            return readOnlyTx.execute { status ->
                try {
                    rls.apply(ctx)
                    jdbc.execute(ConnectionCallback { c -> run(c, sql, maxRows) })
                } finally {
                    status.setRollbackOnly()
                }
            }!!
        } catch (e: QueryFailed) {
            throw e
        } catch (e: Exception) {
            throw translate(e)
        }
    }

    private fun run(c: Connection, sql: String, maxRows: Int): RawResult {
        c.createStatement().use { st ->
            st.execute("SET LOCAL ROLE bocw_analytics_ro")
            st.execute("SET LOCAL search_path = analytics")
            st.execute("SET LOCAL statement_timeout = ${props.statementTimeoutMs}")
            st.execute("SET LOCAL lock_timeout = ${props.lockTimeoutMs}")
        }
        c.prepareStatement(sql).use { ps ->
            ps.maxRows = maxRows + 1
            ps.fetchSize = minOf(maxRows + 1, 500)
            ps.queryTimeout = (props.statementTimeoutMs / 1000).toInt() + 2
            ps.executeQuery().use { rs -> return read(rs, maxRows) }
        }
    }

    private fun read(rs: ResultSet, maxRows: Int): RawResult {
        val md = rs.metaData
        val cols = (1..md.columnCount).map { RawColumn(md.getColumnLabel(it), md.getColumnTypeName(it)) }
        val rows = ArrayList<MutableList<Any?>>()
        var truncated = false
        while (rs.next()) {
            if (rows.size >= maxRows) { truncated = true; break }
            rows += (1..cols.size).map { jsonValue(rs.getObject(it)) }.toMutableList()
        }
        return RawResult(cols, rows, truncated)
    }

    private fun jsonValue(v: Any?): Any? = when (v) {
        null, is String, is Boolean, is Int, is Long, is Short, is BigDecimal, is Double, is Float -> v
        is java.sql.Date -> v.toLocalDate().toString()
        is java.sql.Timestamp -> v.toInstant().toString()
        is java.sql.Array -> (v.array as? Array<*>)?.map { jsonValue(it) } ?: v.toString()
        else -> v.toString()
    }

    private fun translate(e: Exception): QueryFailed {
        var t: Throwable? = e
        while (t != null) {
            if (t is SQLException) {
                val state = t.sqlState
                val msg = when (state) {
                    "57014" -> "The query exceeded the ${props.statementTimeoutMs / 1000}-second time limit."
                    "55P03" -> "The query could not get its locks in time."
                    "42501" -> "The query is not permitted."
                    "25006" -> "The query would write; analytics is read-only."
                    // data exceptions (class 22: division by zero, cast failures ...) depend on row values and would act as an oracle on
                    // suppressed counts: opaque message and no SQLSTATE
                    else -> if (state?.startsWith("22") == true) return QueryFailed(null, "The query failed while evaluating a value.")
                    else t.serverError() ?: "The query failed."
                }
                return QueryFailed(state, msg)
            }
            t = t.cause
        }
        return QueryFailed(null, "The query failed.")
    }

    /** Postgres' own message for syntax and name errors only (it names columns/functions the caller typed; no data). */
    private fun SQLException.serverError(): String? {
        val s = sqlState ?: return null
        if (!(s.startsWith("42") || s.startsWith("22"))) return null
        return message?.lineSequence()?.firstOrNull()?.removePrefix("ERROR: ")?.take(300)
    }
}
