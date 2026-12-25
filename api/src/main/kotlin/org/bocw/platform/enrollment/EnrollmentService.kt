package org.bocw.platform.enrollment

import java.sql.ResultSet
import java.time.Clock
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RecordSource
import org.bocw.platform.common.WorkerWrites
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.shared.draft.EnrollmentDraft
import org.bocw.shared.draft.MapperContext
import org.bocw.shared.enums.DocumentAttached
import org.bocw.shared.enums.MembershipTerm
import org.bocw.shared.enums.SignatureType
import org.bocw.shared.form.FormEnclosures
import org.bocw.shared.form.FormXXVIIValidator
import org.bocw.shared.id.Uuid7
import org.bocw.shared.membership.MembershipPolicy
import org.bocw.shared.text.TextNormalizer
import org.bocw.shared.validation.Severity
import org.bocw.shared.validation.ValidationIssue
import org.bocw.shared.validation.ValidationIssue.Companion.error
import org.bocw.shared.validation.hasErrors
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * Enrollments (Form XXVII applications). Lifecycle: captured -> submitted -> approved | rejected -> lapsed (from approved).
 * Approval fixes `enrolled_on`, `valid_until = enrolled_on + term` and `renewal_due_on = valid_until - 30 days` through [MembershipPolicy]
 * and publishes an `eligibility_recompute` outbox event in the same transaction ([DomainEvents]).
 */
