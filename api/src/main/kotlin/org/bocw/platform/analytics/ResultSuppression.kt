package org.bocw.platform.analytics

import java.math.BigDecimal

data class ResultColumn(val name: String, val type: String, val semantic: String?)

data class SuppressedResult(val columns: List<ResultColumn>, val rows: List<List<Any?>>, val suppressedGroups: Int)

/**
 * Small-cell suppression on a result. A column is a COUNT or MEASURE column when its output label carries that semantic after the
 * taint analysis of the SQL guard (direct catalog columns, aliases, aggregates over them).
 *
 *  - A row with any COUNT value below [minCell] is a small group: those counts are replaced by "<10" and every MEASURE column of the row
 *    is replaced by "suppressed" (a median or average of a handful of people can identify them). Dimension columns stay (they are the group label).
 *  - A result with MEASURE columns but no COUNT column cannot be checked for small groups and is refused (`count_column_required`).
 *
 * Known limits (documented in docs/analytics.md): differencing across queries (total minus parts), group existence without counts,
 * and complementary suppression are not handled; the audit log of every query is the compensating control.
 */
object ResultSuppression {
    const val SUPPRESSED_COUNT = "<10"
    const val SUPPRESSED_MEASURE = "suppressed"

    fun apply(raw: RawResult, labels: Map<String, Set<Semantic>>, minCell: Int): SuppressedResult {
        val sem = raw.columns.map { c -> labels[c.name.lowercase()].orEmpty() }
        val countCols = sem.indices.filter { Semantic.COUNT in sem[it] }
        val measureCols = sem.indices.filter { Semantic.MEASURE in sem[it] && Semantic.COUNT !in sem[it] }
        if (measureCols.isNotEmpty() && countCols.isEmpty()) {
            throw SqlRejected(
                "count_column_required",
                "Columns ${measureCols.joinToString(", ") { raw.columns[it].name }} describe groups of workers; select the group's count column too " +
                    "(for example sum(met) or the view's count) so groups below ${minCell} can be suppressed.",
            )
        }
        var suppressed = 0
        val rows = raw.rows.map { row ->
            val small = countCols.filter { isSmall(row[it], minCell) }
            if (small.isEmpty()) row else {
                suppressed++
                val out = row.toMutableList()
                small.forEach { out[it] = SUPPRESSED_COUNT }
                measureCols.forEach { out[it] = SUPPRESSED_MEASURE }
                out
            }
        }
        val columns = raw.columns.mapIndexed { i, c ->
            ResultColumn(c.name, c.type, when {
                Semantic.COUNT in sem[i] -> Semantic.COUNT.tag
                Semantic.MEASURE in sem[i] -> Semantic.MEASURE.tag
                Semantic.METRIC in sem[i] -> Semantic.METRIC.tag
                Semantic.DIMENSION in sem[i] -> Semantic.DIMENSION.tag
                else -> null
            })
        }
        return SuppressedResult(columns, rows, suppressed)
    }

    private fun isSmall(v: Any?, minCell: Int): Boolean = when (v) {
        is Int -> v < minCell
        is Long -> v < minCell
        is Short -> v < minCell
        is BigDecimal -> v < BigDecimal(minCell)
        is Double -> v < minCell
        is Float -> v < minCell
        else -> false
    }
}
