package org.bocw.platform.analytics

import com.fasterxml.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.enrollment.EnrollmentTestBase
import org.bocw.platform.identity.RolePermissions
import org.bocw.platform.todayInIndia
import org.springframework.test.web.servlet.MvcResult

/** Seeds districts with approved enrollments through the owner connection (fake data only) and calls the ask endpoint. */
abstract class AnalyticsTestBase : EnrollmentTestBase() {
    class District(val name: String, val region: UUID)

    fun newDistrict(): District {
        val name = "D" + UUID.randomUUID().toString().replace("-", "").take(8)
        return District(name, newRegion(name))
    }

    fun adminToken(role: Role, vararg regions: UUID): String =
        jwt.issue(AuthenticatedPrincipal(UUID.randomUUID(), role, regions.toList(), RolePermissions.forRole(role))).token

    fun coordinator(d: District) = adminToken(Role.DISTRICT_COORDINATOR, d.region)

    /** [n] workers of [trade] with an enrollment in [status], enrolled today (so they all fall in one (district, month, trade) group). */
    fun seedEnrollments(d: District, n: Int, trade: String = "mason", status: String = "approved", validUntil: LocalDate = todayInIndia().plusDays(200)): List<UUID> =
        (1..n).map {
            val w = newWorker(region = d.region, status = "draft")
            owner.update("UPDATE worker SET trade = ? WHERE id = ?", trade, w)
            owner.update(
                """INSERT INTO enrollment (id, worker_id, board, form_code, membership_term, status, enrolled_on, valid_until, renewal_due_on)
                   VALUES (?, ?, 'TS-BOCW', 'XXVII', '1y', ?, ?, ?, ?)""",
                UUID.randomUUID(), w, status, todayInIndia(), validUntil, validUntil.minusDays(30),
            )
            w
        }

    fun ask(token: String?, sql: String, question: String? = null, reason: String? = null): MvcResult =
        post("/v1/admin/ask", token, mapOf("sql" to sql, "question" to question, "reason" to reason).filterValues { it != null })

    fun rows(r: MvcResult): List<List<JsonNode>> = r.body()["rows"].map { row -> row.toList() }

    fun columnNames(r: MvcResult): List<String> = r.body()["columns"].map { it["name"].asText() }

    fun auditCount(sqlText: String, outcome: String? = null): Int = owner.queryForObject(
        "SELECT count(*) FROM audit_log WHERE action = 'ai_query' AND detail->>'sql_sha256' = ? AND (?::text IS NULL OR detail->>'outcome' = ?)",
        Int::class.java, AskService.sha256(sqlText.trim()), outcome, outcome,
    )!!
}
