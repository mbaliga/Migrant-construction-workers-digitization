package org.bocw.platform.records

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.enrollment.Masking
import org.bocw.platform.enrollment.PiiAccess
import org.bocw.platform.enrollment.PiiLevel
import org.bocw.platform.identity.WorkerRecordSignIn
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CampView(
    @field:Schema(description = "Missing when the date was not written down") val date: LocalDate?, val district: String, val mandal: String?, val site: String?,
    @field:Schema(description = "Staff only: who ran the camp") val fieldWorker: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class CardNumberRequest(val registrationNo: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "One worker's record: which camps they came to and what became of the labour card.")
data class WorkerRecord(
    val workerId: UUID,
    @field:Schema(description = "True when name and numbers are shortened (office staff without a reason)") val masked: Boolean,
    val name: String, val phone: String?, val district: String?, val village: String?,
    val registrationNo: String?, val receiptNo: String?,
    @field:Schema(description = "`filled`: the form is there, but nobody has sent it to the board yet. `lapsed`: the date on the card is over", allowableValues = ["not_applied", "filled", "lapsed", "waiting", "renewal", "approved", "not_approved", "rejected"]) val cardStatus: String,
    @field:Schema(allowableValues = ["yes", "no", "unknown"], description = "`unknown`: nobody wrote it down. Never show that as no.") val cardReceived: String,
    val isRenewal: Boolean, val validUntil: LocalDate?, val renewalDueOn: LocalDate?,
    val hasEshram: Boolean?, val hasPmsby: Boolean?, val healthScreened: Boolean?,
    @field:Schema(description = "Latest first") val camps: List<CampView>,
    @field:Schema(description = "Staff only: `registration_clash` (the number is on two people), `registration_odd`, `maybe_twice`") val needsCheck: List<String>? = null,
    @field:Schema(description = "Staff only: too many wrong tries, so the worker's PIN does not work for now. With a sign-in code they can make a new one") val pinPaused: Boolean? = null,
    val updatedAt: Instant,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class RecordRow(
    val workerId: UUID, @field:Schema(description = "Initials only") val displayName: String, val district: String?, val cardStatus: String, val cardReceived: String,
    val lastCamp: LocalDate?, val needsCheck: List<String>,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class RecordPage(val items: List<RecordRow>, val limit: Int, val hasMore: Boolean, @field:Schema(description = "Send as `after` for the next page") val nextAfter: UUID?)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class DistrictCount(
    val district: String?, val workers: Int, val approved: Int, val cardReceived: Int, val waiting: Int, val needsCheck: Int, val withoutPhone: Int,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class RecordSummary(val total: DistrictCount, val districts: List<DistrictCount>)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SignInCodeResponse(@field:Schema(example = "K7M2Q-9XH4P", description = "Shown once; works once") val code: String, val expiresAt: Instant)

/**
 * The same record for everybody, as far as each may see it. Row security picks the rows (a worker their own, staff their districts, a super
 * admin all); this class decides how much of a row is shown, and writes every look at a person into the audit log.
 */
@Service
class RecordsService(
    private val named: NamedParameterJdbcTemplate, private val rls: RlsTransactions, private val columns: EncryptedColumns,
    private val audit: AuditService, private val signIn: WorkerRecordSignIn, private val clock: java.time.Clock,
    private val enrollments: org.bocw.platform.enrollment.EnrollmentService,
) {
    fun mine(): WorkerRecord = CurrentActor.require(Role.WORKER).let { read(it.subject, PiiLevel.FULL, staff = false) }
        .also { audit.record("record.read", "worker", it.workerId, detail = mapOf("pii" to "own")) }

    fun ofWorker(id: UUID, reason: String?): WorkerRecord {
        val actor = CurrentActor.require(*STAFF)
        val level = PiiAccess.level(actor, reason)
        return read(id, level, staff = true)
            .also { audit.record("record.read", "worker", id, reason?.trim()?.takeIf { it.isNotEmpty() }, mapOf("pii" to level.name.lowercase())) }
    }

    private fun read(id: UUID, level: PiiLevel, staff: Boolean): WorkerRecord = rls.runAsCurrent {
        val camps = named.query("SELECT camp_date, district, mandal, site, field_worker FROM camp_visit WHERE worker_id = :id ORDER BY camp_date DESC NULLS LAST, id", mapOf("id" to id)) { rs, _ ->
            CampView(rs.getDate(1)?.toLocalDate(), rs.getString(2), rs.getString(3), rs.getString(4), if (staff) rs.getString(5) else null)
        }
        named.query(
            """SELECT w.full_name_enc, w.phone_enc, w.present_district, w.updated_at, r.id, r.registration_no_enc, r.receipt_no_enc, r.village_enc, $STATUS, $RECEIVED,
                      coalesce(r.is_renewal, false), e.valid_until, e.renewal_due_on, r.has_eshram, r.has_pmsby, r.health_screened, r.needs_check, r.updated_at,
                      e.registration_no, e.application_no,
                      EXISTS (SELECT 1 FROM worker_pin p WHERE p.worker_id = w.id AND p.deleted_at IS NULL AND p.locked_until > :now)
                 $FROM WHERE w.id = :id AND w.deleted_at IS NULL""", mapOf("id" to id, "now" to java.sql.Timestamp.from(clock.instant())),
        ) { rs, _ ->
            val wc = columns.forRow("worker", id, id)
            val rc = rs.getObject(5, UUID::class.java)?.let { columns.forRow("camp_record", it, id) }
            val full = level == PiiLevel.FULL
            fun flag(i: Int) = rs.getBoolean(i).takeUnless { rs.wasNull() }
            val name = wc.dec("full_name_enc", rs.getBytes(1))!!
            WorkerRecord(
                workerId = id, masked = !full, name = if (full) name else Masking.name(name),
                phone = wc.dec("phone_enc", rs.getBytes(2))?.let { if (full) it else Masking.phone(it) }, district = rs.getString(3),
                village = if (full) rc?.dec("village_enc", rs.getBytes(8)) else null,
                registrationNo = (rs.getString(19) ?: rc?.dec("registration_no_enc", rs.getBytes(6)))?.let { if (full) it else Masking.tail(it) },
                receiptNo = (rc?.dec("receipt_no_enc", rs.getBytes(7)) ?: rs.getString(20))?.let { if (full) it else Masking.tail(it) },
                cardStatus = rs.getString(9), cardReceived = rs.getString(10), isRenewal = rs.getBoolean(11),
                validUntil = rs.getDate(12)?.toLocalDate(), renewalDueOn = rs.getDate(13)?.toLocalDate(),
                hasEshram = flag(14), hasPmsby = flag(15), healthScreened = flag(16), camps = camps, needsCheck = if (staff) texts(rs, 17) else null,
                pinPaused = if (staff) rs.getBoolean(21) else null,
                updatedAt = listOfNotNull(rs.getTimestamp(4), rs.getTimestamp(18)).max().toInstant(),
            )
        }.firstOrNull() ?: throw NotFoundException("Worker not found", "worker_not_found")
    }

    class Query(
        val district: String?, val status: String?, val received: String?, val needsCheck: Boolean?, val phone: String?, val registration: String?, val name: String?,
        val after: UUID?, val limit: Int,
    )

    fun list(q: Query): RecordPage {
        val actor = CurrentActor.require(*STAFF)
        val lookup = listOfNotNull(q.phone, q.registration, q.name).any { it.isNotBlank() }
        // a field tech meets one worker at a time: they look somebody up, they do not page through the district
        if (actor.role == Role.FIELD_TECH && !lookup) throw PiiAccess.validation("search", "search.required")
        if (q.status != null && q.status !in STATUSES) throw PiiAccess.validation("card_status", "status.invalid")
        if (q.received != null && q.received !in CardReceived.entries.map { it.wire }) throw PiiAccess.validation("card_received", "received.invalid")
        val none = RecordPage(emptyList(), q.limit, false, null)
        val where = mutableListOf("w.deleted_at IS NULL")
        val p = MapSqlParameterSource("limit", q.limit + 1)
        fun add(cond: String, name: String, v: Any?) { if (v != null) { where += cond; p.addValue(name, v) } }
        q.phone?.ifBlank { null }?.let { add("w.phone_bidx = :phone", "phone", columns.blind.phone(it) ?: return none) }
        q.name?.ifBlank { null }?.let { add("w.name_bidx = :name", "name", columns.blind.name(it) ?: return none) }
        q.registration?.ifBlank { null }?.let { raw ->
            val key = Registration.signInKey(raw)?.let { WorkerRecordSignIn.registrationIndex(columns.blind, it) }
            p.addValue("reg", key, java.sql.Types.BINARY).addValue("reg_typed", Registration.signInKey(raw))
            where += "(r.registration_bidx = :reg OR e.registration_key = :reg_typed)"
        }
        add("lower(w.present_district) = lower(:district)", "district", q.district?.ifBlank { null })
        add("$STATUS = :status", "status", q.status)
        add("$RECEIVED = :received", "received", q.received)
        if (q.needsCheck == true) where += "cardinality(r.needs_check) > 0"
        add("w.id < :after", "after", q.after)
        val rows = rls.runAsCurrent {
            named.query(
                """SELECT w.id, w.full_name_enc, w.present_district, $STATUS, $RECEIVED, (SELECT max(v.camp_date) FROM camp_visit v WHERE v.worker_id = w.id), r.needs_check
                     $FROM WHERE ${where.joinToString(" AND ")} ORDER BY w.id DESC LIMIT :limit""", p,
            ) { rs, _ ->
                val id = rs.getObject(1, UUID::class.java)
                val display = try { Masking.name(columns.forRow("worker", id, id).dec("full_name_enc", rs.getBytes(2))!!) } catch (e: CryptoException) { "(unreadable)" }
                RecordRow(id, display, rs.getString(3), rs.getString(4), rs.getString(5), rs.getDate(6)?.toLocalDate(), texts(rs, 7))
            }
        }
        val items = rows.take(q.limit)
        audit.record(
            "record.list", "worker", null,
            detail = mapOf("count" to items.size.toString(), "role" to actor.role.wire, "search" to if (lookup) "exact" else "browse"),
        )
        return RecordPage(items, q.limit, rows.size > q.limit, if (rows.size > q.limit) items.last().workerId else null)
    }

    fun summary(): RecordSummary {
        CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val districts = rls.runAsCurrent {
            named.query(
                """SELECT district, count(*), count(*) FILTER (WHERE status = 'approved'), count(*) FILTER (WHERE received = 'yes'), count(*) FILTER (WHERE status IN ('waiting', 'renewal')),
                          count(*) FILTER (WHERE odd), count(*) FILTER (WHERE no_phone)
                     FROM (SELECT w.present_district AS district, $STATUS AS status, $RECEIVED AS received, coalesce(cardinality(r.needs_check) > 0, false) AS odd, w.phone_bidx IS NULL AS no_phone
                             $FROM WHERE w.deleted_at IS NULL) x GROUP BY district ORDER BY count(*) DESC, district""", emptyMap<String, Any>(),
            ) { rs, _ -> DistrictCount(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getInt(7)) }
        }
        fun sum(f: (DistrictCount) -> Int) = districts.sumOf(f)
        return RecordSummary(
            DistrictCount(null, sum { it.workers }, sum { it.approved }, sum { it.cardReceived }, sum { it.waiting }, sum { it.needsCheck }, sum { it.withoutPhone }), districts,
        )
    }

    fun signInCode(workerId: UUID): SignInCodeResponse {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *STAFF)
        val code = rls.runAsCurrent { signIn.issueCode(actor.subject, workerId) }
        audit.record("worker.sign_in_code", "worker", workerId, detail = mapOf("role" to actor.role.wire))
        return SignInCodeResponse(code.display, code.expiresAt)
    }

    /**
     * The number on the card, written down or put right by staff: on the form of the worker, and on their line from the NGO's list. The next
     * import leaves it alone. 409 `registration_no_in_use` when somebody else has it.
     */
    fun setCardNumber(workerId: UUID, raw: String) {
        CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *STAFF)
        CurrentActor.requireNotEmulated()
        val number = raw.trim().replace(Regex("\\s+"), " ")
        if (number.length > 60 || Registration.signInKey(number) == null) throw PiiAccess.validation("registration_no", "registration_no.invalid")
        if (signIn.workersByRegistration(number).any { it != workerId }) throw org.bocw.platform.common.ConflictException("Somebody else has this card number", "registration_no_in_use")
        rls.runAsCurrent {
            if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :w AND deleted_at IS NULL", mapOf("w" to workerId), Int::class.java) == 0) throw NotFoundException("Worker not found", "worker_not_found")
            val form = named.query(
                "SELECT id, version FROM enrollment WHERE worker_id = :w AND deleted_at IS NULL AND status <> 'rejected' ORDER BY created_at DESC, id DESC LIMIT 1", mapOf("w" to workerId),
            ) { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getInt(2) }.firstOrNull()
            val line = named.query("SELECT id FROM camp_record WHERE worker_id = :w AND deleted_at IS NULL FOR UPDATE", mapOf("w" to workerId)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
            if (form == null && line == null) throw org.bocw.platform.common.ConflictException("This worker has no form yet", "no_form_yet")
            form?.let { (id, version) -> enrollments.patch(id, org.bocw.platform.enrollment.EnrollmentPatchRequest(version = version, registrationNo = number)) }
            line?.let { id ->
                val index = WorkerRecordSignIn.registrationIndex(columns.blind, Registration.signInKey(number)!!)
                // a hidden record gives the number up, like its mobile; when it is brought back, somebody has to look at it
                rls.run(org.bocw.platform.common.RlsContext.system()) {
                    named.update(
                        """UPDATE camp_record r SET registration_bidx = NULL, needs_check = array_append(array_remove(r.needs_check, 'registration_clash'), 'registration_clash'), version = r.version + 1
                             FROM worker w WHERE w.id = r.worker_id AND w.deleted_at IS NOT NULL AND r.registration_bidx = :i AND r.worker_id <> :w""", mapOf("i" to index, "w" to workerId),
                    )
                }
                rls.runAsCurrent { named.update(
                    """UPDATE camp_record SET registration_no_enc = :n, registration_bidx = :i, number_by_staff = true, version = version + 1,
                              needs_check = array_remove(array_remove(needs_check, 'registration_clash'), 'registration_odd') WHERE id = :id""",
                    MapSqlParameterSource("id", id).addValue("n", columns.forRow("camp_record", id, workerId).enc("registration_no_enc", number), java.sql.Types.BINARY)
                        .addValue("i", index, java.sql.Types.BINARY),
                ) }
            }
        }
        audit.record("record.card_number", "worker", workerId)
    }

    private fun texts(rs: java.sql.ResultSet, i: Int): List<String> = (rs.getArray(i)?.array as? Array<*>)?.map { it.toString() }.orEmpty()

    private companion object {
        val STAFF = arrayOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR, Role.FIELD_TECH)
        val STATUSES = CardStatus.entries.map { it.wire } + "not_applied" + "filled" + "lapsed"

        /** The NGO's own line first; somebody only registered in the apps gets the same fields from their latest enrollment. */
        const val FROM = """FROM worker w LEFT JOIN camp_record r ON r.worker_id = w.id AND r.deleted_at IS NULL
                 LEFT JOIN LATERAL (SELECT x.status, x.registration_no, x.registration_key, x.application_no, x.valid_until, x.renewal_due_on FROM enrollment x
                                     WHERE x.worker_id = w.id AND x.deleted_at IS NULL 
                                     ORDER BY (x.status = 'approved') DESC, CASE WHEN x.status = 'approved' THEN x.valid_until END DESC NULLS LAST, x.created_at DESC, x.id DESC LIMIT 1) e ON true"""
        const val STATUS = """CASE WHEN e.status = 'approved' OR (e.status IN ('captured', 'submitted') AND r.card_status = 'approved') THEN 'approved'
                 WHEN e.status = 'rejected' THEN 'rejected' WHEN e.status = 'lapsed' THEN 'lapsed' WHEN e.status = 'captured' THEN 'filled' WHEN e.status = 'submitted' THEN 'waiting'
                 ELSE coalesce(r.card_status, 'not_applied') END"""
        const val RECEIVED = "coalesce(r.card_received, 'unknown')"
    }
}

@RestController
@Tag(name = "Records", description = "The NGO's records: which camps a worker came to and what became of the labour card. The same for the web and both apps.")
@SecurityRequirement(name = "bearerAuth")
class RecordsController(private val records: RecordsService) {
    @GetMapping("/v1/me/record")
    @Operation(summary = "The signed-in worker's own record", description = "Workers only (403 for staff). The server picks the record from the sign-in; there is nothing to pass.")
    fun mine(): WorkerRecord = records.mine()

    @GetMapping("/v1/workers/{id}/record")
    @Operation(
        summary = "One worker's record, for staff (audit logged)",
        description = "Staff see workers of their own districts only (404 otherwise). Office staff get initials and last digits unless they give a `reason` (3-200 characters); " +
            "a field tech, who has the worker in front of them, sees it in full. Every look is logged.",
    )
    fun one(@PathVariable id: UUID, @Parameter(description = "Why the full details are needed (office staff)") @RequestParam("reason", required = false) reason: String?): WorkerRecord =
        records.ofWorker(id, reason)

    @GetMapping("/v1/records")
    @Operation(
        summary = "List records, for staff (initials only, audit logged)",
        description = "Only the caller's districts. Exact lookups: `phone`, `registration_no`, `name` (a field tech must use one: 422 `search.required`). Filters: `district`, `card_status`, " +
            "`card_received`, `needs_check=true`. Follow `next_after` (send it as `after`) while `has_more`.",
    )
    fun list(
        @RequestParam("district", required = false) district: String?, @RequestParam("card_status", required = false) status: String?,
        @RequestParam("card_received", required = false) received: String?, @RequestParam("needs_check", required = false) needsCheck: Boolean?,
        @RequestParam("phone", required = false) phone: String?, @RequestParam("registration_no", required = false) registration: String?,
        @RequestParam("name", required = false) name: String?, @RequestParam("after", required = false) after: UUID?, @RequestParam("limit", defaultValue = "50") limit: Int,
    ): RecordPage = records.list(RecordsService.Query(district, status, received, needsCheck, phone, registration, name, after, limit.coerceIn(1, 100)))

    @GetMapping("/v1/records/summary")
    @Operation(summary = "Counts for the caller's districts (office staff, no personal data)")
    fun summary(): RecordSummary = records.summary()

    @PostMapping("/v1/workers/{id}/sign-in-code")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Give a worker without a usable mobile a one-time sign-in code (staff, audit logged)",
        description = "Hand it to the worker in person after checking who they are. Works once, for 24 hours; a new code cancels the one before. The worker signs in with POST /v1/auth/worker/code/login and then sets a PIN.",
    )
    fun signInCode(@PathVariable id: UUID): SignInCodeResponse = records.signInCode(id)

    @PutMapping("/v1/workers/{id}/card-number")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(
        summary = "Write down or put right the number on a worker's card (staff, audit logged)",
        description = "With it and a PIN the worker signs in without a mobile. 409 `registration_no_in_use`; 409 `no_form_yet` for a worker without a form or a line in the NGO's list.",
    )
    fun cardNumber(@PathVariable id: UUID, @RequestBody req: CardNumberRequest) = records.setCardNumber(id, req.registrationNo)
}
