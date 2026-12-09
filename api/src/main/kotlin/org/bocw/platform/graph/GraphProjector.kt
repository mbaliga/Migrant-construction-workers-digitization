package org.bocw.platform.graph

import java.sql.Date
import java.sql.ResultSet
import java.util.UUID
import com.fasterxml.jackson.databind.ObjectMapper
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.enrollment.Biz
import org.bocw.platform.ontology.OntologyModel
import org.bocw.shared.id.Uuid7
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

data class ProjectionResult(val changeRows: Int, val workers: Int, val more: Boolean)

/**
 * Projects the relational tables into `graph.node` / `graph.edge`.
 *
 *  - Input: `change_log` read by a (txid, cursor) position like the sync feed (only txids below the snapshot xmin, so rows of transactions
 *    still in flight are never skipped). Every row names a worker (directly or through its dependant / nominee / enrollment / consent /
 *    claim); the worker's whole subgraph is then REBUILT FROM CURRENT DB STATE, never from the log payload (idempotent, order-insensitive).
 *  - Output: only ids, codes, enums and dates ([PROJECTED_COLUMNS], each bound in the ontology to a public / pseudonymous property; a test
 *    enforces it). Names, phones, addresses and encrypted columns never enter the graph.
 *  - Ownership: the worker's own nodes and edges carry `worker_id` and are deleted with it (erasure, soft delete). Shared reference nodes
 *    (scheme, region, site, field tech, device, shift) are upserted.
 *  - Runs as `system` (all regions); readers get region RLS.
 */
@Component
class GraphProjector(private val named: NamedParameterJdbcTemplate, private val tx: RlsTransactions, private val mapper: ObjectMapper) {
    companion object {
        const val NS = OntologyModel.NS
        const val IN_REGION = NS + "inRegion"
        const val WORKS_AT = NS + "worksAt"
        const val HAS_DEPENDANT = NS + "hasDependant"
        const val HAS_NOMINEE = NS + "hasNominee"
        const val NOMINEE_IS_DEPENDANT = NS + "nomineeIsDependant"
        const val HAS_ENROLLMENT = NS + "hasEnrollment"
        const val EVIDENCES = NS + "evidences"
        const val CAPTURED_BY = NS + "capturedBy"
        const val CAPTURED_ON = NS + "capturedOn"
        const val DURING_SHIFT = NS + "duringShift"
        const val AT_SITE = NS + "atSite"
        const val SITE_IN = NS + "siteIn"
        const val REGION_PART_OF = NS + "regionPartOf"
        const val ASSIGNED_TO = NS + "assignedTo"
        const val DEVICE_OF = NS + "deviceOf"
        const val ELIGIBLE_FOR = NS + "eligibleFor"
        const val HAS_CLAIM = NS + "hasClaim"
        const val CLAIMS = NS + "claims"
        const val GAVE_CONSENT = NS + "gaveConsent"

        /**
         * Allow-list of what the graph may hold: node kind (or `edge:<predicate local name>`) -> prop name -> the "table.column" it comes from.
         * Every column must be bound in docs/ontology/bocw.ttl to a property with privacy public or pseudonymous (GraphOntologyTest).
         */
        val PROJECTED_COLUMNS: Map<String, Map<String, String>> = mapOf(
            "worker" to mapOf("status" to "worker.status", "trade" to "worker.trade", "is_migrant" to "worker.is_migrant", "preferred_language" to "worker.preferred_language"),
            "dependant" to mapOf("relation" to "dependant.relation", "is_student" to "dependant.is_student"),
            "nominee" to mapOf("relation" to "nominee.relation", "share_percent" to "nominee.share_percent", "is_minor" to "nominee.is_minor"),
            "enrollment" to mapOf(
                "status" to "enrollment.status", "membership_term" to "enrollment.membership_term", "enrolled_on" to "enrollment.enrolled_on",
                "valid_until" to "enrollment.valid_until", "board" to "enrollment.board",
            ),
            "claim" to mapOf("status" to "claim.status", "claimant_type" to "claim.claimant_type", "filed_on" to "claim.filed_on"),
            "consent" to mapOf("purpose" to "consent.purpose", "given_on" to "consent.given_at", "withdrawn" to "consent.withdrawn_at"),
            "capture_bundle" to mapOf("review_status" to "capture_bundle.review_status", "processing_status" to "capture_bundle.processing_status", "captured_on" to "capture_bundle.captured_at"),
            "scheme" to mapOf("code" to "scheme.code", "benefit_type" to "scheme.benefit_type"),
            "region" to mapOf("state" to "region.state", "district" to "region.district"),
            "site" to mapOf("site_type" to "site.site_type"),
            "field_tech" to mapOf("employee_code" to "field_tech.employee_code"),
            "device" to mapOf("revoked" to "device.revoked_at"),
            "shift" to mapOf("check_in_on" to "shift.check_in_at"),
            "edge:eligibleFor" to mapOf("state" to "eligibility.state", "unlocks_on" to "eligibility.unlocks_on", "reason_code" to "eligibility.reason_code"),
            "edge:hasNominee" to mapOf("share_percent" to "nominee.share_percent"),
        )

        /** change_log entities that hang off a worker (table name = entity, all have worker_id). */
        private val CHILD_ENTITIES = setOf("dependant", "nominee", "enrollment", "consent", "claim")
    }

