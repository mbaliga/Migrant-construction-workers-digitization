package org.bocw.platform.analytics

import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.media.Schema
import java.security.MessageDigest
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.Role
import org.bocw.platform.common.logging.LogScrubber
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

data class AskRequest(
    @field:Schema(description = "One SELECT (or WITH ... SELECT) over analytics.* relations. See GET /v1/admin/analytics/catalog.") val sql: String? = null,
    @field:Schema(description = "The natural-language question the SQL answers. Only a hash and its length are stored in the audit log.") val question: String? = null,
    @field:Schema(description = "Why the question is asked. Stored in the audit log.") val reason: String? = null,
)

data class AskResponse(
    val columns: List<ResultColumn>,
    val rows: List<List<Any?>>,
    val truncated: Boolean,
    @field:JsonProperty("row_count") val rowCount: Int,
    @field:JsonProperty("suppressed_groups") val suppressedGroups: Int,
    val sql: String,
    val caveats: List<String>,
    @field:JsonProperty("duration_ms") val durationMs: Long,
)

/**
 * `POST /v1/admin/ask`: validate (SqlGuard), run as the restricted role (AskExecutor), post-process (ResultSuppression), and ALWAYS
 * write one `ai_query` audit row per attempt: accepted, rejected (with the rule), timed out, or failed.
 */
@Service
class AskService(
    private val catalog: SemanticCatalog,
    private val executor: AskExecutor,
    private val audit: AuditService,
    private val props: AnalyticsProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun ask(req: AskRequest): AskResponse {
        val actor = CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val started = System.nanoTime()
        val sql = req.sql?.trim().orEmpty()
        val reason = req.reason?.trim()?.takeIf { it.isNotEmpty() }?.take(500)
        var outcome = "error"
        var rule: String? = null
        var rows = 0
        var suppressed = 0
        var truncated = false
        try {
            if (sql.isEmpty()) throw SqlRejected("empty", "The query is empty.")
            val snapshot = catalog.snapshot()
            val guarded = SqlGuard.check(sql, snapshot, props.maxSqlLength)
            guarded.relations.mapNotNull { snapshot.relations[it]?.requiredPermission }.firstOrNull { it !in actor.perms }?.let {
                throw SqlRejected("permission_required", "Querying this relation needs the '$it' permission.")
            }
            val raw = executor.execute(sql, RlsContext.of(actor), props.maxRows)
            val result = ResultSuppression.apply(raw, guarded.labelSemantics, props.minCell)
            rows = result.rows.size; suppressed = result.suppressedGroups; truncated = raw.truncated
            outcome = "ok"
            val caveats = caveats(actor.role, guarded, snapshot, result, raw.truncated)
            return AskResponse(result.columns, result.rows, raw.truncated, rows, suppressed, sql, caveats, (System.nanoTime() - started) / 1_000_000)
        } catch (e: SqlRejected) {
            outcome = "rejected"; rule = e.rule
            val status = if (e.rule == "permission_required") HttpStatus.FORBIDDEN else HttpStatus.UNPROCESSABLE_ENTITY
            throw ApiException(status, if (e.rule == "permission_required") "permission_required" else "sql_rejected", e.message ?: "The query was rejected.", mapOf("rule" to e.rule))
        } catch (e: QueryFailed) {
            outcome = if (e.isTimeout) "timeout" else "query_error"; rule = e.sqlState
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, if (e.isTimeout) "query_timeout" else "query_error", e.message ?: "The query failed.", mapOf("sqlstate" to e.sqlState))
        } finally {
            val ms = (System.nanoTime() - started) / 1_000_000
            try {
                audit.record(
                    "ai_query", "analytics", null, reason,
                    buildMap {
                        put("outcome", outcome)
                        put("sql_sha256", sha256(sql))
                        put("sql", LogScrubber.scrub(sql.take(2000)) ?: "")
                        put("row_count", rows.toString())
                        put("suppressed_groups", suppressed.toString())
                        put("truncated", truncated.toString())
                        put("duration_ms", ms.toString())
                        put("role", actor.role.wire)
                        rule?.let { put("rule", it) }
                        req.question?.let { put("question_sha256", sha256(it)); put("question_chars", it.length.toString()) }
                    },
                )
            } catch (e: Exception) {
                log.error("ai_query audit write failed type={}", e.javaClass.simpleName)
                throw e
            }
        }
    }

    private fun caveats(role: Role, guarded: GuardResult, snapshot: SemanticSnapshot, result: SuppressedResult, truncated: Boolean): List<String> = buildList {
        add("Groups with fewer than ${props.minCell} are shown as \"<${props.minCell}\"; measures of such groups are shown as \"suppressed\".")
        if (result.suppressedGroups > 0) add("${result.suppressedGroups} group(s) in this result were suppressed.")
        if (truncated) add("The result was cut at ${props.maxRows} rows; narrow the query (filters, aggregation) to see the rest.")
        if (role != Role.SUPER_ADMIN) add("Only data from your region(s) is included.")
        if (guarded.relations.any { it == "tech_daily_metrics" || it == "social_category_counts" }) add("tech_daily_metrics and social_category_counts are rebuilt nightly: today's figures may be incomplete.")
        if (guarded.usesNegativeFilter && result.columns.any { it.semantic == Semantic.COUNT.tag }) {
            add("Counts combined with negative filters (<>, NOT) can be subtracted from totals to reveal small groups; this query is recorded in the audit log.")
        }
        if (guarded.relations.contains("claims_funnel")) add("Step durations in claims_funnel are approximate: the platform keeps no status history yet.")
    }

    companion object {
        fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
