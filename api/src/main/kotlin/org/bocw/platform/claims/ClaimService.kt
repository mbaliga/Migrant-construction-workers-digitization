package org.bocw.platform.claims

import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.Biz
import org.bocw.platform.enrollment.Masking
import org.bocw.platform.enrollment.PiiAccess
import org.bocw.platform.enrollment.PiiLevel
import org.bocw.shared.id.Uuid7
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

private val ADMINS = arrayOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
private val CREATORS = arrayOf(Role.FIELD_TECH, Role.WORKER, *ADMINS)
private val UPDATERS = arrayOf(Role.FIELD_TECH, Role.WORKER, *ADMINS)
private val STAFF = arrayOf(Role.FIELD_TECH, *ADMINS)

/** The claim state machine. `draft -> filed -> under_review -> paid | rejected`, plus recall and reopen. Who may take each edge is decided in [ClaimService]. */
object ClaimStateMachine {
    val STATUSES = setOf("draft", "filed", "under_review", "paid", "rejected")
    val OPEN = setOf("draft", "filed", "under_review")

    /** edge -> roles allowed to take it */
    val EDGES: Map<Pair<String, String>, Set<Role>> = mapOf(
        ("draft" to "filed") to (setOf(Role.FIELD_TECH) + ADMINS),
        ("filed" to "draft") to (setOf(Role.FIELD_TECH) + ADMINS),                  // recall before the board has it
        ("filed" to "under_review") to ADMINS.toSet(),
        ("filed" to "rejected") to ADMINS.toSet(),
        ("under_review" to "paid") to ADMINS.toSet(),
        ("under_review" to "rejected") to ADMINS.toSet(),
        ("rejected" to "under_review") to ADMINS.toSet(),                          // reopen (reason required)
        ("paid" to "under_review") to ADMINS.toSet(),                              // written down on the wrong claim (reason required)
    )
    val OUTCOMES = setOf("contacted", "no_answer", "documents_requested", "escalated", "status_checked", "other")
}