    private fun ResultSet.uuid(i: Int): UUID? = getObject(i, UUID::class.java)
    private fun ResultSet.dateStr(i: Int): String? = getDate(i)?.toLocalDate()?.toString()
    private fun ResultSet.bool(i: Int): Boolean? = getBoolean(i).takeUnless { wasNull() }

    // ================================================================== change_log consumer

    /** Projects up to [batch] change_log rows past the cursor (one transaction; the cursor row lock serialises concurrent runs). */
    fun projectPending(batch: Int): ProjectionResult = tx.run(RlsContext.system()) {
        val (txid, seq) = named.query("SELECT txid::text, seq FROM graph.projection_cursor WHERE name = 'change_log' FOR UPDATE", emptyMap<String, Any>()) { rs, _ ->
            rs.getString(1) to rs.getLong(2)
        }.first()
        class Row(val txid: String, val cursor: Long, val entity: String, val id: UUID)
        val rows = named.query(
            """SELECT c.txid::text, c.cursor, c.entity, c.entity_id FROM change_log c
                WHERE c.txid < pg_snapshot_xmin(pg_current_snapshot()) AND (c.txid, c.cursor) > (CAST(:tx AS xid8), :seq)
                ORDER BY c.txid, c.cursor LIMIT :n""",
            MapSqlParameterSource().addValue("tx", txid).addValue("seq", seq).addValue("n", batch),
        ) { rs, _ -> Row(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getObject(4, UUID::class.java)) }
        if (rows.isEmpty()) return@run ProjectionResult(0, 0, false)
        val workers = LinkedHashSet<UUID>()
        rows.filter { it.entity == "worker" }.forEach { workers += it.id }
        rows.filter { it.entity in CHILD_ENTITIES }.groupBy { it.entity }.forEach { (entity, rs) ->
            // entity comes from the allow-list above, never from input
            workers += named.query("SELECT DISTINCT worker_id FROM $entity WHERE id IN (:ids) AND worker_id IS NOT NULL", mapOf("ids" to rs.map { it.id }.distinct())) { r, _ -> r.getObject(1, UUID::class.java) }
        }
        workers.forEach { projectWorkerInTx(it) }
        val last = rows.last()
        named.update(
            "UPDATE graph.projection_cursor SET txid = CAST(:tx AS xid8), seq = :seq, updated_at = now() WHERE name = 'change_log'",
            MapSqlParameterSource().addValue("tx", last.txid).addValue("seq", last.cursor),
        )
        ProjectionResult(rows.size, workers.size, rows.size == batch)
    }

    /** Rebuilds one worker's subgraph now (admin repair, tests). */
    fun projectWorker(workerId: UUID) = tx.run(RlsContext.system()) { projectWorkerInTx(workerId) }

    /** Hard-deletes the worker's nodes and edges. Inside a transaction whose RLS context sees the worker's region (system / super_admin on erase). */
    fun deleteWorkerInTx(workerId: UUID): Int {
        val p = mapOf("w" to workerId)
        val edges = named.update("DELETE FROM graph.edge WHERE worker_id = :w OR src = :w OR dst = :w", p)
        return edges + named.update("DELETE FROM graph.node WHERE worker_id = :w OR id = :w", p)
    }

    // ================================================================== projection of one worker

    private class W(val region: UUID?, val site: UUID?, val props: Map<String, Any?>, val version: Int, val deleted: Boolean)

