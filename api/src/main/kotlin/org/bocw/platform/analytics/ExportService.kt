package org.bocw.platform.analytics

import java.time.LocalDate
import java.time.format.DateTimeParseException
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.Role
import org.springframework.stereotype.Service

/**
 * CSV exports built from analytics views only (never from base tables): same restricted role, region RLS and small-cell suppression
 * as `ask`. Every export writes an `export` audit row (what, filters, rows, reason).
 */
@Service
class ExportService(
    private val catalog: SemanticCatalog,
    private val executor: AskExecutor,
    private val audit: AuditService,
    private val props: AnalyticsProperties,
) {
    fun enrollmentsCsv(district: String?, from: String?, to: String?, reason: String?): String {
        val actor = CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val why = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(500)
        val detail = mutableMapOf("export" to "enrollments", "format" to "csv", "role" to actor.role.wire)
        district?.let { detail["district"] = it.take(100) }
        from?.let { detail["from"] = it.take(10) }
        to?.let { detail["to"] = it.take(10) }
        if (Perms.EXPORT_DATA !in actor.perms) {
            audit.record("export", "analytics.enrollments_by_district_month", null, why, detail + ("outcome" to "denied"))
            throw ForbiddenException("The export_data permission is required", "permission_required")
        }
        if (!district.isNullOrBlank() && !Regex("[A-Za-z0-9 .()_-]{1,100}").matches(district)) throw BadRequestException("'district' has unsupported characters", "invalid_district")
        val fromDate = parseDate(from, "from"); val toDate = parseDate(to, "to")
        val where = buildList {
            if (!district.isNullOrBlank()) add("district = '${district.replace("'", "''")}'")
            if (fromDate != null) add("month >= DATE '$fromDate'")
            if (toDate != null) add("month <= DATE '$toDate'")
        }.let { if (it.isEmpty()) "" else " WHERE " + it.joinToString(" AND ") }
        val sql = "SELECT district, month, trade, enrollments, captured, submitted, approved, rejected, lapsed FROM analytics.enrollments_by_district_month$where ORDER BY district, month, trade"
        val snapshot = catalog.snapshot()
        val guarded = SqlGuard.check(sql, snapshot, props.maxSqlLength + 1000)
        val raw = executor.execute(sql, RlsContext.of(actor), props.exportMaxRows)
        val result = ResultSuppression.apply(raw, guarded.labelSemantics, props.minCell)
        val csv = StringBuilder()
        csv.append(result.columns.joinToString(",") { csvCell(it.name) }).append("\r\n")
        result.rows.forEach { row -> csv.append(row.joinToString(",") { csvCell(it) }).append("\r\n") }
        audit.record(
            "export", "analytics.enrollments_by_district_month", null, why,
            detail + mapOf("outcome" to "ok", "row_count" to result.rows.size.toString(), "suppressed_groups" to result.suppressedGroups.toString(), "truncated" to raw.truncated.toString()),
        )
        return csv.toString()
    }

    private fun parseDate(v: String?, name: String): LocalDate? = v?.takeIf { it.isNotBlank() }?.let {
        try { LocalDate.parse(it) } catch (e: DateTimeParseException) { throw BadRequestException("'$name' must be a date (YYYY-MM-DD)", "invalid_$name") }
    }

    companion object {
        /** RFC 4180 quoting plus protection against spreadsheet formula injection (leading = + - @ in text cells). */
        fun csvCell(v: Any?): String {
            var s = v?.toString() ?: ""
            if (v is String && s.isNotEmpty() && s[0] in "=+-@\t\r") s = "'$s"
            return if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
        }
    }
}
