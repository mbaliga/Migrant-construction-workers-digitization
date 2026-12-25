package org.bocw.platform.enrollment

import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.shared.date.LocalDate
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

/** A worker row with the personal columns still encrypted. `socialCategoryEnc` and `aadhaarRefEnc` are never decrypted by the generic read path. */
class RawWorker(
    val id: UUID, val regionId: UUID, val status: String, val version: Int, val createdAt: Instant, val updatedAt: Instant,
    val fullNameEnc: ByteArray, val phoneEnc: ByteArray?, val aadhaarLast4: String?, val rationCardEnc: ByteArray?,
    val dobEnc: ByteArray?, val ageDeclared: Int?, val birthYear: Int?, val gender: String?, val fatherEnc: ByteArray?,
    val permanentAddressEnc: ByteArray?, val presentAddressEnc: ByteArray?, val presentDistrict: String?, val currentSiteId: UUID?,
    val employerName: String?, val employerAddress: String?, val trade: String?, val workDurationValue: Int?, val workDurationUnit: String?,
    val bankAccountEnc: ByteArray?, val bankName: String?, val bankBranch: String?, val bankVillageTown: String?, val ifsc: String?,
    val hasJanashreeBima: Boolean?, val hasAamAadmiBima: Boolean?, val hasAarogyasri: Boolean?, val isMigrant: Boolean,
    val originVillageTown: String?, val originDistrict: String?, val originState: String?, val migrationNotesEn: String?,
    val preferredLanguage: String?, val photoObjectKey: String?, val socialCategoryEnc: ByteArray?,
)

/** Hand-written SQL for worker, with every `_enc` value encrypted and every `_bidx` value derived here. */
@Repository
class WorkerRepository(private val named: NamedParameterJdbcTemplate, private val columns: EncryptedColumns) {
    private val blind: BlindIndex get() = columns.blind