@Service
class EnrollmentService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
    private val events: DomainEvents,
    private val family: FamilyService,
    private val numbers: org.bocw.platform.identity.WorkerRecordSignIn,
) {
    companion object {
        private val PATCHERS = arrayOf(Role.FIELD_TECH, Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        private val TRANSITIONS = mapOf(
            "captured" to setOf("submitted"),
            "submitted" to setOf("approved", "rejected"),
            "approved" to setOf("lapsed"),
            "rejected" to emptySet(),
            "lapsed" to emptySet(),
        )
        private const val OFFICE_NO_MAX = 60

        /** A form on its way, or a card that need not be renewed yet (`:today`). In the renewal month a new form is what is wanted. */
        const val OPEN = "(status IN ('captured', 'submitted') OR (status = 'approved' AND coalesce(renewal_due_on, valid_until, 'infinity') > :today))"
    }

    private val select = """SELECT id, worker_id, board, form_code, application_no, registration_no, acknowledgement_no, membership_term, registration_fee_inr, membership_fee_inr,
        fee_paid_on, declared_on, declared_place, signature_type, documents_attached, enrolled_on, valid_until, renewal_due_on, capture_bundle_id, status, version, created_at FROM enrollment"""

    private fun ResultSet.date(i: Int) = getDate(i)?.toLocalDate()
    private fun ResultSet.intOrNull(i: Int) = getInt(i).takeUnless { wasNull() }

    private fun view(rs: ResultSet) = EnrollmentView(
        rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
        rs.intOrNull(9), rs.intOrNull(10), rs.date(11), rs.date(12), rs.getString(13), rs.getString(14), (rs.getArray(15)?.array as Array<*>?)?.map { it as String } ?: emptyList(),
        rs.date(16), rs.date(17), rs.date(18), rs.getObject(19, UUID::class.java), rs.getString(20), rs.getInt(21), rs.getTimestamp(22).toInstant(),
    )

    /** Inside a transaction (RLS applied). */
    fun get(id: UUID): EnrollmentView =
        named.query("$select WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id)) { rs, _ -> view(rs) }.firstOrNull() ?: throw NotFoundException("Enrollment not found", "enrollment_not_found")

    fun getById(id: UUID): EnrollmentView {
        CurrentActor.require()
        val v = tx.runAsCurrent { get(id) }
        audit.record("enrollment.read", "enrollment", id, detail = mapOf("worker_id" to v.workerId.toString()))
        return v
    }

    fun listForWorker(workerId: UUID): List<EnrollmentView> {
        CurrentActor.require()
        val out = tx.runAsCurrent {
            if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :id AND deleted_at IS NULL", mapOf("id" to workerId), Int::class.java) == 0) throw NotFoundException("Worker not found", "worker_not_found")
            named.query("$select WHERE worker_id = :w AND deleted_at IS NULL ORDER BY created_at, id", mapOf("w" to workerId)) { rs, _ -> view(rs) }
        }
        audit.record("enrollment.list", "worker", workerId, detail = mapOf("count" to out.size.toString()))
        return out
    }

    // ================================================================== create

    /** [clientId]: the id chosen offline (sync push create); a server UUIDv7 otherwise. */
    fun create(workerId: UUID, req: EnrollmentCreateRequest, clientId: UUID? = null): EnrollmentResponse {
        val actor = WorkerWrites.require()
        val today = Biz.todayJava(clock)
        val issues = mutableListOf<ValidationIssue>()
        val board = req.board?.trim()?.ifEmpty { null } ?: MapperContext.BOARD_TS_BOCWWB
        val formCode = req.formCode?.trim()?.ifEmpty { null } ?: MapperContext.FORM_CODE_TS_XXVII
        if (board != MapperContext.BOARD_TS_BOCWWB) issues += error("enrollment.board", "board.unsupported", "Only TS-BOCWWB is supported.")
        if (formCode != MapperContext.FORM_CODE_TS_XXVII) issues += error("enrollment.form_code", "form_code.unsupported", "Only TS-FORM-XXVII is supported.")

        val explicitTerm = req.membershipTerm?.let { t -> MembershipTerm.fromCode(t).also { if (it == null) issues += error("enrollment.membership_term", "term.invalid", "Term must be 1y or 5y.") } }
        val enclosures = FormEnclosures(explicitTerm, req.registrationFeeInr, req.membershipFeeInr)
        if (req.membershipTerm == null || explicitTerm != null) issues += FormXXVIIValidator.validateTermAndFees(enclosures)
        val term = FormXXVIIValidator.resolveTerm(enclosures)

        val signature = req.signatureType?.let { s -> SignatureType.fromCode(s).also { if (it == null) issues += error("enrollment.signature_type", "signature_type.invalid", "Must be signature or thumb_impression.") } }
        val docs = documents(req.documentsAttached, issues)
        req.feePaidOn?.let { if (it > today) issues += error("enrollment.fee_paid_on", "fees.paid_on_future", "Fee payment date is in the future.") }
        req.declaredOn?.let { if (it > today) issues += error("enrollment.declared_on", "declaration.date_future", "Declaration date is in the future.") }
        val place = req.declaredPlace?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() }
        if ((place?.length ?: 0) > 120) issues += error("enrollment.declared_place", "too_long", "Value is too long.")
        val appNo = officeNo(req.applicationNo, "enrollment.application_no", issues)
        val ackNo = officeNo(req.acknowledgementNo, "enrollment.acknowledgement_no", issues)
        if (issues.hasErrors()) throw validationFailed(issues)

        val id = clientId ?: UUID.fromString(Uuid7.generate())
        try {
            tx.runAsCurrent {
                val status = named.query("SELECT status FROM worker WHERE id = :id AND deleted_at IS NULL", mapOf("id" to workerId)) { rs, _ -> rs.getString(1) }.firstOrNull()
                    ?: throw NotFoundException("Worker not found", "worker_not_found")
                if (status == "deceased") throw ConflictException("The worker is recorded as deceased", "worker_deceased")
                req.captureBundleId?.let { b ->
                    if (named.queryForObject("SELECT count(*) FROM capture_bundle WHERE id = :b", mapOf("b" to b), Int::class.java) == 0) throw PiiAccess.validation("enrollment.capture_bundle_id", "bundle.not_found")
                }
                val open = named.queryForObject(
                    "SELECT count(*) FROM enrollment WHERE worker_id = :w AND board = :b AND $OPEN AND deleted_at IS NULL",
                    mapOf("w" to workerId, "b" to board, "today" to java.sql.Date.valueOf(today)), Int::class.java,
                )!!
                if (open > 0) throw ConflictException("The worker already has an open enrollment with this board", "enrollment_exists")
                insert(actor, id, workerId, board, formCode, appNo, null, ackNo, term!!, req.feePaidOn, req.declaredOn, place, signature, docs, req.captureBundleId, "captured",
                    RecordSource.of(actor, creating = true, captured = req.captureBundleId != null))
                events.eligibilityRecompute(workerId, "enrollment.created")
            }
        } catch (e: DuplicateKeyException) {
            if (e.message?.contains("enrollment_pkey") == true) throw ConflictException("A record with this id already exists", "entity_exists")
            throw ConflictException("Application number already in use", "application_no_in_use")
        }
        audit.record("enrollment.create", "enrollment", id, detail = mapOf("worker_id" to workerId.toString()))
        return EnrollmentResponse(tx.runAsCurrent { get(id) }, issues.filter { it.severity == Severity.WARNING }.map { IssueDto.of(it) })
    }

    /** From the Form XXVII mapper (inside the worker-creation transaction). */
    fun insertDraft(actor: AuthenticatedPrincipal, d: EnrollmentDraft, source: String) {
        insert(
            actor, UUID.fromString(d.id), UUID.fromString(d.workerId), d.board, d.formCode, d.applicationNo, d.registrationNo, d.acknowledgementNo,
            d.membershipTerm ?: error("term is validated before mapping"), d.feePaidOn?.toJava(), d.declaredOn?.toJava(), d.declaredPlace, d.signatureType, d.documentsAttached,
            d.captureBundleId?.let(UUID::fromString), d.status.code, source,
        )
    }

    private fun insert(
        actor: AuthenticatedPrincipal, id: UUID, workerId: UUID, board: String, formCode: String, appNo: String?, regNo: String?, ackNo: String?, term: MembershipTerm,
        feePaidOn: java.time.LocalDate?, declaredOn: java.time.LocalDate?, place: String?, signature: SignatureType?, docs: List<DocumentAttached>, bundleId: UUID?, status: String,
        source: String,
    ) {
        named.update(
            """INSERT INTO enrollment (id, worker_id, board, form_code, application_no, registration_no, acknowledgement_no, membership_term, registration_fee_inr, membership_fee_inr,
                      fee_paid_on, declared_on, declared_place, signature_type, documents_attached, capture_bundle_id, status, created_by, record_source, registration_key)
               VALUES (:id, :w, :board, :form, :app, :reg, :ack, :term, :rf, :mf, :paid, :decl, :place, :sig, CAST(:docs AS text[]), :bundle, :status, :by, :src, :key)""",
            MapSqlParameterSource().addValue("id", id).addValue("w", workerId).addValue("board", board).addValue("form", formCode).addValue("app", appNo).addValue("reg", regNo)
                .addValue("ack", ackNo).addValue("term", term.code).addValue("rf", MembershipPolicy.REGISTRATION_FEE_INR).addValue("mf", MembershipPolicy.membershipFee(term))
                .addValue("paid", feePaidOn?.let(java.sql.Date::valueOf)).addValue("decl", declaredOn?.let(java.sql.Date::valueOf)).addValue("place", place).addValue("sig", signature?.code)
                .addValue("docs", docs.joinToString(",", "{", "}") { it.code }).addValue("bundle", bundleId).addValue("status", status).addValue("by", actor.subject).addValue("src", source)
                .addValue("key", regNo?.let(org.bocw.platform.records.Registration::signInKey)),
        )
    }

    private fun documents(raw: List<String>?, issues: MutableList<ValidationIssue>): List<DocumentAttached> = raw.orEmpty().mapNotNull { c ->
        DocumentAttached.fromCode(c).also { if (it == null) issues += error("enrollment.documents_attached", "documents_attached.invalid", "Unknown document type.") }
    }.distinct()

    private fun officeNo(raw: String?, field: String, issues: MutableList<ValidationIssue>): String? {
        val v = raw?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() } ?: return null
        if (v.length > OFFICE_NO_MAX) issues += error(field, "too_long", "Value is too long.")
        return v
    }

    // ================================================================== patch / status

    fun patch(id: UUID, req: EnrollmentPatchRequest): EnrollmentResponse {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *PATCHERS)
        val version = req.version ?: throw PiiAccess.validation("version", "version.required")
        val today = Biz.todayJava(clock)
        val issues = mutableListOf<ValidationIssue>()
        val newTerm = req.membershipTerm?.let { t -> MembershipTerm.fromCode(t).also { if (it == null) issues += error("enrollment.membership_term", "term.invalid", "Term must be 1y or 5y.") } }
        val signature = req.signatureType?.let { s -> SignatureType.fromCode(s).also { if (it == null) issues += error("enrollment.signature_type", "signature_type.invalid", "Must be signature or thumb_impression.") } }
        val docs = req.documentsAttached?.let { documents(it, issues) }
        req.feePaidOn?.let { if (it > today) issues += error("enrollment.fee_paid_on", "fees.paid_on_future", "Fee payment date is in the future.") }
        req.declaredOn?.let { if (it > today) issues += error("enrollment.declared_on", "declaration.date_future", "Declaration date is in the future.") }
        req.enrolledOn?.let { if (it > today) issues += error("enrollment.enrolled_on", "enrolled_on.future", "Approval date is in the future.") }
        if (req.status != null && req.status !in TRANSITIONS) issues += error("enrollment.status", "status.invalid", "Not a valid status.")
        val appNo = officeNo(req.applicationNo, "enrollment.application_no", issues)
        val regNo = officeNo(req.registrationNo, "enrollment.registration_no", issues)
        val ackNo = officeNo(req.acknowledgementNo, "enrollment.acknowledgement_no", issues)
        val place = req.declaredPlace?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() }
        if (issues.hasErrors()) throw validationFailed(issues)

        // two people with one number could both not sign in with it, and the second is a slip of the pen
        if (regNo != null) {
            val mine = tx.runAsCurrent { named.query("SELECT worker_id FROM enrollment WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull() }
            if (mine != null && numbers.workersByRegistration(regNo).any { it != mine }) throw ConflictException("Somebody else has this card number", "registration_no_in_use")
        }

        var from = ""
        var workerId: UUID? = null
        try {
            tx.runAsCurrent {
                val cur = named.query("$select WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ -> view(rs) }.firstOrNull() ?: throw NotFoundException("Enrollment not found", "enrollment_not_found")
                if (cur.version != version) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to cur.version))
                from = cur.status; workerId = cur.workerId
                val sets = linkedMapOf<String, Any?>()
                appNo?.let { sets["application_no"] = it }
                regNo?.let { sets["registration_no"] = it; sets["registration_key"] = org.bocw.platform.records.Registration.signInKey(it) }
                ackNo?.let { sets["acknowledgement_no"] = it }
                req.feePaidOn?.let { sets["fee_paid_on"] = java.sql.Date.valueOf(it) }
                req.declaredOn?.let { sets["declared_on"] = java.sql.Date.valueOf(it) }
                place?.let { sets["declared_place"] = it }
                signature?.let { sets["signature_type"] = it.code }
                docs?.let { sets["documents_attached"] = it.joinToString(",", "{", "}") { d -> d.code } }
                var term = MembershipTerm.fromCode(cur.membershipTerm)!!
                if (newTerm != null && newTerm != term) {
                    if (cur.status !in setOf("captured", "submitted")) throw ApiException(HttpStatus.CONFLICT, "term_locked", "The membership term cannot change after approval or rejection")
                    term = newTerm
                    sets["membership_term"] = term.code
                    sets["registration_fee_inr"] = MembershipPolicy.REGISTRATION_FEE_INR
                    sets["membership_fee_inr"] = MembershipPolicy.membershipFee(term)
                }
                val target = req.status ?: cur.status
                if (target != cur.status) {
                    if (target !in TRANSITIONS.getValue(cur.status)) throw ApiException(HttpStatus.CONFLICT, "invalid_transition", "Status cannot change from ${cur.status} to $target")
                    sets["status"] = target
                    when (target) {
                        "submitted" -> family.assertSharesCommit(cur.workerId)
                        "approved" -> {
                            if ((appNo ?: cur.applicationNo) == null && (regNo ?: cur.registrationNo) == null) throw PiiAccess.validation("enrollment.application_no", "office_number.required")
                            val on = req.enrolledOn ?: today
                            val s = MembershipPolicy.schedule(on.toShared(), term)
                            sets["enrolled_on"] = java.sql.Date.valueOf(on); sets["valid_until"] = java.sql.Date.valueOf(s.validUntil.toJava()); sets["renewal_due_on"] = java.sql.Date.valueOf(s.renewalDueOn.toJava())
                        }
                    }
                } else if (req.enrolledOn != null) {
                    if (cur.status != "approved") throw PiiAccess.validation("enrollment.enrolled_on", "enrolled_on.not_allowed")
                    val s = MembershipPolicy.schedule(req.enrolledOn.toShared(), term)
                    sets["enrolled_on"] = java.sql.Date.valueOf(req.enrolledOn); sets["valid_until"] = java.sql.Date.valueOf(s.validUntil.toJava()); sets["renewal_due_on"] = java.sql.Date.valueOf(s.renewalDueOn.toJava())
                }
                if (sets.isEmpty()) return@runAsCurrent
                sets["record_source"] = RecordSource.of(actor, creating = false)
                val params = MapSqlParameterSource(sets).addValue("id", id).addValue("v", version)
                val setSql = sets.keys.joinToString { if (it == "documents_attached") "$it = CAST(:$it AS text[])" else "$it = :$it" } + ", version = version + 1"
                if (named.update("UPDATE enrollment SET $setSql WHERE id = :id AND version = :v", params) != 1) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict")
                if (target == "lapsed") lapseWorker(cur.workerId)
                regNo?.let { numbers.writeOnList(cur.workerId, it) }        // both places say the same, whichever screen it was typed on
                events.eligibilityRecompute(cur.workerId, if ("status" in sets) "enrollment.$target" else "enrollment.updated")
            }
        } catch (e: DuplicateKeyException) {
            throw ConflictException("Application number already in use", "application_no_in_use")
        }
        audit.record("enrollment.update", "enrollment", id, detail = mapOf("worker_id" to workerId.toString(), "from" to from, "to" to (req.status ?: from)))
        return EnrollmentResponse(tx.runAsCurrent { get(id) })
    }

    /**
     * The form is not going to the board: the worker changed their mind, or it was a mistake. Only before it was sent. It was never with the board, so
     * nobody is told that the board refused it; a new form can be made at any time.
     */
    fun takeBack(id: UUID, reason: String?) {
        CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *PATCHERS)
        CurrentActor.requireNotEmulated()
        val why = PiiAccess.requireReason(reason)
        val worker = tx.runAsCurrent {
            val cur = named.query("$select WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ -> view(rs) }.firstOrNull() ?: throw NotFoundException("Enrollment not found", "enrollment_not_found")
            if (cur.status != "captured") throw ConflictException("The form has gone to the board already", "form_sent_already")
            named.update("UPDATE enrollment SET deleted_at = now(), deleted_reason = :r, version = version + 1 WHERE id = :id", mapOf("id" to id, "r" to why))
            events.eligibilityRecompute(cur.workerId, "enrollment.updated")
            cur.workerId
        }
        audit.record("enrollment.take_back", "enrollment", id, why, mapOf("worker_id" to worker.toString()))
    }

    /**
     * What the card says, written down by staff: number, date and for how long. It answers a form that is with the board, puts a wrong number or
     * date right, or, with [CardRequest.renewed], after a lapse or for somebody who is only on the NGO's list, starts a new membership next to the old one.
     */
    fun writeCard(workerId: UUID, req: CardRequest): EnrollmentResponse {
        val actor = CurrentActor.requireStaffPerm(org.bocw.platform.common.Perms.WORK_CASES, *PATCHERS)
        CurrentActor.requireNotEmulated()
        val issues = mutableListOf<ValidationIssue>()
        val number = officeNo(req.registrationNo, "enrollment.registration_no", issues)?.takeIf { org.bocw.platform.records.Registration.signInKey(it) != null }
            ?: throw PiiAccess.validation("enrollment.registration_no", "registration_no.invalid")
        val on = req.approvedOn ?: throw PiiAccess.validation("enrollment.enrolled_on", "enrolled_on.required")
        if (on > Biz.todayJava(clock)) throw PiiAccess.validation("enrollment.enrolled_on", "enrolled_on.future")
        val term = req.membershipTerm?.let { MembershipTerm.fromCode(it) ?: throw PiiAccess.validation("enrollment.membership_term", "term.invalid") }
        if (issues.hasErrors()) throw validationFailed(issues)
        if (numbers.workersByRegistration(number).any { it != workerId }) throw ConflictException("Somebody else has this card number", "registration_no_in_use")
        return audit.whenItHolds { tx.runAsCurrent {
            // the card of somebody who has died still matters: the family's claim rests on its date
            val died = (named.query("SELECT deceased_on FROM worker WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to workerId)) { rs, _ -> java.util.Optional.ofNullable(rs.getDate(1)) }.firstOrNull()
                ?: throw NotFoundException("Worker not found", "worker_not_found")).orElse(null)?.toLocalDate()
            if (died != null && on > died) throw PiiAccess.validation("enrollment.enrolled_on", "enrolled_on.after_death")
            val all = named.query("$select WHERE worker_id = :w AND deleted_at IS NULL ORDER BY created_at DESC, id DESC", mapOf("w" to workerId)) { rs, _ -> view(rs) }
            val waiting = all.firstOrNull { it.status == "captured" || it.status == "submitted" }
            val held = all.filter { it.status == "approved" }.maxByOrNull { it.enrolledOn!! }
            val over = all.filter { it.status == "lapsed" && it.enrolledOn != null }.maxByOrNull { it.enrolledOn!! }
            if (req.right) return@runAsCurrent putRight(held ?: over ?: throw ConflictException("There is no card to put right", "no_card_yet"), number, on, term)
            if (!req.renewed) (held ?: over?.takeIf { waiting == null })?.let { return@runAsCurrent putRight(it, number, on, term) }
            all.mapNotNull { it.enrolledOn }.maxOrNull()?.let { if (on <= it) throw PiiAccess.validation("enrollment.enrolled_on", "enrolled_on.not_newer") }
            val form = waiting ?: UUID.fromString(Uuid7.generate()).let { id ->
                val for_ = term ?: all.firstOrNull()?.let { MembershipTerm.fromCode(it.membershipTerm) } ?: throw PiiAccess.validation("enrollment.membership_term", "term.required")
                insert(actor, id, workerId, MapperContext.BOARD_TS_BOCWWB, MapperContext.FORM_CODE_TS_XXVII, null, null, null, for_, null, null, null, null, emptyList(), null, "submitted", RecordSource.of(actor, creating = true))
                get(id)
            }
            val sent = if (form.status == "captured") patch(form.id, EnrollmentPatchRequest(version = form.version, status = "submitted")).enrollment else form
            val done = patch(form.id, EnrollmentPatchRequest(version = sent.version, status = "approved", registrationNo = number, enrolledOn = on, membershipTerm = term?.code))
            // the card before is history from now on: nobody is reminded to renew it
            held?.let { named.update("UPDATE enrollment SET status = 'lapsed', version = version + 1 WHERE id = :id", mapOf("id" to it.id)) }
            wake(workerId)
            events.eligibilityRecompute(workerId, "enrollment.approved")
            done
        } }
    }

    /** The current card, or the last one: a wrong date may be the only reason why it counts as over. */
    private fun putRight(card: EnrollmentView, number: String, on: java.time.LocalDate, term: MembershipTerm?): EnrollmentResponse {
        var version = card.version
        if (card.status == "lapsed") {
            named.update("UPDATE enrollment SET status = 'approved', version = version + 1 WHERE id = :id", mapOf("id" to card.id))
            version++
        }
        if (term != null && term.code != card.membershipTerm) {
            named.update(
                "UPDATE enrollment SET membership_term = :t, registration_fee_inr = :rf, membership_fee_inr = :mf, version = version + 1 WHERE id = :id",
                mapOf("id" to card.id, "t" to term.code, "rf" to MembershipPolicy.REGISTRATION_FEE_INR, "mf" to MembershipPolicy.membershipFee(term)),
            )
            version++
        }
        val out = patch(card.id, EnrollmentPatchRequest(version = version, registrationNo = number, enrolledOn = on))
        if (card.status != "lapsed") return out
        if (out.enrollment.validUntil!! < Biz.todayJava(clock)) named.update("UPDATE enrollment SET status = 'lapsed', version = version + 1 WHERE id = :id", mapOf("id" to card.id))
        else wake(card.workerId)
        events.eligibilityRecompute(card.workerId, "enrollment.updated")
        return EnrollmentResponse(get(card.id))
    }

    /** With a card that is good again, somebody who was lapsed is a member again. */
    private fun wake(worker: UUID) {
        named.update("UPDATE worker SET status = 'active', version = version + 1 WHERE id = :w AND status = 'lapsed' AND worker_has_required_consents(id)", mapOf("w" to worker))
    }

    /** An active worker whose last approved enrollment lapsed becomes `lapsed`. Inside a transaction. */
    private fun lapseWorker(workerId: UUID) {
        val others = named.queryForObject(
            "SELECT count(*) FROM enrollment WHERE worker_id = :w AND status = 'approved' AND deleted_at IS NULL", mapOf("w" to workerId), Int::class.java,
        )!!
        if (others == 0) named.update("UPDATE worker SET status = 'lapsed', version = version + 1 WHERE id = :w AND status = 'active'", mapOf("w" to workerId))
    }
}
