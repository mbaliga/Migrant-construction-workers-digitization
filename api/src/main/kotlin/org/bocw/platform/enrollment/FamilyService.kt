package org.bocw.platform.enrollment

import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Clock
import java.time.Period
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
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.shared.draft.DependantDraft
import org.bocw.shared.draft.NomineeDraft
import org.bocw.shared.enums.Gender
import org.bocw.shared.enums.Relation
import org.bocw.shared.text.TextNormalizer
import org.bocw.shared.validation.AgeRules
import org.bocw.shared.validation.Ifsc
import org.bocw.shared.validation.NomineeRules
import org.bocw.shared.validation.Percent2
import org.bocw.shared.validation.Phone
import org.bocw.shared.validation.Severity
import org.bocw.shared.validation.ValidationIssue
import org.bocw.shared.validation.ValidationIssue.Companion.error
import org.bocw.shared.validation.ValidationIssue.Companion.warning
import org.bocw.shared.validation.hasErrors
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service


/** Dependants (item 5) and nominees (item 6) of a worker, encrypted under the WORKER's data key so one crypto-shred erases the family. */
@Service
class FamilyService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val columns: EncryptedColumns,
    private val clock: Clock,
    private val events: DomainEvents,
) {
    // ================================================================== dependants

    private class DepRow(val id: UUID, val workerId: UUID, val nameEnc: ByteArray, val relation: String, val age: Int?, val capturedOn: java.time.LocalDate,
                         val dobEnc: ByteArray?, val gender: String?, val isStudent: Boolean?, val schoolClass: String?, val disability: Boolean?, val version: Int)

    private val depSelect = "SELECT id, worker_id, full_name_enc, relation, age_at_capture, captured_on, dob_enc, gender, is_student, school_class, disability, version FROM dependant"

    private fun depRow(rs: ResultSet) = DepRow(
        rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBytes(3), rs.getString(4), rs.getInt(5).takeUnless { rs.wasNull() },
        rs.getDate(6).toLocalDate(), rs.getBytes(7), rs.getString(8), rs.getBoolean(9).takeUnless { rs.wasNull() }, rs.getString(10),
        rs.getBoolean(11).takeUnless { rs.wasNull() }, rs.getInt(12),
    )

    private fun dependantView(r: DepRow, level: PiiLevel): DependantView {
        val rc = columns.forRow("dependant", r.id, r.workerId)
        val name = rc.dec("full_name_enc", r.nameEnc)!!
        val dob = rc.dec("dob_enc", r.dobEnc)?.let { java.time.LocalDate.parse(it) }
        val age = currentAge(r.age, r.capturedOn, dob)
        return DependantView(
            r.id, r.workerId, if (level == PiiLevel.FULL) name else Masking.name(name), r.relation, r.age, r.capturedOn, if (level == PiiLevel.FULL) dob else null,
            r.gender, r.isStudent, r.schoolClass, r.disability, age?.let { it < NomineeRules.MINOR_AGE_LIMIT }, r.version, level != PiiLevel.FULL, age,
        )
    }

    /** Age today: from the date of birth when known, else the age recorded at capture rolled forward by the elapsed years. */
    private fun currentAge(ageAtCapture: Int?, capturedOn: java.time.LocalDate, dob: java.time.LocalDate?): Int? {
        val today = Biz.todayJava(clock)
        return when {
            dob != null -> Period.between(dob, today).years
            ageAtCapture != null -> ageAtCapture + Period.between(capturedOn, today).years.coerceAtLeast(0)
            else -> null
        }
    }

    /** True / false for a live dependant of the worker (minor = under 18), null when it does not exist or its age is unknown. Inside a transaction. */
    fun dependantIsMinor(workerId: UUID, dependantId: UUID): Boolean? {
        val r = named.query("$depSelect WHERE id = :id AND worker_id = :w AND deleted_at IS NULL", mapOf("id" to dependantId, "w" to workerId)) { rs, _ -> depRow(rs) }.firstOrNull()
            ?: throw PiiAccess.validation("dependant_id", "dependant.not_found")
        val dob = columns.forRow("dependant", r.id, r.workerId).dec("dob_enc", r.dobEnc)?.let { java.time.LocalDate.parse(it) }
        return currentAge(r.age, r.capturedOn, dob)?.let { it < NomineeRules.MINOR_AGE_LIMIT }
    }

    /** Inside a transaction (RLS applied). */
    fun listDependants(workerId: UUID, level: PiiLevel): List<DependantView> =
        named.query("$depSelect WHERE worker_id = :w AND deleted_at IS NULL ORDER BY created_at, id", mapOf("w" to workerId)) { rs, _ -> depRow(rs) }.map { dependantView(it, level) }

    fun listDependants(workerId: UUID, reason: String?): List<DependantView> {
        val actor = CurrentActor.require()
        val level = PiiAccess.level(actor, reason)
        val out = tx.runAsCurrent { requireWorker(workerId); listDependants(workerId, level) }
        audit.record("dependant.list", "worker", workerId, reason?.trim()?.takeIf { it.isNotEmpty() }, mapOf("pii" to level.name.lowercase(), "count" to out.size.toString()))
        return out
    }

    private fun requireWorker(id: UUID) {
        if (named.queryForObject("SELECT count(*) FROM worker WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id), Int::class.java) == 0) throw NotFoundException("Worker not found", "worker_not_found")
    }

    /** The worker chose while they lived. Whoever they chose stays, whichever way the change comes. */
    private fun nomineesStay(workerId: UUID) {
        val taken = named.queryForObject(
            "SELECT count(*) FROM worker w WHERE w.id = :id AND w.status = 'deceased' AND EXISTS (SELECT 1 FROM nominee n WHERE n.worker_id = w.id AND n.deleted_at IS NULL)", mapOf("id" to workerId), Int::class.java,
        )!!
        if (taken > 0) throw ConflictException("The worker chose a nominee before they died", "nominee_chosen")
    }

    private class DepInput(val name: String, val relation: String, val age: Int?, val capturedOn: java.time.LocalDate, val dob: java.time.LocalDate?, val gender: String?,
                           val isStudent: Boolean?, val schoolClass: String?, val disability: Boolean?)

    private fun validateDependant(req: DependantRequest, existing: DepRow?, existingName: String?, existingDob: java.time.LocalDate?, issues: MutableList<ValidationIssue>): DepInput? {
        val name = (req.fullName?.let(TextNormalizer::collapseWhitespace) ?: existingName).orEmpty()
        if (name.isEmpty()) issues += error("dependant.full_name", "name.required", "Dependant name is required.")
        if (name.length > 200) issues += error("dependant.full_name", "too_long", "Value is too long.")
        val relRaw = req.relation ?: existing?.relation
        val relation = if (relRaw.isNullOrBlank()) { issues += error("dependant.relation", "relation.required", "Relationship is required."); "other" } else {
            val r = Relation.normalise(relRaw)
            if (r == null) issues += warning("dependant.relation", "relation.unrecognised", "Relationship is not one of the standard values.")
            r?.code ?: TextNormalizer.lookupKey(relRaw).ifEmpty { Relation.OTHER.code }.take(40)
        }
        val today = Biz.todayJava(clock)
        val capturedOn = req.capturedOn ?: existing?.capturedOn ?: today
        if (capturedOn > today) issues += error("dependant.captured_on", "date.future", "Date is in the future.")
        val dob = req.dob ?: existingDob
        if (dob != null && (dob > today || dob.year < 1900)) issues += error("dependant.dob", "dob.invalid", "Date of birth is not plausible.")
        var age = req.age ?: existing?.age
        if (age != null && age !in 0..AgeRules.MAX_PLAUSIBLE_AGE) { issues += error("dependant.age", "age.implausible", "Age is not plausible."); age = null }
        if (age == null && dob != null && dob <= capturedOn) age = Period.between(dob, capturedOn).years
        if (age == null && dob == null) issues += warning("dependant.age", "age.missing", "Neither age nor date of birth is recorded.")
        val gender = req.gender?.let { g -> Gender.normalise(g)?.code ?: run { issues += error("dependant.gender", "gender.invalid", "Not a recognised gender value."); null } } ?: existing?.gender
        if ((req.schoolClass?.length ?: 0) > 40) issues += error("dependant.school_class", "too_long", "Value is too long.")
        return if (issues.hasErrors()) null else DepInput(name, relation, age, capturedOn, dob, gender, req.isStudent ?: existing?.isStudent, req.schoolClass ?: existing?.schoolClass, req.disability ?: existing?.disability)
    }

    /** [clientId]: the id chosen offline (sync push create); a server UUIDv7 otherwise. */
    fun createDependant(workerId: UUID, req: DependantRequest, clientId: UUID? = null): DependantResponse {
        val actor = WorkerWrites.require()
        val issues = mutableListOf<ValidationIssue>()
        val input = validateDependant(req, null, null, null, issues)
        if (input == null) throw validationFailed(issues)
        val id = clientId ?: UUID.fromString(org.bocw.shared.id.Uuid7.generate())
        tx.runAsCurrent {
            requireWorker(workerId)
            insertDependant(actor, id, workerId, input, RecordSource.of(actor, creating = true))
            events.eligibilityRecompute(workerId, "dependant.created")
        }
        audit.record("dependant.create", "dependant", id, detail = mapOf("worker_id" to workerId.toString()))
        return DependantResponse(readDependant(actor, workerId, id), issues.filter { it.severity == Severity.WARNING }.map { IssueDto.of(it) })
    }

    private fun insertDependant(actor: AuthenticatedPrincipal, id: UUID, workerId: UUID, d: DepInput, source: String) {
        val rc = columns.forRow("dependant", id, workerId)
        named.update(
            """INSERT INTO dependant (id, worker_id, full_name_enc, relation, age_at_capture, captured_on, dob_enc, gender, is_student, school_class, disability, created_by, record_source)
               VALUES (:id, :w, :name, :rel, :age, :cap, :dob, :gender, :student, :class, :dis, :by, :src)""",
            MapSqlParameterSource().addValue("id", id).addValue("w", workerId).addValue("name", rc.enc("full_name_enc", d.name)).addValue("rel", d.relation)
                .addValue("age", d.age).addValue("cap", java.sql.Date.valueOf(d.capturedOn)).addValue("dob", rc.enc("dob_enc", d.dob?.toString()))
                .addValue("gender", d.gender).addValue("student", d.isStudent).addValue("class", d.schoolClass).addValue("dis", d.disability).addValue("by", actor.subject).addValue("src", source),
        )
    }

    /** From the Form XXVII mapper, inside the worker-creation transaction. */
    fun insertDependantDraft(actor: AuthenticatedPrincipal, workerId: UUID, d: DependantDraft, source: String) {
        insertDependant(
            actor, UUID.fromString(d.id), workerId,
            DepInput(d.fullName, d.relation, d.ageAtCapture, d.capturedOn.toJava(), d.dob?.toJava(), d.gender?.code, d.isStudent, d.schoolClass, d.disability),
            source,
        )
    }

    private fun readDependant(actor: AuthenticatedPrincipal, workerId: UUID, id: UUID): DependantView {
        val level = PiiAccess.level(actor, null)
        return tx.runAsCurrent {
            named.query("$depSelect WHERE id = :id AND worker_id = :w AND deleted_at IS NULL", mapOf("id" to id, "w" to workerId)) { rs, _ -> depRow(rs) }
                .firstOrNull()?.let { dependantView(it, level) } ?: throw NotFoundException("Dependant not found", "dependant_not_found")
        }
    }

    fun patchDependant(workerId: UUID, id: UUID, req: DependantRequest): DependantResponse {
        val actor = WorkerWrites.require()
        val version = req.version ?: throw PiiAccess.validation("version", "version.required")
        val issues = mutableListOf<ValidationIssue>()
        tx.runAsCurrent {
            val row = named.query("$depSelect WHERE id = :id AND worker_id = :w AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id, "w" to workerId)) { rs, _ -> depRow(rs) }.firstOrNull()
                ?: throw NotFoundException("Dependant not found", "dependant_not_found")
            if (row.version != version) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to row.version))
            val rc = columns.forRow("dependant", id, workerId)
            val input = validateDependant(req, row, rc.dec("full_name_enc", row.nameEnc), rc.dec("dob_enc", row.dobEnc)?.let { java.time.LocalDate.parse(it) }, issues)
                ?: throw validationFailed(issues)
            named.update(
                """UPDATE dependant SET full_name_enc = :name, relation = :rel, age_at_capture = :age, captured_on = :cap, dob_enc = :dob, gender = :gender,
                          is_student = :student, school_class = :class, disability = :dis, record_source = :src, version = version + 1 WHERE id = :id""",
                MapSqlParameterSource().addValue("id", id).addValue("name", rc.enc("full_name_enc", input.name)).addValue("rel", input.relation).addValue("age", input.age)
                    .addValue("cap", java.sql.Date.valueOf(input.capturedOn)).addValue("dob", rc.enc("dob_enc", input.dob?.toString())).addValue("gender", input.gender)
                    .addValue("student", input.isStudent).addValue("class", input.schoolClass).addValue("dis", input.disability)
                    .addValue("src", RecordSource.of(actor, creating = false)),
            )
            events.eligibilityRecompute(workerId, "dependant.updated")
        }
        audit.record("dependant.update", "dependant", id, detail = mapOf("worker_id" to workerId.toString()))
        return DependantResponse(readDependant(actor, workerId, id), issues.filter { it.severity == Severity.WARNING }.map { IssueDto.of(it) })
    }

    fun deleteDependant(workerId: UUID, id: UUID, reason: String?) {
        WorkerWrites.require()
        val why = PiiAccess.requireReason(reason)
        tx.runAsCurrent {
            val n = named.update(
                "UPDATE dependant SET deleted_at = now(), deleted_reason = :r, version = version + 1 WHERE id = :id AND worker_id = :w AND deleted_at IS NULL",
                mapOf("r" to why, "id" to id, "w" to workerId),
            )
            if (n == 0) throw NotFoundException("Dependant not found", "dependant_not_found")
            // a nominee that pointed at this dependant keeps its own copy of the data; only the link goes
            named.update("UPDATE nominee SET dependant_id = NULL, version = version + 1 WHERE dependant_id = :id AND deleted_at IS NULL", mapOf("id" to id))
            events.eligibilityRecompute(workerId, "dependant.deleted")
        }
        audit.record("dependant.delete", "dependant", id, why, mapOf("worker_id" to workerId.toString()))
    }

    // ================================================================== nominees

    private class NomRow(val id: UUID, val workerId: UUID, val dependantId: UUID?, val nameEnc: ByteArray, val fatherEnc: ByteArray?, val age: Int?, val relation: String,
                         val phoneEnc: ByteArray?, val share: BigDecimal, val isMinor: Boolean, val guardianEnc: ByteArray?, val bankEnc: ByteArray?, val ifsc: String?, val version: Int)

    private val nomSelect = """SELECT id, worker_id, dependant_id, full_name_enc, father_or_husband_enc, age, relation, phone_enc, share_percent, is_minor, guardian_name_enc,
        bank_account_enc, ifsc, version FROM nominee"""

    private fun nomRow(rs: ResultSet) = NomRow(
        rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getObject(3, UUID::class.java), rs.getBytes(4), rs.getBytes(5),
        rs.getInt(6).takeUnless { rs.wasNull() }, rs.getString(7), rs.getBytes(8), rs.getBigDecimal(9), rs.getBoolean(10), rs.getBytes(11), rs.getBytes(12), rs.getString(13), rs.getInt(14),
    )

    private fun nomineeView(r: NomRow, level: PiiLevel): NomineeView {
        val rc = columns.forRow("nominee", r.id, r.workerId)
        val full = level == PiiLevel.FULL
        val name = rc.dec("full_name_enc", r.nameEnc)!!
        val phone = rc.dec("phone_enc", r.phoneEnc)
        val guardian = rc.dec("guardian_name_enc", r.guardianEnc)
        return NomineeView(
            r.id, r.workerId, r.dependantId, if (full) name else Masking.name(name), if (full) rc.dec("father_or_husband_enc", r.fatherEnc) else null, r.age, r.relation,
            phone?.let { if (full) it else Masking.phone(it) }, r.share, r.isMinor, guardian?.let { if (full) it else Masking.name(it) },
            rc.dec("bank_account_enc", r.bankEnc)?.let { Masking.tail(it) }, r.ifsc, r.version, !full,
        )
    }

    fun listNominees(workerId: UUID, level: PiiLevel): List<NomineeView> =
        named.query("$nomSelect WHERE worker_id = :w AND deleted_at IS NULL ORDER BY created_at, id", mapOf("w" to workerId)) { rs, _ -> nomRow(rs) }.map { nomineeView(it, level) }

    fun listNominees(workerId: UUID, reason: String?): NomineesResponse {
        val actor = CurrentActor.require()
        val level = PiiAccess.level(actor, reason)
        val (out, version) = tx.runAsCurrent { requireWorker(workerId); listNominees(workerId, level) to nomineeSetVersion(workerId) }
        audit.record("nominee.list", "worker", workerId, reason?.trim()?.takeIf { it.isNotEmpty() }, mapOf("pii" to level.name.lowercase(), "count" to out.size.toString()))
        return NomineesResponse(out, emptyList(), version)
    }

    /**
     * Version of the nominee SET of a worker: the sum of `version` over ALL their nominee rows, soft-deleted ones included.
     * Every change (insert = +1 or more, patch/delete = +1) strictly increases it, so a stale replace-all can never match by accident.
     * Inside a transaction.
     */
    fun nomineeSetVersion(workerId: UUID): Int =
        named.queryForObject("SELECT coalesce(sum(version), 0)::int FROM nominee WHERE worker_id = :w", mapOf("w" to workerId), Int::class.java)!!

    fun nomineeSetVersionFor(workerId: UUID): Int = tx.runAsCurrent { nomineeSetVersion(workerId) }

    private class NomInput(val dependantId: UUID?, val name: String, val father: String?, val age: Int?, val relation: String, val phone: String?, val share: Percent2?,
                           val isMinor: Boolean, val guardian: String?, val bank: String?, val ifsc: String?)

    /** Field rules for one nominee (guardian for minors, formats). [prefix] is the field path, e.g. `nominee` or `nominees[1]`. */
    private fun validateNominee(req: NomineeRequest, prefix: String, issues: MutableList<ValidationIssue>): NomInput {
        val name = req.fullName?.let(TextNormalizer::collapseWhitespace).orEmpty()
        if (name.isEmpty()) issues += error("$prefix.full_name", "name.required", "Nominee name is required.")
        if (name.length > 200) issues += error("$prefix.full_name", "too_long", "Value is too long.")
        if (req.age != null && req.age !in 0..AgeRules.MAX_PLAUSIBLE_AGE) issues += error("$prefix.age", "age.implausible", "Age is not plausible.")
        val age = req.age?.takeIf { it in 0..AgeRules.MAX_PLAUSIBLE_AGE }
        val relRaw = req.relation
        val relation = if (relRaw.isNullOrBlank()) { issues += error("$prefix.relation", "relation.required", "Nominee relationship is required."); "other" } else {
            val r = Relation.normalise(relRaw)
            if (r == null) issues += warning("$prefix.relation", "relation.unrecognised", "Relationship is not one of the standard values.")
            r?.code ?: TextNormalizer.lookupKey(relRaw).ifEmpty { Relation.OTHER.code }.take(40)
        }
        val phone = req.phone?.takeIf { it.isNotBlank() }?.let { p -> Phone.validate(p, "$prefix.phone").also { issues += it.issues }.value?.e164 }
        val ifsc = req.ifsc?.takeIf { it.isNotBlank() }?.let { Ifsc.validate(it, "$prefix.ifsc").also { r -> issues += r.issues }.value }
        val share = req.sharePercent?.let { s ->
            Percent2.parse(s.stripTrailingZeros().toPlainString()).also { if (it == null) issues += error("$prefix.share_percent", "nominee.share_range", "Share must be above 0 and at most 100, with at most 2 decimals.") }
        }
        val isMinor = req.isMinor == true || NomineeRules.isMinor(age)
        issues += NomineeRules.validateGuardian(age, isMinor, req.guardianName, prefix)
        val bank = req.bankAccount?.filterNot { it == ' ' || it == '-' }?.takeIf { it.isNotEmpty() }
        return NomInput(req.dependantId, name, req.fatherOrHusband?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() }, age, relation, phone, share, isMinor,
            req.guardianName?.let(TextNormalizer::collapseWhitespace)?.takeIf { it.isNotEmpty() }, bank, ifsc)
    }

    /** Relations of the worker's live dependants, for the "nominee should be the spouse" warning. Inside a transaction. */
    private fun dependantRelations(workerId: UUID): List<Relation?> =
        named.query("SELECT relation FROM dependant WHERE worker_id = :w AND deleted_at IS NULL", mapOf("w" to workerId)) { rs, _ -> Relation.normalise(rs.getString(1)) }

    private fun checkDependantLinks(workerId: UUID, inputs: List<NomInput>, prefixes: List<String>, issues: MutableList<ValidationIssue>) {
        inputs.forEachIndexed { i, n ->
            val dep = n.dependantId ?: return@forEachIndexed
            val ok = named.queryForObject("SELECT count(*) FROM dependant WHERE id = :d AND worker_id = :w AND deleted_at IS NULL", mapOf("d" to dep, "w" to workerId), Int::class.java)!! > 0
            if (!ok) issues += error("${prefixes[i]}.dependant_id", "dependant.not_found", "Dependant not found for this worker.")
        }
    }

    private fun spouseWarnings(workerId: UUID, inputs: List<NomInput>, prefixes: List<String>): List<ValidationIssue> {
        val deps = dependantRelations(workerId)
        return inputs.flatMapIndexed { i, n -> NomineeRules.spouseRule(deps, Relation.normalise(n.relation), "${prefixes[i]}.relation") }
    }

    private fun insertNominee(actor: AuthenticatedPrincipal, id: UUID, workerId: UUID, n: NomInput, share: Percent2, source: String) {
        val rc = columns.forRow("nominee", id, workerId)
        named.update(
            """INSERT INTO nominee (id, worker_id, dependant_id, full_name_enc, father_or_husband_enc, age, relation, phone_enc, share_percent, is_minor, guardian_name_enc,
                      bank_account_enc, ifsc, created_by, record_source)
               VALUES (:id, :w, :dep, :name, :father, :age, :rel, :phone, :share, :minor, :guardian, :bank, :ifsc, :by, :src)""",
            MapSqlParameterSource().addValue("id", id).addValue("w", workerId).addValue("dep", n.dependantId).addValue("name", rc.enc("full_name_enc", n.name))
                .addValue("father", rc.enc("father_or_husband_enc", n.father)).addValue("age", n.age).addValue("rel", n.relation).addValue("phone", rc.enc("phone_enc", n.phone))
                .addValue("share", BigDecimal(share.toString())).addValue("minor", n.isMinor).addValue("guardian", rc.enc("guardian_name_enc", n.guardian))
                .addValue("bank", rc.enc("bank_account_enc", n.bank)).addValue("ifsc", n.ifsc).addValue("by", actor.subject).addValue("src", source),
        )
    }

    /** From the Form XXVII mapper, inside the worker-creation transaction. */
    fun insertNomineeDraft(actor: AuthenticatedPrincipal, workerId: UUID, d: NomineeDraft, source: String) {
        insertNominee(
            actor, UUID.fromString(d.id), workerId,
            NomInput(d.dependantId?.let(UUID::fromString), d.fullName, d.fatherOrHusband, d.age, d.relation, d.phone, d.sharePercent, d.isMinor, d.guardianName, d.bankAccount, d.ifsc),
            d.sharePercent, source,
        )
    }

    /** Evaluates a complete nominee list: field rules, shares summing to exactly 100, spouse warning. Used by PUT and validate. */
    private fun evaluateList(workerId: UUID, req: NomineesReplaceRequest): Triple<List<NomInput>, List<ValidationIssue>, List<String>> {
        val issues = mutableListOf<ValidationIssue>()
        val prefixes = req.nominees.indices.map { "nominees[$it]" }
        val inputs = req.nominees.mapIndexed { i, r -> validateNominee(r, prefixes[i], issues) }
        // a single nominee without an explicit share holds everything (the paper form has one nominee)
        val effective = inputs.map { n -> n.share ?: if (inputs.size == 1) Percent2.FULL else null }
        inputs.forEachIndexed { i, n -> if (effective[i] == null) issues += error("${prefixes[i]}.share_percent", "share_percent.required", "A share is required when there are several nominees.") }
        if (effective.none { it == null }) issues += NomineeRules.validateShares(effective.filterNotNull(), "nominees")
        else if (inputs.isEmpty()) issues += NomineeRules.validateShares(emptyList(), "nominees")
        checkDependantLinks(workerId, inputs, prefixes, issues)
        issues += spouseWarnings(workerId, inputs, prefixes)
        return Triple(inputs.mapIndexed { i, n -> NomInput(n.dependantId, n.name, n.father, n.age, n.relation, n.phone, effective[i], n.isMinor, n.guardian, n.bank, n.ifsc) }, issues, prefixes)
    }

    fun validateNominees(workerId: UUID, req: NomineesReplaceRequest): NomineeValidationResponse {
        WorkerWrites.require(allowWorker = true)
        val issues = tx.runAsCurrent { requireWorker(workerId); evaluateList(workerId, req).second }
        return NomineeValidationResponse(!issues.hasErrors(), issues.filter { it.severity == Severity.ERROR }.map { IssueDto.of(it) }, issues.filter { it.severity == Severity.WARNING }.map { IssueDto.of(it) })
    }

    /** Replace-all: the commit point where shares must sum to 100. The old nominees are soft deleted (reason `replaced`) in the same transaction. */
    fun replaceNominees(workerId: UUID, req: NomineesReplaceRequest): NomineesResponse {
        val actor = WorkerWrites.require(allowWorker = true)
        val level = PiiAccess.level(actor, null)
        val version = req.version ?: throw PiiAccess.validation("version", "version.required")
        val (views, warnings) = tx.runAsCurrent {
            requireWorker(workerId)
            nomineesStay(workerId)
            val current = nomineeSetVersion(workerId)
            if (current != version) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to current))
            val (inputs, issues, _) = evaluateList(workerId, req)
            if (issues.hasErrors()) throw validationFailed(issues)
            named.update("UPDATE nominee SET deleted_at = now(), deleted_reason = 'replaced', version = version + 1 WHERE worker_id = :w AND deleted_at IS NULL", mapOf("w" to workerId))
            val source = RecordSource.of(actor, creating = false)
            inputs.forEach { insertNominee(actor, UUID.fromString(org.bocw.shared.id.Uuid7.generate()), workerId, it, it.share!!, source) }
            events.eligibilityRecompute(workerId, "nominee.replaced")
            listNominees(workerId, level) to issues.filter { it.severity == Severity.WARNING }.map { IssueDto.of(it) }
        }
        audit.record("nominee.replace", "worker", workerId, detail = mapOf("count" to views.size.toString()))
        return NomineesResponse(views, warnings, nomineeSetVersionFor(workerId))
    }

    /** [clientId]: the id chosen offline (sync push create); a server UUIDv7 otherwise. */
    fun createNominee(workerId: UUID, req: NomineeRequest, clientId: UUID? = null): NomineeResponse {
        val actor = WorkerWrites.require(allowWorker = true)
        val id = clientId ?: UUID.fromString(org.bocw.shared.id.Uuid7.generate())
        val warnings = tx.runAsCurrent {
            requireWorker(workerId)
            nomineesStay(workerId)
            val issues = mutableListOf<ValidationIssue>()
            val n = validateNominee(req, "nominee", issues)
            val existing = sumOfShares(workerId, null)
            val share = n.share ?: if (existing == 0) Percent2.FULL else { issues += error("nominee.share_percent", "share_percent.required", "A share is required when other nominees exist."); null }
            checkDependantLinks(workerId, listOf(n), listOf("nominee"), issues)
            if (share != null && existing + share.hundredths > Percent2.FULL.hundredths) issues += error("nominee.share_percent", "nominee.shares_sum", "Nominee shares cannot add up to more than 100.")
            if (issues.hasErrors()) throw validationFailed(issues)
            issues += spouseWarnings(workerId, listOf(n), listOf("nominee"))
            insertNominee(actor, id, workerId, n, share!!, RecordSource.of(actor, creating = true))
            events.eligibilityRecompute(workerId, "nominee.created")
            issues.filter { it.severity == Severity.WARNING }.map { IssueDto.of(it) }
        }
        audit.record("nominee.create", "nominee", id, detail = mapOf("worker_id" to workerId.toString()))
        val level = PiiAccess.level(actor, null)
        return NomineeResponse(tx.runAsCurrent { readNominee(workerId, id, level) }, warnings)
    }

    private fun readNominee(workerId: UUID, id: UUID, level: PiiLevel): NomineeView =
        named.query("$nomSelect WHERE id = :id AND worker_id = :w AND deleted_at IS NULL", mapOf("id" to id, "w" to workerId)) { rs, _ -> nomRow(rs) }
            .firstOrNull()?.let { nomineeView(it, level) } ?: throw NotFoundException("Nominee not found", "nominee_not_found")

    /** Sum of live nominee shares in hundredths, optionally leaving one nominee out. */
    private fun sumOfShares(workerId: UUID, except: UUID?): Int = named.queryForObject(
        "SELECT coalesce(sum(round(share_percent * 100)), 0)::int FROM nominee WHERE worker_id = :w AND deleted_at IS NULL AND (CAST(:x AS uuid) IS NULL OR id <> :x)",
        mapOf("w" to workerId, "x" to except), Int::class.java,
    )!!

    fun patchNominee(workerId: UUID, id: UUID, req: NomineeRequest): NomineeResponse {
        val actor = WorkerWrites.require(allowWorker = true)
        val version = req.version ?: throw PiiAccess.validation("version", "version.required")
        val warnings = tx.runAsCurrent {
            nomineesStay(workerId)
            val row = named.query("$nomSelect WHERE id = :id AND worker_id = :w AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id, "w" to workerId)) { rs, _ -> nomRow(rs) }.firstOrNull()
                ?: throw NotFoundException("Nominee not found", "nominee_not_found")
            if (row.version != version) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to row.version))
            val rc = columns.forRow("nominee", id, workerId)
            // absent fields keep their stored value
            val merged = NomineeRequest(
                dependantId = req.dependantId ?: row.dependantId, fullName = req.fullName ?: rc.dec("full_name_enc", row.nameEnc), fatherOrHusband = req.fatherOrHusband ?: rc.dec("father_or_husband_enc", row.fatherEnc),
                age = req.age ?: row.age, relation = req.relation ?: row.relation, phone = req.phone ?: rc.dec("phone_enc", row.phoneEnc),
                sharePercent = req.sharePercent ?: row.share, isMinor = req.isMinor ?: row.isMinor, guardianName = req.guardianName ?: rc.dec("guardian_name_enc", row.guardianEnc),
                bankAccount = req.bankAccount ?: rc.dec("bank_account_enc", row.bankEnc), ifsc = req.ifsc ?: row.ifsc,
            )
            val issues = mutableListOf<ValidationIssue>()
            val n = validateNominee(merged, "nominee", issues)
            checkDependantLinks(workerId, listOf(n), listOf("nominee"), issues)
            if (n.share != null && sumOfShares(workerId, id) + n.share.hundredths > Percent2.FULL.hundredths) issues += error("nominee.share_percent", "nominee.shares_sum", "Nominee shares cannot add up to more than 100.")
            if (issues.hasErrors()) throw validationFailed(issues)
            issues += spouseWarnings(workerId, listOf(n), listOf("nominee"))
            named.update(
                """UPDATE nominee SET dependant_id = :dep, full_name_enc = :name, father_or_husband_enc = :father, age = :age, relation = :rel, phone_enc = :phone,
                          share_percent = :share, is_minor = :minor, guardian_name_enc = :guardian, bank_account_enc = :bank, ifsc = :ifsc, record_source = :src,
                          version = version + 1 WHERE id = :id""",
                MapSqlParameterSource().addValue("id", id).addValue("dep", n.dependantId).addValue("name", rc.enc("full_name_enc", n.name))
                    .addValue("father", rc.enc("father_or_husband_enc", n.father)).addValue("age", n.age).addValue("rel", n.relation).addValue("phone", rc.enc("phone_enc", n.phone))
                    .addValue("share", BigDecimal(n.share!!.toString())).addValue("minor", n.isMinor).addValue("guardian", rc.enc("guardian_name_enc", n.guardian))
                    .addValue("bank", rc.enc("bank_account_enc", n.bank)).addValue("ifsc", n.ifsc).addValue("src", RecordSource.of(actor, creating = false)),
            )
            events.eligibilityRecompute(workerId, "nominee.updated")
            issues.filter { it.severity == Severity.WARNING }.map { IssueDto.of(it) }
        }
        audit.record("nominee.update", "nominee", id, detail = mapOf("worker_id" to workerId.toString()))
        val level = PiiAccess.level(actor, null)
        return NomineeResponse(tx.runAsCurrent { readNominee(workerId, id, level) }, warnings)
    }

    fun deleteNominee(workerId: UUID, id: UUID, reason: String?) {
        WorkerWrites.require(allowWorker = true)
        val why = PiiAccess.requireReason(reason)
        tx.runAsCurrent {
            nomineesStay(workerId)
            val n = named.update(
                "UPDATE nominee SET deleted_at = now(), deleted_reason = :r, version = version + 1 WHERE id = :id AND worker_id = :w AND deleted_at IS NULL",
                mapOf("r" to why, "id" to id, "w" to workerId),
            )
            if (n == 0) throw NotFoundException("Nominee not found", "nominee_not_found")
            events.eligibilityRecompute(workerId, "nominee.deleted")
        }
        audit.record("nominee.delete", "nominee", id, why, mapOf("worker_id" to workerId.toString()))
    }

    /** Commit gate (enrollment submit): when the worker has nominees their shares must sum to exactly 100. Inside a transaction. */
    fun assertSharesCommit(workerId: UUID) {
        val total = sumOfShares(workerId, null)
        if (total != 0 && total != Percent2.FULL.hundredths) throw validationFailed(NomineeRules.validateShares(listOf(Percent2(total)), "nominees"))
    }
}
