package org.bocw.platform.eligibility

import com.fasterxml.jackson.databind.ObjectMapper
import java.sql.Date
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.Biz
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

data class RecomputeResult(val workerId: UUID, val rows: Int, val changed: Int, val removed: Int)

/**
 * Loads one worker's facts, runs the pure [EligibilityEngine] and writes the `eligibility` rows.
 *
 * Safe under concurrency: a transaction-scoped advisory lock per worker serialises recomputes of the same worker, and the facts are
 * read AFTER the lock is taken (READ COMMITTED sees everything committed before), so the last writer always writes the newest
 * state. The write is an upsert that only touches rows whose content changed (idempotent, no churn, `version` counts real changes).
 */
@Service
class EligibilityRecomputeService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val columns: EncryptedColumns,
    private val clock: Clock,
    private val mapper: ObjectMapper,
) {
    private val engine = EligibilityEngine()

    companion object {
        /** SQL: the worker (`worker.id`) has said yes themselves to being told what they can get, and hasn't taken it back. */
        const val TRACKED = """EXISTS (SELECT 1 FROM consent t WHERE t.worker_id = worker.id AND t.purpose = 'benefit_tracking' AND t.given_by = 'self'
            AND t.withdrawn_at IS NULL AND t.deleted_at IS NULL)"""
    }

    fun today(): LocalDate = Biz.todayJava(clock)

    /** Recomputes and stores. Runs as the `system` role (background work); wrap callers need no transaction. */
    fun recompute(workerId: UUID, asOf: LocalDate = today()): RecomputeResult = tx.run(RlsContext.system()) { recomputeInTx(workerId, asOf) }

    /** Inside a transaction whose RLS context can see the worker. */
    fun recomputeInTx(workerId: UUID, asOf: LocalDate): RecomputeResult {
        named.jdbcTemplate.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(?, 0))) l", Int::class.java, "eligibility:$workerId")
        val input = load(workerId, asOf)
        if (input == null) {
            val removed = named.update("DELETE FROM eligibility WHERE worker_id = :w", mapOf("w" to workerId))
            return RecomputeResult(workerId, 0, 0, removed)
        }
        val outcomes = engine.evaluate(input)
        val now = java.sql.Timestamp.from(clock.instant())
        val sql = """INSERT INTO eligibility (worker_id, scheme_id, state, unlocks_on, reason, reason_code, renewal_due_on, valid_until, recheck_on, rule_id, computed_at, created_at, updated_at)
               VALUES (:w, :s, :state, :unlocks, :reason, :code, :renewal, :valid, :recheck, :rule, :now, :now, :now)
               ON CONFLICT (worker_id, scheme_id) DO UPDATE SET state = EXCLUDED.state, unlocks_on = EXCLUDED.unlocks_on, reason = EXCLUDED.reason,
                   reason_code = EXCLUDED.reason_code, renewal_due_on = EXCLUDED.renewal_due_on, valid_until = EXCLUDED.valid_until,
                   recheck_on = EXCLUDED.recheck_on, rule_id = EXCLUDED.rule_id, computed_at = EXCLUDED.computed_at, updated_at = EXCLUDED.updated_at,
                   version = eligibility.version + 1
               WHERE (eligibility.state, eligibility.unlocks_on, eligibility.reason, eligibility.reason_code, eligibility.renewal_due_on, eligibility.valid_until, eligibility.recheck_on, eligibility.rule_id)
                     IS DISTINCT FROM (EXCLUDED.state, EXCLUDED.unlocks_on, EXCLUDED.reason, EXCLUDED.reason_code, EXCLUDED.renewal_due_on, EXCLUDED.valid_until, EXCLUDED.recheck_on, EXCLUDED.rule_id)"""
        val batch = outcomes.map { o ->
            MapSqlParameterSource().addValue("w", workerId).addValue("s", o.schemeId).addValue("state", o.state.wire).addValue("unlocks", o.unlocksOn?.let(Date::valueOf))
                .addValue("reason", o.reason).addValue("code", o.reasonCode).addValue("renewal", o.renewalDueOn?.let(Date::valueOf)).addValue("valid", o.validUntil?.let(Date::valueOf))
                .addValue("recheck", o.recheckOn?.let(Date::valueOf)).addValue("rule", o.ruleId).addValue("now", now)
        }.toTypedArray()
        val changed = if (batch.isEmpty()) 0 else named.batchUpdate(sql, batch).count { it > 0 }
        val removed = named.update(
            "DELETE FROM eligibility WHERE worker_id = :w AND scheme_id NOT IN (SELECT id FROM scheme WHERE deleted_at IS NULL)", mapOf("w" to workerId),
        )
        return RecomputeResult(workerId, outcomes.size, changed, removed)
    }

    /** The engine result for [asOf] without writing anything (admin "as of the accident date" queries). Inside a transaction; RLS applies. */
    fun evaluateAsOf(workerId: UUID, asOf: LocalDate): List<SchemeOutcome>? = load(workerId, asOf)?.let(engine::evaluate)

    // ================================================================== loading

    private fun ResultSet.date(i: Int): LocalDate? = getDate(i)?.toLocalDate()
    private fun ResultSet.intOrNull(i: Int): Int? = getInt(i).takeUnless { wasNull() }
    private fun ResultSet.boolOrNull(i: Int): Boolean? = getBoolean(i).takeUnless { wasNull() }

    /** Null when the worker does not exist (or is not visible) or was deleted. */
    fun load(workerId: UUID, asOf: LocalDate): EngineInput? {
        val p = mapOf("w" to workerId)
        val worker = named.query(
            """SELECT gender, status, dob_enc, birth_year, age_declared, created_at, deceased_on,
                      EXISTS (SELECT 1 FROM consent c WHERE c.worker_id = worker.id AND c.purpose = 'benefit_tracking' AND c.given_by = 'self' AND c.deleted_at IS NULL)
                      AND NOT ($TRACKED),
                      EXISTS (SELECT 1 FROM camp_record r WHERE r.worker_id = worker.id AND r.deleted_at IS NULL AND r.card_status = 'approved')
                 FROM worker WHERE id = :w AND deleted_at IS NULL""", p,
        ) { rs, _ ->
            val dob = rs.getBytes(3)?.let { b -> runCatching { columns.forRow("worker", workerId, workerId).dec("dob_enc", b) }.getOrNull() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val birthYear = rs.intOrNull(4)
            val declared = rs.intOrNull(5)
            val age = when {
                dob != null -> AgeInfo.ofBirth(dob)
                // only the birth year is known: assume 31 Dec of that year, so a benefit is never promised earlier than it is due
                birthYear != null -> AgeInfo.ofBirth(LocalDate.of(birthYear, 12, 31))
                declared != null -> AgeInfo.ofAgeAt(declared, rs.getTimestamp(6).toInstant().atZone(Biz.IST).toLocalDate())
                else -> AgeInfo.UNKNOWN
            }
            WorkerFacts(workerId, rs.getString(1), rs.getString(2), age, rs.date(7), rs.getBoolean(8), rs.getBoolean(9))
        }.firstOrNull() ?: return null

        val dependants = named.query(
            "SELECT id, relation, gender, is_student, school_class, disability, age_at_capture, captured_on, dob_enc FROM dependant WHERE worker_id = :w AND deleted_at IS NULL ORDER BY id", p,
        ) { rs, _ ->
            val id = rs.getObject(1, UUID::class.java)
            val dob = rs.getBytes(9)?.let { b -> runCatching { columns.forRow("dependant", id, workerId).dec("dob_enc", b) }.getOrNull() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val ageAt = rs.intOrNull(7)
            val age = when {
                dob != null -> AgeInfo.ofBirth(dob)
                ageAt != null -> AgeInfo.ofAgeAt(ageAt, rs.date(8)!!)
                else -> AgeInfo.UNKNOWN
            }
            DependantFacts(id, rs.getString(2), rs.getString(3), rs.boolOrNull(4), rs.getString(5), rs.boolOrNull(6), age)
        }
        val nominees = named.query(
            "SELECT id, relation, age, created_at FROM nominee WHERE worker_id = :w AND deleted_at IS NULL ORDER BY id", p,
        ) { rs, _ ->
            val age = rs.intOrNull(3)?.let { AgeInfo.ofAgeAt(it, rs.getTimestamp(4).toInstant().atZone(Biz.IST).toLocalDate()) } ?: AgeInfo.UNKNOWN
            NomineeFacts(rs.getObject(1, UUID::class.java), rs.getString(2), age)
        }
        val enrollments = named.query(
            "SELECT id, status, enrolled_on, valid_until, renewal_due_on FROM enrollment WHERE worker_id = :w AND deleted_at IS NULL ORDER BY enrolled_on NULLS LAST, id", p,
        ) { rs, _ -> EnrollmentFacts(rs.getObject(1, UUID::class.java), rs.getString(2), rs.date(3), rs.date(4), rs.date(5)) }
        val schemes = named.query("SELECT id, code FROM scheme WHERE deleted_at IS NULL ORDER BY sort_order, code", emptyMap<String, Any>()) { rs, _ -> SchemeFacts(rs.getObject(1, UUID::class.java), rs.getString(2)) }
        val rules = named.query(
            """SELECT r.id, r.scheme_id, r.waiting_days, r.min_age, r.max_age, r.applies_to, r.conditions::text, r.effective_from, r.effective_to
               FROM scheme_rule r JOIN scheme s ON s.id = r.scheme_id WHERE r.deleted_at IS NULL AND s.deleted_at IS NULL ORDER BY r.effective_from, r.id""", emptyMap<String, Any>(),
        ) { rs, _ ->
            @Suppress("UNCHECKED_CAST")
            val cond = rs.getString(7)?.let { mapper.readValue(it, Map::class.java) as Map<String, Any?> }
            RuleFacts(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getInt(3), rs.intOrNull(4), rs.intOrNull(5), rs.getString(6), cond, rs.date(8)!!, rs.date(9))
        }
        val paid = named.query(
            "SELECT scheme_id, count(*) FROM claim WHERE worker_id = :w AND status = 'paid' AND deleted_at IS NULL GROUP BY scheme_id", p,
        ) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getInt(2) }.toMap()
        return EngineInput(worker, dependants, nominees, enrollments, schemes, rules, paid, asOf)
    }
}