    private fun projectWorkerInTx(workerId: UUID) {
        named.jdbcTemplate.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(?, 0))) l", Int::class.java, "graph:$workerId")
        val p = mapOf("w" to workerId)
        val w = named.query(
            "SELECT region_id, current_site_id, status, trade, is_migrant, preferred_language, version, deleted_at IS NOT NULL FROM worker WHERE id = :w", p,
        ) { rs, _ ->
            W(rs.uuid(1), rs.uuid(2), mapOf("status" to rs.getString(3), "trade" to rs.getString(4), "is_migrant" to rs.bool(5), "preferred_language" to rs.getString(6)), rs.getInt(7), rs.getBoolean(8))
        }.firstOrNull()
        deleteWorkerInTx(workerId)
        if (w == null || w.deleted) return
        val region = w.region

        // ---- reference nodes first (edges need both ends)
        region?.let { upsertRegion(it) }
        w.site?.let { upsertSite(it) }

        node(workerId, "worker", region, workerId, w.props, w.version)
        region?.let { edge(workerId, it, IN_REGION, region, workerId) }
        w.site?.let { edge(workerId, it, WORKS_AT, region, workerId) }

        named.query("SELECT id, relation, is_student, version FROM dependant WHERE worker_id = :w AND deleted_at IS NULL", p) { rs, _ ->
            Triple(rs.uuid(1)!!, mapOf("relation" to rs.getString(2), "is_student" to rs.bool(3)), rs.getInt(4))
        }.forEach { (id, props, v) -> node(id, "dependant", region, workerId, props, v); edge(workerId, id, HAS_DEPENDANT, region, workerId) }

        named.query("SELECT id, relation, share_percent, is_minor, dependant_id, version FROM nominee WHERE worker_id = :w AND deleted_at IS NULL", p) { rs, _ ->
            listOf(rs.uuid(1)!!, mapOf("relation" to rs.getString(2), "share_percent" to rs.getBigDecimal(3), "is_minor" to rs.bool(4)), rs.uuid(5), rs.getInt(6))
        }.forEach { r ->
            val id = r[0] as UUID
            @Suppress("UNCHECKED_CAST") val props = r[1] as Map<String, Any?>
            node(id, "nominee", region, workerId, props, r[3] as Int)
            edge(workerId, id, HAS_NOMINEE, region, workerId, mapOf("share_percent" to props["share_percent"]))
            (r[2] as UUID?)?.let { d -> edge(id, d, NOMINEE_IS_DEPENDANT, region, workerId) }
        }

        // capture bundles before enrollments (enrollment evidence edges point at them)
        named.query(
            "SELECT id, review_status, processing_status, captured_at, tech_id, device_id, shift_id, version FROM capture_bundle WHERE worker_id = :w AND deleted_at IS NULL", p,
        ) { rs, _ ->
            val captured = rs.getTimestamp(4)?.toInstant()?.atZone(Biz.IST)?.toLocalDate()?.toString()
            listOf(rs.uuid(1)!!, mapOf("review_status" to rs.getString(2), "processing_status" to rs.getString(3), "captured_on" to captured), rs.uuid(5), rs.uuid(6), rs.uuid(7), rs.getInt(8))
        }.forEach { r ->
            val id = r[0] as UUID
            @Suppress("UNCHECKED_CAST") node(id, "capture_bundle", region, workerId, r[1] as Map<String, Any?>, r[5] as Int)
            edge(id, workerId, EVIDENCES, region, workerId)
            (r[2] as UUID?)?.let { t -> upsertTech(t); edge(id, t, CAPTURED_BY, region, workerId) }
            (r[3] as UUID?)?.let { d -> upsertDevice(d); edge(id, d, CAPTURED_ON, region, workerId) }
            (r[4] as UUID?)?.let { s -> upsertShift(s); edge(id, s, DURING_SHIFT, region, workerId) }
        }

        named.query(
            "SELECT id, status, membership_term, enrolled_on, valid_until, board, capture_bundle_id, version FROM enrollment WHERE worker_id = :w AND deleted_at IS NULL", p,
        ) { rs, _ ->
            listOf(
                rs.uuid(1)!!, mapOf("status" to rs.getString(2), "membership_term" to rs.getString(3), "enrolled_on" to rs.dateStr(4), "valid_until" to rs.dateStr(5), "board" to rs.getString(6)),
                rs.getDate(4), rs.getDate(5), rs.uuid(7), rs.getInt(8),
            )
        }.forEach { r ->
            val id = r[0] as UUID
            @Suppress("UNCHECKED_CAST") node(id, "enrollment", region, workerId, r[1] as Map<String, Any?>, r[5] as Int)
            edge(workerId, id, HAS_ENROLLMENT, region, workerId, validFrom = r[2] as Date?, validTo = r[3] as Date?)
            (r[4] as UUID?)?.let { b -> edge(b, id, EVIDENCES, region, workerId) }
        }

        named.query("SELECT id, purpose, given_at, withdrawn_at IS NOT NULL, version FROM consent WHERE worker_id = :w AND deleted_at IS NULL", p) { rs, _ ->
            Triple(rs.uuid(1)!!, mapOf("purpose" to rs.getString(2), "given_on" to rs.getTimestamp(3)?.toInstant()?.atZone(Biz.IST)?.toLocalDate()?.toString(), "withdrawn" to rs.getBoolean(4)), rs.getInt(5))
        }.forEach { (id, props, v) -> node(id, "consent", region, workerId, props, v); edge(workerId, id, GAVE_CONSENT, region, workerId) }

        named.query("SELECT id, status, claimant_type, filed_on, scheme_id, version FROM claim WHERE worker_id = :w AND deleted_at IS NULL", p) { rs, _ ->
            listOf(rs.uuid(1)!!, mapOf("status" to rs.getString(2), "claimant_type" to rs.getString(3), "filed_on" to rs.dateStr(4)), rs.uuid(5), rs.getInt(6))
        }.forEach { r ->
            val id = r[0] as UUID
            @Suppress("UNCHECKED_CAST") node(id, "claim", region, workerId, r[1] as Map<String, Any?>, r[3] as Int)
            edge(workerId, id, HAS_CLAIM, region, workerId)
            (r[2] as UUID?)?.let { s -> upsertScheme(s); edge(id, s, CLAIMS, region, workerId) }
        }

        named.query("SELECT scheme_id, state, unlocks_on, reason_code FROM eligibility WHERE worker_id = :w", p) { rs, _ ->
            Triple(rs.uuid(1)!!, mapOf("state" to rs.getString(2), "unlocks_on" to rs.dateStr(3), "reason_code" to rs.getString(4)), rs.getDate(3))
        }.forEach { (scheme, props, unlocks) -> upsertScheme(scheme); edge(workerId, scheme, ELIGIBLE_FOR, region, workerId, props, validFrom = unlocks) }
    }

    // ================================================================== reference nodes

    private fun upsertRegion(id: UUID, depth: Int = 0) {
        val r = named.query("SELECT state, district, parent_id, version FROM region WHERE id = :id", mapOf("id" to id)) { rs, _ ->
            listOf(mapOf("state" to rs.getString(1), "district" to rs.getString(2)), rs.uuid(3), rs.getInt(4))
        }.firstOrNull() ?: return
        @Suppress("UNCHECKED_CAST") node(id, "region", id, null, r[0] as Map<String, Any?>, r[2] as Int)
        val parent = r[1] as UUID?
        if (parent != null && parent != id && depth < 5) { upsertRegion(parent, depth + 1); edge(id, parent, REGION_PART_OF, id, null) }
    }

    private fun upsertSite(id: UUID) {
        val r = named.query("SELECT site_type, region_id, version FROM site WHERE id = :id", mapOf("id" to id)) { rs, _ -> Triple(rs.getString(1), rs.uuid(2), rs.getInt(3)) }.firstOrNull() ?: return
        r.second?.let { upsertRegion(it) }
        node(id, "site", r.second, null, mapOf("site_type" to r.first), r.third)
        r.second?.let { edge(id, it, SITE_IN, r.second, null) }
    }

    private fun upsertScheme(id: UUID) {
        named.query("SELECT code, benefit_type, version FROM scheme WHERE id = :id", mapOf("id" to id)) { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getInt(3)) }
            .firstOrNull()?.let { node(id, "scheme", null, null, mapOf("code" to it.first, "benefit_type" to it.second), it.third) }
    }

    private fun upsertTech(id: UUID) {
        val r = named.query("SELECT employee_code, assigned_region_id, version FROM field_tech WHERE id = :id", mapOf("id" to id)) { rs, _ -> Triple(rs.getString(1), rs.uuid(2), rs.getInt(3)) }
            .firstOrNull() ?: return
        r.second?.let { upsertRegion(it) }
        node(id, "field_tech", r.second, null, mapOf("employee_code" to r.first), r.third)
        r.second?.let { edge(id, it, ASSIGNED_TO, r.second, null) }
    }

    private fun upsertDevice(id: UUID) {
        val r = named.query(
            "SELECT d.tech_id, d.revoked_at IS NOT NULL, d.version, t.assigned_region_id FROM device d LEFT JOIN field_tech t ON t.id = d.tech_id WHERE d.id = :id", mapOf("id" to id),
        ) { rs, _ -> listOf(rs.uuid(1), rs.getBoolean(2), rs.getInt(3), rs.uuid(4)) }.firstOrNull() ?: return
        val tech = r[0] as UUID?
        tech?.let { upsertTech(it) }
        node(id, "device", r[3] as UUID?, null, mapOf("revoked" to r[1]), r[2] as Int)
        tech?.let { edge(id, it, DEVICE_OF, r[3] as UUID?, null) }
    }

    private fun upsertShift(id: UUID) {
        val r = named.query("SELECT site_id, region_id, check_in_at, version FROM shift WHERE id = :id", mapOf("id" to id)) { rs, _ ->
            listOf(rs.uuid(1), rs.uuid(2), rs.getTimestamp(3)?.toInstant()?.atZone(Biz.IST)?.toLocalDate()?.toString(), rs.getInt(4))
        }.firstOrNull() ?: return
        val site = r[0] as UUID?
        site?.let { upsertSite(it) }
        node(id, "shift", r[1] as UUID?, null, mapOf("check_in_on" to r[2]), r[3] as Int)
        site?.let { edge(id, it, AT_SITE, r[1] as UUID?, null) }
    }

    // ================================================================== writes

    private fun node(id: UUID, kind: String, region: UUID?, owner: UUID?, props: Map<String, Any?>, version: Int) {
        val allowed = PROJECTED_COLUMNS.getValue(kind).keys
        check(props.keys.all { it in allowed }) { "graph prop outside the allow-list for $kind" }
        named.update(
            """INSERT INTO graph.node (id, kind, region_id, worker_id, props, version, created_at, updated_at)
               VALUES (:id, :kind, :region, :owner, CAST(:props AS jsonb), :v, now(), now())
               ON CONFLICT (id) DO UPDATE SET kind = EXCLUDED.kind, region_id = EXCLUDED.region_id, worker_id = EXCLUDED.worker_id, props = EXCLUDED.props,
                   version = EXCLUDED.version, updated_at = now()
               WHERE (graph.node.kind, graph.node.region_id, graph.node.worker_id, graph.node.props, graph.node.version)
                     IS DISTINCT FROM (EXCLUDED.kind, EXCLUDED.region_id, EXCLUDED.worker_id, EXCLUDED.props, EXCLUDED.version)""",
            MapSqlParameterSource().addValue("id", id).addValue("kind", kind).addValue("region", region).addValue("owner", owner)
                .addValue("props", mapper.writeValueAsString(props.filterValues { it != null }.mapValues { it.value.toString() }.toSortedMap())).addValue("v", version),
        )
    }

    /** Inserts (or refreshes) an edge when both ends exist (a dangling reference, e.g. to a deleted dependant, is skipped). */
    private fun edge(src: UUID, dst: UUID, predicate: String, region: UUID?, owner: UUID?, props: Map<String, Any?> = emptyMap(), validFrom: Date? = null, validTo: Date? = null) {
        if (props.isNotEmpty()) {
            val allowed = PROJECTED_COLUMNS["edge:" + predicate.removePrefix(NS)]?.keys.orEmpty()
            check(props.keys.all { it in allowed }) { "graph edge prop outside the allow-list" }
        }
        named.update(
            """INSERT INTO graph.edge (id, src, dst, predicate, region_id, worker_id, valid_from, valid_to, props, created_at, updated_at)
               SELECT :id, :src, :dst, :pred, :region, :owner, :from, :to, CAST(:props AS jsonb), now(), now()
                WHERE EXISTS (SELECT 1 FROM graph.node WHERE id = :src) AND EXISTS (SELECT 1 FROM graph.node WHERE id = :dst)
               ON CONFLICT (src, predicate, dst) DO UPDATE SET region_id = EXCLUDED.region_id, worker_id = EXCLUDED.worker_id, valid_from = EXCLUDED.valid_from,
                   valid_to = EXCLUDED.valid_to, props = EXCLUDED.props, updated_at = now()
               WHERE (graph.edge.region_id, graph.edge.worker_id, graph.edge.valid_from, graph.edge.valid_to, graph.edge.props)
                     IS DISTINCT FROM (EXCLUDED.region_id, EXCLUDED.worker_id, EXCLUDED.valid_from, EXCLUDED.valid_to, EXCLUDED.props)""",
            MapSqlParameterSource().addValue("id", UUID.fromString(Uuid7.generate())).addValue("src", src).addValue("dst", dst).addValue("pred", predicate)
                .addValue("region", region).addValue("owner", owner).addValue("from", validFrom).addValue("to", validTo)
                .addValue("props", mapper.writeValueAsString(props.filterValues { it != null }.mapValues { it.value.toString() }.toSortedMap())),
        )
    }
}