/** Claims: create (eligibility + claimant checks), read, version-checked update / status machine, follow-ups and the stale list. */
@Service
class ClaimService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val columns: EncryptedColumns,
    private val events: org.bocw.platform.enrollment.DomainEvents,
    private val clock: Clock,
) {
    private val select = """SELECT c.id, c.worker_id, c.scheme_id, s.code, c.claimant_type, c.claimant_id, c.filed_on, c.status, c.amount_inr, c.board_ref_no,
        c.last_followup_at, c.status_changed_at, c.status_reason, c.override_reason IS NOT NULL, c.version, c.created_at, c.updated_at, s.name_en
        FROM claim c JOIN scheme s ON s.id = c.scheme_id"""

    private fun view(rs: ResultSet) = ClaimView(
        rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getObject(3, UUID::class.java), rs.getString(4), rs.getString(5),
        rs.getObject(6, UUID::class.java), rs.getDate(7)?.toLocalDate(), rs.getString(8), rs.getInt(9).takeUnless { rs.wasNull() }, rs.getString(10),
        rs.getTimestamp(11)?.toInstant(), rs.getTimestamp(12)?.toInstant(), rs.getString(13), rs.getBoolean(14), rs.getInt(15),
        rs.getTimestamp(16).toInstant(), rs.getTimestamp(17).toInstant(), plainName(rs.getString(18)),
    )

    private fun today(): LocalDate = Biz.todayJava(clock)

    // ================================================================== create

    fun create(req: ClaimCreateRequest): ClaimView {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *CREATORS)
        val workerId = when (actor.role) {
            Role.WORKER -> {
                if (req.workerId != null && req.workerId != actor.subject) throw ForbiddenException("A worker can only claim for themselves", "claim_not_permitted")
                actor.subject
            }
            else -> req.workerId ?: throw PiiAccess.validation("worker_id", "worker_id.required")
        }
        val type = req.claimantType ?: if (actor.role == Role.WORKER) "worker" else throw PiiAccess.validation("claimant_type", "claimant_type.required")
        if (type !in CLAIMANT_TYPES) throw PiiAccess.validation("claimant_type", "claimant_type.invalid")
        if (req.schemeId == null && req.schemeCode.isNullOrBlank()) throw PiiAccess.validation("scheme_id", "scheme.required")
        validateAmount(req.amountInr)
        val boardRef = validateBoardRef(req.boardRefNo)
        val override = req.overrideReason?.trim()?.takeIf { it.isNotEmpty() }
        if (override != null) {
            if (actor.role !in ADMINS) throw ForbiddenException("Only admins can override the eligibility rule", "override_not_permitted")
            PiiAccess.requireReason(override)
        }
        val id = UUID.fromString(Uuid7.generate())
        var overridden = false
        try {
            tx.runAsCurrent {
                val worker = named.query("SELECT status FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to workerId)) { rs, _ -> rs.getString(1) }.firstOrNull()
                    ?: throw NotFoundException("Worker not found", "worker_not_found")
                val scheme = named.query(
                    "SELECT id, code FROM scheme WHERE deleted_at IS NULL AND ((CAST(:id AS uuid) IS NOT NULL AND id = CAST(:id AS uuid)) OR (CAST(:id AS uuid) IS NULL AND code = :code))",
                    MapSqlParameterSource().addValue("id", req.schemeId).addValue("code", req.schemeCode?.trim()),
                ) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }.firstOrNull() ?: throw PiiAccess.validation("scheme_id", "scheme.not_found")
                val claimantId = checkClaimant(workerId, type, req.claimantId)
                val elig = named.query("SELECT state, reason_code FROM eligibility WHERE worker_id = :w AND scheme_id = :s", mapOf("w" to workerId, "s" to scheme.first)) { rs, _ -> rs.getString(1) to rs.getString(2) }.firstOrNull()
                val nomineeOnly = named.queryForObject(
                    "SELECT coalesce(bool_and(applies_to = 'nominee'), false) FROM scheme_rule WHERE scheme_id = :s AND deleted_at IS NULL", mapOf("s" to scheme.first), Boolean::class.java,
                )!!
                var problem: ApiException? = null
                if (elig?.first != "active") problem = ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "scheme_not_active", "The scheme is not active for this worker",
                    mapOf("eligibility_state" to (elig?.first ?: "unknown"), "reason_code" to elig?.second))
                else if (nomineeOnly && (type != "nominee" || worker != "deceased")) problem = ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "death_benefit_requires_nominee_of_deceased",
                    "A death benefit is claimed by a nominee of a deceased worker")
                if (problem != null) { if (override == null) throw problem; overridden = true }
                // each nominee has one share: once it is paid, it is theirs
                if (type == "nominee" && named.queryForObject(
                        "SELECT count(*) FROM claim WHERE worker_id = :w AND scheme_id = :s AND claimant_id = :c AND status = 'paid' AND deleted_at IS NULL", mapOf("w" to workerId, "s" to scheme.first, "c" to claimantId), Int::class.java)!! > 0) {
                    throw ApiException(HttpStatus.CONFLICT, "claim_exists", "This nominee has been paid already")
                }
                named.update(
                    """INSERT INTO claim (id, worker_id, scheme_id, claimant_type, claimant_id, status, amount_inr, board_ref_no, created_by, status_changed_at, override_reason)
                       VALUES (:id, :w, :s, :t, :c, 'draft', :amt, :ref, :by, :now, :ov)""",
                    MapSqlParameterSource().addValue("id", id).addValue("w", workerId).addValue("s", scheme.first).addValue("t", type).addValue("c", claimantId)
                        .addValue("amt", req.amountInr).addValue("ref", boardRef).addValue("by", actor.subject)
                        .addValue("now", java.sql.Timestamp.from(clock.instant())).addValue("ov", if (overridden) override else null),
                )
                events.eligibilityRecompute(workerId, "claim.created")
            }
        } catch (e: DuplicateKeyException) {
            throw openClaimExists()
        }
        audit.record("claim.create", "claim", id, if (overridden) override else null, mapOf("worker_id" to workerId.toString(), "claimant_type" to type, "override" to overridden.toString()))
        if (overridden) audit.record("claim.eligibility_override", "claim", id, override, mapOf("worker_id" to workerId.toString()))
        return get(id)
    }

    private fun openClaimExists() = ApiException(HttpStatus.CONFLICT, "claim_exists", "An open claim for this scheme already exists for the worker")

    /** The claimant must be the worker, or a live nominee / dependant of THIS worker. Returns the id to store. Inside a transaction. */
    private fun checkClaimant(workerId: UUID, type: String, claimantId: UUID?): UUID {
        if (type == "worker") {
            if (claimantId != null && claimantId != workerId) throw PiiAccess.validation("claimant_id", "claimant.invalid")
            return workerId
        }
        if (claimantId == null) throw PiiAccess.validation("claimant_id", "claimant_id.required")
        val table = if (type == "nominee") "nominee" else "dependant"
        val ok = named.queryForObject("SELECT count(*) FROM $table WHERE id = :c AND worker_id = :w AND deleted_at IS NULL", mapOf("c" to claimantId, "w" to workerId), Int::class.java)!! > 0
        if (!ok) throw PiiAccess.validation("claimant_id", "claimant.invalid")
        return claimantId
    }

    private fun validateAmount(amount: Int?) {
        if (amount != null && amount !in 1..MAX_AMOUNT) throw PiiAccess.validation("amount_inr", "amount.invalid")
    }

    private fun validateBoardRef(ref: String?): String? {
        val r = ref?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (r.length > 60 || !BOARD_REF.matches(r)) throw PiiAccess.validation("board_ref_no", "board_ref_no.invalid")
        return r
    }

    // ================================================================== read

    fun get(id: UUID): ClaimView {
        CurrentActor.require()
        val v = tx.runAsCurrent { find(id) } ?: throw NotFoundException("Claim not found", "claim_not_found")
        audit.record("claim.read", "claim", id, detail = mapOf("worker_id" to v.workerId.toString()))
        return v
    }

    private fun find(id: UUID, forUpdate: Boolean = false): ClaimView? =
        named.query("$select WHERE c.id = :id AND c.deleted_at IS NULL" + (if (forUpdate) " FOR UPDATE OF c" else ""), mapOf("id" to id)) { rs, _ -> view(rs) }.firstOrNull()

    /** [open]: what still waits for somebody, oldest first, so that nothing a worker started stays unseen. */
    fun list(status: String?, workerId: UUID?, limit: Int, offset: Int, open: Boolean = false): ClaimPage {
        val actor = CurrentActor.require()
        if (status != null && status !in ClaimStateMachine.STATUSES) throw PiiAccess.validation("status", "status.invalid")
        val rows = tx.runAsCurrent {
            named.query(
                "$select WHERE c.deleted_at IS NULL AND $IN_SIGHT AND (CAST(:st AS text) IS NULL OR c.status = :st) AND (CAST(:w AS uuid) IS NULL OR c.worker_id = :w) ${if (open) "AND c.status IN ('draft', 'filed', 'under_review') ORDER BY c.status_changed_at NULLS FIRST, c.id" else "ORDER BY c.created_at DESC, c.id"} LIMIT :lim OFFSET :off",
                MapSqlParameterSource().addValue("st", status).addValue("w", workerId).addValue("lim", limit + 1).addValue("off", offset),
            ) { rs, _ -> view(rs) }.let { if (actor.role == Role.WORKER) it else withPeople(it) }
        }
        audit.record("claim.list", "claim", null, detail = mapOf("count" to rows.take(limit).size.toString()))
        return ClaimPage(rows.take(limit), limit, offset, rows.size > limit)
    }

    /** With whose they are, so that staff know whom to ring. Inside a transaction. */
    private fun withPeople(claims: List<ClaimView>): List<ClaimView> {
        if (claims.isEmpty()) return claims
        val people = named.query("SELECT id, full_name_enc, present_district FROM worker WHERE id IN (:ids)", mapOf("ids" to claims.map { it.workerId }.toSet())) { rs, _ ->
            val id = rs.getObject(1, UUID::class.java)
            val name = try { Masking.name(columns.forRow("worker", id, id).dec("full_name_enc", rs.getBytes(2))!!) } catch (e: CryptoException) { "(unreadable)" }
            id to (name to rs.getString(3))
        }.toMap()
        return claims.map { c -> people[c.workerId]?.let { (name, district) -> c.copy(workerName = name, workerDistrict = district) } ?: c }
    }

    /** Open claims (filed / under review) filed more than [days] days ago, oldest first. Admins; RLS scopes the region. */
    fun stale(days: Int, limit: Int, offset: Int): StaleClaimPage {
        val actor = CurrentActor.require(*ADMINS)
        val cutoff = today().minusDays(days.toLong())
        val rows = tx.runAsCurrent {
            named.query(
                "$select WHERE c.deleted_at IS NULL AND $IN_SIGHT AND c.status IN ('filed', 'under_review') AND coalesce(c.filed_on, (c.status_changed_at AT TIME ZONE 'Asia/Kolkata')::date) <= :cutoff ORDER BY coalesce(c.filed_on, (c.status_changed_at AT TIME ZONE 'Asia/Kolkata')::date), c.id LIMIT :lim OFFSET :off",
                mapOf("cutoff" to java.sql.Date.valueOf(cutoff), "lim" to limit + 1, "off" to offset),
            ) { rs, _ -> view(rs) }
        }
        val today = today()
        val items = rows.take(limit).map { c ->
            val since = c.filedOn ?: java.time.LocalDate.ofInstant(c.statusChangedAt ?: c.createdAt, Biz.IST)
            StaleClaim(c, ChronoUnit.DAYS.between(since, today).toInt(), c.lastFollowupAt?.let { ChronoUnit.DAYS.between(java.time.LocalDate.ofInstant(it, Biz.IST), today).toInt() })
        }
        audit.record("claim.stale_list", "claim", null, detail = mapOf("days" to days.toString(), "count" to items.size.toString(), "role" to actor.role.wire))
        return StaleClaimPage(days, items, limit, offset, rows.size > limit)
    }

    // ================================================================== update / status machine

    /** Version-checked update of claim fields and/or status (see [ClaimStateMachine]). The version comes from the body (or `If-Match`, merged by the controller). */
    fun update(id: UUID, req: ClaimUpdateRequest): ClaimView {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *UPDATERS)
        val version = req.version ?: throw PiiAccess.validation("version", "version.required")
        if (req.status != null && req.status !in ClaimStateMachine.STATUSES) throw PiiAccess.validation("status", "status.invalid")
        validateAmount(req.amountInr)
        val boardRef = validateBoardRef(req.boardRefNo)
        if (req.claimantType != null && req.claimantType !in CLAIMANT_TYPES) throw PiiAccess.validation("claimant_type", "claimant_type.invalid")
        var from = ""; var to = ""
        var workerId: UUID? = null
        try {
            tx.runAsCurrent {
                val cur = find(id, forUpdate = true) ?: throw NotFoundException("Claim not found", "claim_not_found")
                if (cur.version != version) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to cur.version))
                workerId = cur.workerId; from = cur.status; to = req.status ?: cur.status
                if (actor.role == Role.WORKER && (req.status != null && req.status != cur.status || cur.status != "draft")) {
                    throw ForbiddenException("A worker can only edit their own draft claim", "claim_not_permitted")
                }
                if (cur.status == "paid" && to != "under_review") throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "claim_closed", "A paid claim cannot be changed")
                val sets = linkedMapOf<String, Any?>()
                if (req.amountInr != null) sets["amount_inr"] = req.amountInr
                if (boardRef != null) sets["board_ref_no"] = boardRef
                if (req.claimantType != null || req.claimantId != null) {
                    if (cur.status != "draft") throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "claim_not_draft", "The claimant can only change while the claim is a draft")
                    val type = req.claimantType ?: cur.claimantType
                    sets["claimant_type"] = type
                    sets["claimant_id"] = checkClaimant(cur.workerId, type, req.claimantId ?: cur.claimantId.takeIf { type == cur.claimantType })
                }
                if (to != cur.status) {
                    val allowed = ClaimStateMachine.EDGES[cur.status to to] ?: throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_transition", "Status cannot change from ${cur.status} to $to",
                        mapOf("errors" to listOf(mapOf("field" to "status", "code" to "status.invalid_transition"))))
                    if (actor.role !in allowed) throw ForbiddenException("This role cannot move a claim from ${cur.status} to $to", "transition_not_permitted")
                    val reopen = cur.status == "rejected" || cur.status == "paid"
                    val reason = req.reason?.trim()?.takeIf { it.isNotEmpty() }
                    if (to == "rejected" || reopen) PiiAccess.requireReason(reason)
                    sets["status"] = to; sets["status_changed_at"] = java.sql.Timestamp.from(clock.instant()); sets["status_reason"] = reason
                    when {
                        to == "filed" -> sets["filed_on"] = java.sql.Date.valueOf(cur.filedOn ?: today())
                        to == "draft" -> sets["filed_on"] = null
                        cur.status == "paid" -> sets["amount_inr"] = null       // nothing was paid on this one
                        to == "paid" -> {
                            if ((sets["amount_inr"] ?: cur.amountInr) == null) throw PiiAccess.validation("amount_inr", "amount.required")
                            if ((sets["board_ref_no"] ?: cur.boardRefNo) == null) throw PiiAccess.validation("board_ref_no", "board_ref_no.required")
                        }
                    }
                }
                if (sets.isEmpty()) return@runAsCurrent
                val p = MapSqlParameterSource().addValue("id", id).addValue("v", version)
                val assignments = sets.entries.joinToString(", ") { (k, v) -> p.addValue("p_$k", v); "$k = :p_$k" }
                val n = named.update("UPDATE claim SET $assignments, version = version + 1 WHERE id = :id AND version = :v", p)
                if (n == 0) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to (find(id)?.version ?: version)))
                events.eligibilityRecompute(cur.workerId, if (to != from) "claim.status_changed" else "claim.updated")
            }
        } catch (e: DuplicateKeyException) {
            throw openClaimExists()
        }
        audit.record(if (to != from) "claim.status" else "claim.update", "claim", id, detail = mapOf("worker_id" to workerId.toString(), "from" to from, "to" to to))
        return get(id)
    }

    /** A claim that was started and goes nowhere: a draft is taken away, so that the benefit can be asked for again. Never one that the board has. */
    fun drop(id: UUID, reason: String?) {
        CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *STAFF)
        CurrentActor.requireNotEmulated()
        val why = PiiAccess.requireReason(reason)
        val worker = tx.runAsCurrent {
            val cur = find(id, forUpdate = true) ?: throw NotFoundException("Claim not found", "claim_not_found")
            if (cur.status != "draft") throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "claim_not_draft", "Only a claim that was not sent yet can be taken away")
            named.update("UPDATE claim SET deleted_at = now(), deleted_reason = :r, version = version + 1 WHERE id = :id", mapOf("id" to id, "r" to why))
            events.eligibilityRecompute(cur.workerId, "claim.dropped")
            cur.workerId
        }
        audit.record("claim.drop", "claim", id, detail = mapOf("worker_id" to worker.toString()))
    }

    /** Inside a transaction. The drafts of [type] of one worker, when their reason is gone. */
    fun dropDraftsOf(workerId: UUID, type: String): Int = named.update(
        "UPDATE claim SET deleted_at = now(), deleted_reason = 'started by mistake', version = version + 1 WHERE worker_id = :w AND claimant_type = :t AND status = 'draft' AND deleted_at IS NULL",
        mapOf("w" to workerId, "t" to type),
    )

    // ================================================================== follow-ups

    fun addFollowup(id: UUID, req: FollowupRequest): FollowupResponse {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *STAFF)
        val note = req.note?.trim()?.takeIf { it.isNotEmpty() }
        if (note != null && note.length > 1000) throw PiiAccess.validation("note", "note.too_long")
        if (req.outcome != null && req.outcome !in ClaimStateMachine.OUTCOMES) throw PiiAccess.validation("outcome", "outcome.invalid")
        val fid = UUID.fromString(Uuid7.generate())
        val at = clock.instant()
        tx.runAsCurrent {
            val cur = find(id, forUpdate = true) ?: throw NotFoundException("Claim not found", "claim_not_found")
            if (req.version != null && req.version != cur.version) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to cur.version))
            if (cur.status == "draft") throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "claim_not_filed", "Follow-ups are for claims that have been filed")
            named.update(
                """INSERT INTO claim_followup (id, claim_id, worker_id, by_user, by_role, at, note_enc, outcome, created_by)
                   VALUES (:id, :c, :w, :by, :role, :at, :note, :out, :by)""",
                MapSqlParameterSource().addValue("id", fid).addValue("c", id).addValue("w", cur.workerId).addValue("by", actor.subject).addValue("role", actor.role.wire)
                    .addValue("at", java.sql.Timestamp.from(at)).addValue("note", columns.forRow("claim_followup", fid, cur.workerId).enc("note_enc", note)).addValue("out", req.outcome),
            )
            // the follow-up time never goes backwards, whatever the order the offline queue delivers them in
            named.update("UPDATE claim SET last_followup_at = greatest(coalesce(last_followup_at, :at), :at), version = version + 1 WHERE id = :id", mapOf("id" to id, "at" to java.sql.Timestamp.from(at)))
        }
        audit.record("claim.followup", "claim", id, detail = mapOf("followup_id" to fid.toString(), "outcome" to (req.outcome ?: ""), "note" to (note != null).toString()))
        val (claim, f) = tx.runAsCurrent { find(id)!! to followups(id, PiiLevel.FULL).first { it.id == fid } }
        return FollowupResponse(f, claim)
    }

    fun listFollowups(id: UUID, reason: String?): List<FollowupView> {
        val actor = CurrentActor.require(*STAFF)
        val level = PiiAccess.level(actor, reason)
        val out = tx.runAsCurrent { find(id) ?: throw NotFoundException("Claim not found", "claim_not_found"); followups(id, level) }
        audit.record("claim.followup_list", "claim", id, reason?.trim()?.takeIf { it.isNotEmpty() }, mapOf("pii" to level.name.lowercase(), "count" to out.size.toString()))
        return out
    }

    /** Inside a transaction. Newest first. */
    private fun followups(claimId: UUID, level: PiiLevel): List<FollowupView> =
        named.query(
            "SELECT id, worker_id, by_user, by_role, at, outcome, note_enc FROM claim_followup WHERE claim_id = :c AND deleted_at IS NULL ORDER BY at DESC, id DESC", mapOf("c" to claimId),
        ) { rs, _ ->
            val fid = rs.getObject(1, UUID::class.java); val enc = rs.getBytes(7)
            val note = if (level == PiiLevel.FULL && enc != null) try { columns.forRow("claim_followup", fid, rs.getObject(2, UUID::class.java)).dec("note_enc", enc) } catch (e: CryptoException) { null } else null
            FollowupView(fid, claimId, rs.getObject(3, UUID::class.java), rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getString(6), enc != null, note, level != PiiLevel.FULL)
        }

    companion object {
        val CLAIMANT_TYPES = setOf("worker", "nominee", "dependant")
        const val MAX_AMOUNT = 100_000_000
        /** Nobody works on the claim of a record that is hidden, on its way to being deleted. */
        private const val IN_SIGHT = "EXISTS (SELECT 1 FROM worker w WHERE w.id = c.worker_id AND w.deleted_at IS NULL)"

        /** The seeded names say PLACEHOLDER as long as the NGO hasn't checked the amounts; the list of claims shows no amount of ours. */
        fun plainName(name: String): String = name.removeSuffix(" (PLACEHOLDER)")
        private val BOARD_REF = Regex("^[A-Za-z0-9][A-Za-z0-9/._ -]*$")
    }
}
