package org.bocw.platform.seed

import java.io.StringReader
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID
import org.postgresql.PGConnection

/**
 * Accumulates rows in PostgreSQL COPY text format for one table. COPY is 10-50x faster than batched INSERTs, which is
 * what makes a 1,000,000-worker seed feasible. Values: null -> \N, ByteArray -> bytea hex, collections -> array literal.
 */
class CopyRows(val table: String, private val columns: List<String>) {
    private val sb = StringBuilder(1 shl 16)
    var rows = 0L
        private set

    fun row(vararg v: Any?) {
        require(v.size == columns.size) { "$table: expected ${columns.size} values, got ${v.size}" }
        for (i in v.indices) {
            if (i > 0) sb.append('\t')
            append(v[i])
        }
        sb.append('\n')
        rows++
    }

    private fun append(x: Any?) {
        when (x) {
            null -> sb.append("\\N")
            is ByteArray -> {
                sb.append("\\\\x")
                for (b in x) {
                    sb.append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
                }
            }
            is String -> escape(x)
            is Boolean -> sb.append(if (x) 't' else 'f')
            is UUID, is LocalDate, is java.time.Instant, is Number -> sb.append(x.toString())
            is Collection<*> -> escape(x.joinToString(",", "{", "}") { it.toString() })
            else -> escape(x.toString())
        }
    }

    private fun escape(s: String) {
        for (c in s) when (c) {
            '\\' -> sb.append("\\\\")
            '\t' -> sb.append("\\t")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            else -> sb.append(c)
        }
    }

    /** Streams the accumulated rows into the database inside the caller's transaction and clears the buffer. */
    fun flush(conn: Connection): Long {
        if (rows == 0L) return 0
        val n = conn.unwrap(PGConnection::class.java).copyAPI
            .copyIn("COPY $table (${columns.joinToString()}) FROM STDIN", StringReader(sb.toString()))
        sb.setLength(0)
        rows = 0
        return n
    }

    companion object {
        private val HEX = "0123456789abcdef".toCharArray()
    }
}
