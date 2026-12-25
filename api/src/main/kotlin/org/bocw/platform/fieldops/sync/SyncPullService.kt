package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.BadRequestException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.CryptoException
import org.bocw.platform.crypto.EncryptedColumns
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/** Opaque cursor = position in the (txid, change_log.cursor) order. See docs/sync.md. */
data class SyncCursor(val txid: Long, val seq: Long) {
    fun encode(): String = Base64.getUrlEncoder().withoutPadding().encodeToString("v1.$txid.$seq".toByteArray())

    companion object {
        val START = SyncCursor(0, 0)

        fun decode(raw: String?): SyncCursor {
            if (raw.isNullOrBlank()) return START
            try {
                val parts = String(Base64.getUrlDecoder().decode(raw)).split('.')
                if (parts.size == 3 && parts[0] == "v1") return SyncCursor(parts[1].toLong().also { require(it >= 0) }, parts[2].toLong().also { require(it >= 0) })
            } catch (e: IllegalArgumentException) { /* falls through */ }
            throw BadRequestException("The cursor is not valid; start again without `since`", "invalid_cursor")
        }
    }
}

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SyncChange(
    val entity: String, val id: UUID, @field:Schema(allowableValues = ["upsert", "delete"]) val op: String, val version: Int?, val regionId: UUID?,
    @field:Schema(description = "Current state for `upsert`; absent for a tombstone (`delete`)") val data: Map<String, Any?>?,
    val deletedAt: Instant? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SyncPage(
    val changes: List<SyncChange>,
    @field:Schema(description = "Opaque. Send it as `since` for the next page / the next sync. Never interpret or construct it.") val nextCursor: String,
    val hasMore: Boolean,
    @field:Schema(description = "True when no `since` was given: the pages together are a snapshot of everything the caller may see") val initial: Boolean,
    val serverTime: Instant,
)

/**
 * Change feed for field techs. Reads `change_log` (written by triggers in the writing transaction) in `(txid, cursor)` order and
 * serves only rows of transactions older than the snapshot's xmin, i.e. transactions that are certainly finished: a transaction that
 * commits late can therefore never appear BEHIND a cursor the client already holds. Payloads are built from the CURRENT row, so a row
 * changed several times is sent once, at its latest state, and soft deletes are tombstones. Restricted fields are never selected.
 */
@Service
class SyncPullService(
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val columns: EncryptedColumns,
    private val audit: AuditService,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    fun pull(since: String?, limitParam: Int?): SyncPage {
        val actor = CurrentActor.require(Role.FIELD_TECH)
        val limit = (limitParam ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val from = SyncCursor.decode(since)
        val regions = actor.regionIds
        val (changes, next, more) = tx.runAsCurrent { page(from, limit, regions, since.isNullOrBlank()) }
        val pii = changes.count { it.entity in PII_ENTITIES && it.data != null }
        audit.record(
            "sync.pull", "sync", null,
            detail = mapOf("count" to changes.size.toString(), "pii_rows" to pii.toString(), "initial" to (since.isNullOrBlank()).toString(), "regions" to regions.size.toString(), "has_more" to more.toString()),
        )
        return SyncPage(changes, next.encode(), more, since.isNullOrBlank(), clock.instant())
    }

    private class LogRow(val cursor: Long, val txid: Long, val entity: String, val id: UUID, val version: Int?, val regionId: UUID?)

    private fun page(from: SyncCursor, limit: Int, regions: List<UUID>, initial: Boolean): Triple<List<SyncChange>, SyncCursor, Boolean> {
        val params = MapSqlParameterSource().addValue("tx", from.txid.toString()).addValue("seq", from.seq).addValue("lim", limit + 1).addValue("entities", ENTITIES)
        val regionClause = if (regions.isEmpty()) "c.region_id IS NULL" else { params.addValue("regions", regions); "(c.region_id IN (:regions) OR c.region_id IS NULL)" }
        val rows = named.query(
            """SELECT c.cursor, c.txid::text, c.entity, c.entity_id, c.version, c.region_id
                 FROM change_log c
                WHERE c.entity IN (:entities) AND $regionClause
                  AND c.txid < pg_snapshot_xmin(pg_current_snapshot())
                  AND (c.txid, c.cursor) > (CAST(:tx AS xid8), :seq)
                  AND NOT EXISTS (SELECT 1 FROM change_log n WHERE n.entity = c.entity AND n.entity_id = c.entity_id
                                     AND n.txid < pg_snapshot_xmin(pg_current_snapshot()) AND (n.txid, n.cursor) > (c.txid, c.cursor))
                ORDER BY c.txid, c.cursor LIMIT :lim""",
            params,
        ) { rs, _ -> LogRow(rs.getLong(1), rs.getString(2).toLong(), rs.getString(3), rs.getObject(4, UUID::class.java), rs.getInt(5).takeUnless { rs.wasNull() }, rs.getObject(6, UUID::class.java)) }
        val more = rows.size > limit
        val pageRows = rows.take(limit)
        val next = pageRows.lastOrNull()?.let { SyncCursor(it.txid, it.cursor) } ?: from
        val state = pageRows.groupBy { it.entity }.mapValues { (entity, rs) -> payloads(entity, rs.map { it.id }.distinct()) }
        val changes = pageRows.mapNotNull { r ->
            // not visible to the caller (RLS) or gone, for example moved to another district: a phone that has a copy takes it away
            val s = state[r.entity]?.get(r.id) ?: return@mapNotNull if (initial) null else SyncChange(r.entity, r.id, "delete", r.version, r.regionId, null)
            if (s.deletedAt != null || s.erased) SyncChange(r.entity, r.id, "delete", s.version ?: r.version, s.regionId ?: r.regionId, null, s.deletedAt)
            else SyncChange(r.entity, r.id, "upsert", s.version ?: r.version, s.regionId ?: r.regionId, s.data)
        }
        return Triple(changes, next, more)
    }

    private class State(val version: Int?, val regionId: UUID?, val deletedAt: Instant?, val erased: Boolean, val data: Map<String, Any?>?)

    private fun payloads(entity: String, ids: List<UUID>): Map<UUID, State> {
        val spec = SPECS.getValue(entity)
        val rows = named.queryForList("SELECT ${spec.columns} FROM ${spec.from} WHERE ${spec.alias}.id IN (:ids)", mapOf("ids" to ids))
        return rows.associate { row ->
            val id = row["id"] as UUID
            val deleted = (row["deleted_at"] as? java.sql.Timestamp)?.toInstant()
            val version = row["version"] as? Int
            val region = (row["region_id"] as? UUID)
            if (deleted != null) return@associate id to State(version, region, deleted, false, null)
            val data = LinkedHashMap<String, Any?>()
            var erased = false
            val worker = (row["worker_id"] as? UUID) ?: id
            for ((k, v) in row) {
                when {
                    k == "deleted_at" -> {}
                    k.endsWith("_enc") -> {
                        val name = k.removeSuffix("_enc")
                        try { data[name] = columns.forRow(entity, id, worker).dec(k, v as ByteArray?) } catch (e: CryptoException) { erased = true }
                    }
                    k in JSON_COLUMNS -> data[k] = (v as String?)?.let { mapper.readTree(it) }
                    v is java.sql.Date -> data[k] = v.toLocalDate()
                    v is java.sql.Timestamp -> data[k] = v.toInstant()
                    else -> data[k] = v
                }
            }
            id to State(version, region, null, erased, data)
        }
    }

    private class Spec(val from: String, val alias: String, val columns: String)

    companion object {
        const val DEFAULT_LIMIT = 200
        const val MAX_LIMIT = 500
        val ENTITIES = listOf("worker", "dependant", "nominee", "enrollment", "claim", "scheme", "scheme_rule", "site")
        private val PII_ENTITIES = setOf("worker", "dependant", "nominee")
        private val JSON_COLUMNS = setOf("names_i18n", "conditions", "geofence")

        // Column lists are the PII-minimised contract of the tech app. Deliberately absent: social_category, the Aadhaar reference and number,
        // date of birth, addresses, ration card, bank data, father/husband, guardian, nominee phone and bank. `record_source` says who wrote the
        // current state (admin_direct / admin_override = "edited by office"). Sites carry their geofence as a GeoJSON Polygon (WGS84) so the app
        // can show "inside the site" before a check-in; the server still decides with PostGIS.
        private val SPECS = mapOf(
            "worker" to Spec("worker w", "w", """w.id, w.region_id, w.status, w.version, w.deleted_at, w.updated_at, w.full_name_enc, w.phone_enc, w.aadhaar_last4, w.gender, w.birth_year,
                w.age_declared, w.trade, w.present_district, w.current_site_id, w.employer_name, w.is_migrant, w.preferred_language, w.record_source"""),
            "dependant" to Spec("dependant d", "d", "d.id, d.worker_id, d.version, d.deleted_at, d.updated_at, d.full_name_enc, d.relation, d.age_at_capture, d.captured_on, d.gender, d.is_student, d.school_class, d.record_source"),
            "nominee" to Spec("nominee n", "n", "n.id, n.worker_id, n.version, n.deleted_at, n.updated_at, n.full_name_enc, n.dependant_id, n.relation, n.age, n.share_percent, n.is_minor, n.record_source"),
            "enrollment" to Spec("enrollment e", "e", """e.id, e.worker_id, e.version, e.deleted_at, e.updated_at, e.board, e.form_code, e.application_no, e.registration_no, e.acknowledgement_no,
                e.membership_term, e.registration_fee_inr, e.membership_fee_inr, e.fee_paid_on, e.declared_on, e.enrolled_on, e.valid_until, e.renewal_due_on, e.status,
                e.record_source"""),
            "claim" to Spec("claim c JOIN scheme s ON s.id = c.scheme_id", "c", """c.id, c.worker_id, c.version, c.deleted_at, c.updated_at, c.scheme_id, s.code AS scheme_code, c.claimant_type,
                c.claimant_id, c.filed_on, c.status, c.amount_inr, c.board_ref_no, c.last_followup_at"""),
            "scheme" to Spec("scheme s", "s", """s.id, s.version, s.deleted_at, s.updated_at, s.code, s.name_en, s.names_i18n::text AS names_i18n, s.board, s.state, s.benefit_type, s.amount_inr,
                s.amount_verified, s.needs_verification, s.description_en"""),
            "scheme_rule" to Spec("scheme_rule r", "r", """r.id, r.version, r.deleted_at, r.updated_at, r.scheme_id, r.waiting_days, r.min_age, r.max_age, r.applies_to,
                r.conditions::text AS conditions, r.effective_from, r.effective_to"""),
            "site" to Spec("site s", "s", "s.id, s.region_id, s.version, s.deleted_at, s.updated_at, s.name, s.site_type, ST_AsGeoJSON(s.geofence::geometry, 6) AS geofence"),
        )
    }
}