    companion object {
        private val SELECT = """SELECT id, region_id, status, version, created_at, updated_at, full_name_enc, phone_enc, aadhaar_last4, ration_card_no_enc,
            dob_enc, age_declared, birth_year, gender, father_or_husband_enc, permanent_address_enc, present_address_enc, present_district, current_site_id,
            employer_name, employer_address, trade, work_duration_value, work_duration_unit, bank_account_enc, bank_name, bank_branch, bank_village_town, ifsc,
            has_janashree_bima, has_aam_aadmi_bima, has_aarogyasri, is_migrant, origin_village_town, origin_district, origin_state, migration_notes_en,
            preferred_language, photo_object_key, social_category_enc FROM worker"""

        private fun ResultSet.intOrNull(i: Int): Int? = getInt(i).takeUnless { wasNull() }
        private fun ResultSet.boolOrNull(i: Int): Boolean? = getBoolean(i).takeUnless { wasNull() }

        fun map(rs: ResultSet) = RawWorker(
            rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3), rs.getInt(4),
            rs.getTimestamp(5).toInstant(), rs.getTimestamp(6).toInstant(), rs.getBytes(7), rs.getBytes(8), rs.getString(9)?.trim(), rs.getBytes(10),
            rs.getBytes(11), rs.intOrNull(12), rs.intOrNull(13), rs.getString(14), rs.getBytes(15), rs.getBytes(16), rs.getBytes(17), rs.getString(18),
            rs.getObject(19, UUID::class.java), rs.getString(20), rs.getString(21), rs.getString(22), rs.intOrNull(23), rs.getString(24), rs.getBytes(25),
            rs.getString(26), rs.getString(27), rs.getString(28), rs.getString(29), rs.boolOrNull(30), rs.boolOrNull(31), rs.boolOrNull(32), rs.getBoolean(33),
            rs.getString(34), rs.getString(35), rs.getString(36), rs.getString(37), rs.getString(38), rs.getString(39), rs.getBytes(40),
        )
    }

    /** Live (not soft-deleted) worker visible to the current RLS context. */
    fun find(id: UUID): RawWorker? =
        named.query("$SELECT WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id)) { rs, _ -> map(rs) }.firstOrNull()

    fun findForUpdate(id: UUID): RawWorker? =
        named.query("$SELECT WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ -> map(rs) }.firstOrNull()

    /**
     * Turns normalised wire values (see [WorkerFields]) into column values: encrypts the `_enc` ones under the worker's key
     * (Aadhaar and social category under their own purposes), derives blind indexes, last4 and birth year.
     */
    fun columnsFor(workerId: UUID, values: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val rc = columns.forRow("worker", workerId, workerId)
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in values) when (k) {
            "full_name" -> { out["full_name_enc"] = rc.enc("full_name_enc", v as String); out["name_bidx"] = blind.name(v) }
            "phone" -> { out["phone_enc"] = rc.enc("phone_enc", v as String?); out["phone_bidx"] = blind.phone(v); out["phone_shared"] = false }
            "aadhaar_no" -> {
                out["aadhaar_ref_enc"] = rc.enc("aadhaar_ref_enc", v as String?)
                out["aadhaar_last4"] = (v as String?)?.takeLast(4)
            }
            "ration_card_no" -> { out["ration_card_no_enc"] = rc.enc("ration_card_no_enc", v as String?); out["ration_card_bidx"] = blind.rationCard(v) }
            "voter_id" -> out["voter_id_enc"] = rc.enc("voter_id_enc", v as String?)
            "eshram_uan" -> out["eshram_uan_enc"] = rc.enc("eshram_uan_enc", v as String?)
            "social_category" -> out["social_category_enc"] = rc.enc("social_category_enc", v as String?)
            "dob" -> out["dob_enc"] = rc.enc("dob_enc", (v as LocalDate?)?.toString())
            "father_or_husband" -> out["father_or_husband_enc"] = rc.enc("father_or_husband_enc", v as String?)
            "permanent_address" -> out["permanent_address_enc"] = rc.enc("permanent_address_enc", v as String?)
            "present_address" -> out["present_address_enc"] = rc.enc("present_address_enc", v as String?)
            "bank_account" -> out["bank_account_enc"] = rc.enc("bank_account_enc", v as String?)
            "current_site_id" -> out["current_site_id"] = (v as String?)?.let(UUID::fromString)
            "gender", "trade", "work_duration_unit", "present_district", "employer_name", "employer_address", "bank_name", "bank_branch",
            "bank_village_town", "ifsc", "has_janashree_bima", "has_aam_aadmi_bima", "has_aarogyasri", "is_migrant", "origin_village_town",
            "origin_district", "origin_state", "migration_notes_en", "preferred_language", "photo_object_key", "age_declared", "work_duration_value",
            -> out[k] = v
            "birth_year" -> out["birth_year"] = v
            else -> error("unmapped worker field")
        }
        return out
    }

    fun insert(id: UUID, regionId: UUID, createdBy: UUID?, cols: Map<String, Any?>) {
        val all = LinkedHashMap<String, Any?>()
        all["id"] = id; all["region_id"] = regionId; all["status"] = "draft"; all["created_by"] = createdBy
        all.putAll(cols)
        named.update(
            "INSERT INTO worker (${all.keys.joinToString()}) VALUES (${all.keys.joinToString { ":$it" }})",
            MapSqlParameterSource(all),
        )
    }

    /** Version-checked update; false when no live visible row has that version. */
    fun update(id: UUID, expectedVersion: Int, cols: Map<String, Any?>): Boolean {
        val p = MapSqlParameterSource(cols).addValue("id", id).addValue("v", expectedVersion)
        val sets = (cols.keys.map { "$it = :$it" } + "version = version + 1").joinToString()
        return named.update("UPDATE worker SET $sets WHERE id = :id AND version = :v AND deleted_at IS NULL", p) == 1
    }

    fun currentVersion(id: UUID): Int? =
        named.query("SELECT version FROM worker WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id)) { rs, _ -> rs.getInt(1) }.firstOrNull()

    // ---- dedupe lookups (all subject to the caller's RLS context)

    fun findByPhoneBidx(bidx: ByteArray): UUID? =
        named.query("SELECT id FROM worker WHERE phone_bidx = :b AND deleted_at IS NULL", mapOf("b" to bidx)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()

    fun findByRationBidx(bidx: ByteArray, excluding: UUID? = null): List<UUID> =
        named.query("SELECT id FROM worker WHERE ration_card_bidx = :b AND deleted_at IS NULL AND (CAST(:x AS uuid) IS NULL OR id <> :x) LIMIT 5",
            mapOf("b" to bidx, "x" to excluding)) { rs, _ -> rs.getObject(1, UUID::class.java) }

    class NameCandidate(val id: UUID, val dobEnc: ByteArray?, val birthYear: Int?)

    fun findByNameBidx(bidx: ByteArray, excluding: UUID? = null): List<NameCandidate> =
        named.query("SELECT id, dob_enc, birth_year FROM worker WHERE name_bidx = :b AND deleted_at IS NULL AND (CAST(:x AS uuid) IS NULL OR id <> :x) LIMIT 20",
            mapOf("b" to bidx, "x" to excluding)) { rs, _ -> NameCandidate(rs.getObject(1, UUID::class.java), rs.getBytes(2), rs.getInt(3).takeUnless { rs.wasNull() }) }

    fun regionExists(id: UUID): Boolean =
        named.queryForObject("SELECT count(*) FROM region WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id), Int::class.java)!! > 0

    fun techRegion(techId: UUID): UUID? =
        named.query("SELECT assigned_region_id FROM field_tech WHERE id = :id", mapOf("id" to techId)) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()

    fun siteVisibleInRegion(siteId: UUID, regionId: UUID): Boolean =
        named.queryForObject("SELECT count(*) FROM site WHERE id = :s AND region_id = :r AND deleted_at IS NULL", mapOf("s" to siteId, "r" to regionId), Int::class.java)!! > 0

    // ---- list

    class ListRow(
        val id: UUID, val regionId: UUID, val fullNameEnc: ByteArray, val presentDistrict: String?, val status: String, val trade: String?, val aadhaarLast4: String?,
        val version: Int, val createdAt: Instant, val currentSiteId: UUID?, val recordSource: String, val renewalDueOn: java.time.LocalDate?,
    )

    /** Filters of the worker list; every one optional. Blind-index values are already derived. */
    class ListFilter(
        val status: String? = null, val trade: String? = null, val district: String? = null, val regionId: UUID? = null,
        val phoneBidx: ByteArray? = null, val rationBidx: ByteArray? = null, val nameBidx: ByteArray? = null,
        val siteId: UUID? = null, val enrolledBy: UUID? = null, val renewalDueBefore: java.time.LocalDate? = null,
    )

    /**
     * One page under the caller's RLS. [sort] `created_at` (newest first) or `renewal_due_on` (soonest first; only workers with an approved
     * enrollment). [after] is the keyset position (sort key, id) of the last row of the previous page; [offset] is the legacy alternative.
     */
    fun list(f: ListFilter, sort: String, after: Pair<String, UUID>?, limit: Int, offset: Int): List<ListRow> {
        val where = mutableListOf("w.deleted_at IS NULL")
        val p = MapSqlParameterSource().addValue("limit", limit).addValue("offset", offset)
        fun add(cond: String, name: String, v: Any?) { if (v != null) { where += cond; p.addValue(name, v) } }
        add("w.status = :status", "status", f.status)
        add("w.trade = :trade", "trade", f.trade)
        add("lower(w.present_district) = lower(:district)", "district", f.district)
        add("w.region_id = :region", "region", f.regionId)
        add("w.phone_bidx = :phone", "phone", f.phoneBidx)
        add("w.ration_card_bidx = :ration", "ration", f.rationBidx)
        add("w.name_bidx = :name", "name", f.nameBidx)
        add("w.current_site_id = :site", "site", f.siteId)
        add("(w.created_by = :tech OR EXISTS (SELECT 1 FROM enrollment ex WHERE ex.worker_id = w.id AND ex.created_by = :tech AND ex.deleted_at IS NULL))", "tech", f.enrolledBy)
        add("r.renewal_due_on < :due", "due", f.renewalDueBefore?.let(java.sql.Date::valueOf))
        if (f.renewalDueBefore != null || sort == "renewal_due_on") where += RENEWAL_OPEN      // nobody calls on a family in mourning about a renewal, or twice about one
        val order = if (sort == "renewal_due_on") {
            where += "r.renewal_due_on IS NOT NULL"
            if (after != null) { where += "(r.renewal_due_on, w.id) > (:k_date, :k_id)"; p.addValue("k_date", java.sql.Date.valueOf(after.first)).addValue("k_id", after.second) }
            "r.renewal_due_on ASC, w.id ASC"
        } else {
            if (after != null) { where += "(w.created_at, w.id) < (:k_ts, :k_id)"; p.addValue("k_ts", java.sql.Timestamp.from(Instant.parse(after.first))).addValue("k_id", after.second) }
            "w.created_at DESC, w.id DESC"
        }
        return named.query(
            """SELECT w.id, w.region_id, w.full_name_enc, w.present_district, w.status, w.trade, w.aadhaar_last4, w.version, w.created_at, w.current_site_id,
                      w.record_source, r.renewal_due_on
                 FROM worker w
                 LEFT JOIN LATERAL (SELECT min(e.renewal_due_on) AS renewal_due_on FROM enrollment e
                                     WHERE e.worker_id = w.id AND e.status = 'approved' AND e.deleted_at IS NULL) r ON true
                WHERE ${where.joinToString(" AND ")}
                ORDER BY $order LIMIT :limit OFFSET :offset""", p,
        ) { rs, _ ->
            ListRow(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getBytes(3), rs.getString(4), rs.getString(5), rs.getString(6),
                rs.getString(7)?.trim(), rs.getInt(8), rs.getTimestamp(9).toInstant(), rs.getObject(10, UUID::class.java), rs.getString(11), rs.getDate(12)?.toLocalDate())
        }
    }
}

/** Opaque keyset cursor of the worker list: base64url of `v1|<sort>|<key>|<id>`; a cursor of one sort order is refused by the other. */
object ListCursor {
    fun encode(sort: String, key: String, id: UUID): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("v1|$sort|$key|$id".toByteArray())

    fun decode(raw: String, sort: String): Pair<String, UUID> {
        try {
            val parts = String(java.util.Base64.getUrlDecoder().decode(raw)).split('|')
            if (parts.size == 4 && parts[0] == "v1" && parts[1] == sort) {
                if (sort == "renewal_due_on") java.time.LocalDate.parse(parts[2]) else Instant.parse(parts[2])
                return parts[2] to UUID.fromString(parts[3])
            }
        } catch (e: RuntimeException) { /* falls through */ }
        throw org.bocw.platform.common.BadRequestException("The cursor is not valid for this sort order; start again without `cursor`", "invalid_cursor")
    }
}

/** SQL: this worker (`w`) can still be asked to renew: alive, and no form of theirs is on its way. The same groups get no SMS (NightlyEligibilityJob). */
const val RENEWAL_OPEN = """w.status <> 'deceased' AND NOT EXISTS (SELECT 1 FROM enrollment way WHERE way.worker_id = w.id AND way.deleted_at IS NULL AND way.status IN ('captured', 'submitted'))"""
