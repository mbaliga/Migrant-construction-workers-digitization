package org.bocw.platform.graph

import java.util.UUID
import org.bocw.platform.analytics.AnalyticsTestBase
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.EncryptedColumns
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.platform.jobs.JobRunner
import org.bocw.platform.ontology.OntologyLoader
import org.bocw.platform.ontology.OntologyService
import org.bocw.platform.ontology.Privacy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

/**
 * Ontology bindings against the real schema, the ontology loader, the graph projection (RLS, no PII, erasure), the neighbourhood endpoint,
 * the de-identified graph view, catalog concepts and eligibility explanations. Fake data only.
 */
class GraphOntologyTest : AnalyticsTestBase() {
    @Autowired lateinit var ontology: OntologyService
    @Autowired lateinit var loader: OntologyLoader
    @Autowired lateinit var projector: GraphProjector
    @Autowired lateinit var runner: JobRunner
    @Autowired lateinit var queue: org.bocw.platform.jobs.JobQueue

    private val ns = "https://ontology.bocw.example/bocw#"

    @BeforeEach fun skipBacklog() {
        // start the projection at the end of the shared change_log: other test classes' rows are not this test's concern
        owner.update(
            """UPDATE graph.projection_cursor SET txid = coalesce((SELECT txid FROM change_log ORDER BY txid DESC, cursor DESC LIMIT 1), '0'::xid8),
                      seq = coalesce((SELECT cursor FROM change_log ORDER BY txid DESC, cursor DESC LIMIT 1), 0) WHERE name = 'change_log'""",
        )
    }

    private fun drainProjection() { var guard = 0; while (projector.projectPending(500).more && guard++ < 50) Unit }

    private fun drainJobs() { while (runner.drain() > 0) Unit }

    private class Enrolled(val tech: Tech, val id: UUID, val region: UUID, val district: String, val name: String, val phone: String, val nominee: String)

    /** A worker from a full Form XXVII (spouse + two children, nominee), consents, active, enrollment approved today. */
    private fun enrolled(tech: Tech = newTechIn()): Enrolled {
        val name = uniqueName(); val phone = randomPhone(); val nominee = "Fakenominee" + UUID.randomUUID().toString().take(6)
        val r = postForm(tech, fullForm(name = name, phone = phone, nomineeName = nominee)).expect(201).body()
        val id = workerId(r)
        giveConsents(tech, id); activate(tech, id).expect(200)
        val e = r["enrollment"]
        val v = patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to e["version"].asInt(), "status" to "submitted", "application_no" to "APP-" + UUID.randomUUID().toString().take(8)))
            .expect(200).body()["enrollment"]["version"].asInt()
        patch("/v1/enrollments/${e["id"].asText()}", tech.token, mapOf("version" to v, "status" to "approved", "enrolled_on" to today().toString())).expect(200)
        drainJobs()
        val region = owner.queryForObject("SELECT region_id FROM worker WHERE id = ?", UUID::class.java, id)!!
        val district = owner.queryForObject("SELECT district FROM region WHERE id = ?", String::class.java, region)!!
        return Enrolled(tech, id, region, district, name, phone, nominee)
    }

    private fun workerToken(id: UUID) = jwt.issue(AuthenticatedPrincipal(id, Role.WORKER)).token

    // ================================================================== ontology vs schema

    @Test
    fun `every column of worker, dependant, nominee and enrollment is bound with a privacy class that matches its encryption`() {
        val m = ontology.model
        val cols = owner.queryForList(
            "SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name IN ('worker', 'dependant', 'nominee', 'enrollment') ORDER BY 1, 2",
        ).map { "${it["table_name"]}.${it["column_name"]}" }
        assertTrue(cols.size > 100)
        val unbound = cols.filter { m.propertyForColumn(it) == null }
        assertEquals(emptyList<String>(), unbound, "columns without an ontology data property")
        cols.forEach { c ->
            val privacy = m.propertyForColumn(c)!!.privacy!!
            val column = c.substringAfter('.')
            if (column.endsWith("_enc")) {
                assertTrue(privacy == Privacy.PII || privacy == Privacy.RESTRICTED, "$c is encrypted but tagged $privacy")
                // a column with its own key (and permission) is restricted, the worker-data key is pii or restricted
                if (EncryptedColumns.purposeFor(column) != KeyPurpose.WORKER_DATA) assertEquals(Privacy.RESTRICTED, privacy, c)
            }
            if (column.endsWith("_bidx")) assertTrue(privacy == Privacy.PII || privacy == Privacy.RESTRICTED, "$c is a blind index but tagged $privacy")
            if (column.startsWith("aadhaar") || column.startsWith("social_category")) assertEquals(Privacy.RESTRICTED, privacy, c)
        }
        // no stale bindings: every bound column of an existing table exists
        val tables = owner.queryForList("SELECT DISTINCT table_name FROM information_schema.columns WHERE table_schema = 'public'", String::class.java).toSet()
        val all = owner.queryForList("SELECT table_name || '.' || column_name FROM information_schema.columns WHERE table_schema = 'public'", String::class.java).toSet()
        m.bindings.filter { it.relation == "column" && it.target.substringBefore('.') in tables }.forEach { assertTrue(it.target in all, "stale binding ${it.target}") }
        // every analytics binding points at a real view column
        val views = owner.queryForList("SELECT table_name || '.' || column_name FROM information_schema.columns WHERE table_schema = 'analytics'", String::class.java).toSet()
        m.bindings.filter { it.relation == "view_column" }.forEach { assertTrue(it.target in views, "stale analytics binding ${it.target}") }
    }

    @Test
    fun `the loader writes terms and bindings once per checksum`() {
        loader.load(force = true)
        val m = ontology.model
        assertEquals(m.checksum, owner.queryForObject("SELECT checksum FROM ontology.load_state", String::class.java))
        assertEquals(m.terms.size, owner.queryForObject("SELECT count(*) FROM ontology.term", Int::class.java))
        assertEquals(m.bindings.size, owner.queryForObject("SELECT count(*) FROM ontology.binding", Int::class.java))
        assertEquals("restricted", owner.queryForObject("SELECT privacy FROM ontology.term WHERE iri = ?", String::class.java, ns + "socialCategory"))
        assertEquals("తాపీ మేస్త్రి", owner.queryForObject("SELECT labels->>'te' FROM ontology.term WHERE iri = ?", String::class.java, ns + "Trade_mason"))
        val again = loader.load()
        assertFalse(again.loaded, "same checksum: nothing rewritten")
        assertEquals(m.terms.size, again.terms)
        // the app role may read the loaded terms
        withRls("district_coordinator", listOf(UUID.randomUUID())) { c ->
            c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM ontology.term").use { rs -> rs.next(); assertEquals(m.terms.size, rs.getInt(1)) } }
        }
    }

    // ================================================================== graph projection

    @Test
    fun `projection builds the worker subgraph with ids codes and dates only, region RLS applies and workers see nothing`() {
        val w = enrolled()
        drainProjection()
        val nodes = owner.queryForList("SELECT id, kind, region_id, props::text AS props FROM graph.node WHERE worker_id = ?", w.id)
        val kinds = nodes.groupingBy { it["kind"] as String }.eachCount()
        assertEquals(1, kinds["worker"]); assertEquals(3, kinds["dependant"]); assertEquals(1, kinds["nominee"]); assertEquals(1, kinds["enrollment"])
        assertTrue((kinds["consent"] ?: 0) >= 2)
        nodes.forEach { assertEquals(w.region, it["region_id"]) }
        val workerProps = mapper.readTree(nodes.first { it["kind"] == "worker" }["props"] as String)
        assertEquals("mason", workerProps["trade"].asText()); assertEquals("active", workerProps["status"].asText())
        // only allow-listed props, never personal values
        nodes.forEach { n -> mapper.readTree(n["props"] as String).fieldNames().forEach { f -> assertTrue(f in GraphProjector.PROJECTED_COLUMNS.getValue(n["kind"] as String).keys, "${n["kind"]}.$f") } }
        val dump = owner.queryForList("SELECT props::text FROM graph.node WHERE worker_id = ? UNION ALL SELECT props::text FROM graph.edge WHERE worker_id = ?", String::class.java, w.id, w.id).joinToString()
        listOf(w.name, w.phone, w.nominee, "Fake Spouse One", "Fake Village", "998877665544").forEach { assertFalse(dump.contains(it), "personal value leaked into the graph") }

        val preds = owner.queryForList("SELECT predicate FROM graph.edge WHERE src = ?", String::class.java, w.id).toSet()
        assertTrue(preds.containsAll(listOf(ns + "inRegion", ns + "hasDependant", ns + "hasNominee", ns + "hasEnrollment", ns + "gaveConsent", ns + "eligibleFor")), preds.toString())
        assertEquals(11, owner.queryForObject("SELECT count(*) FROM graph.edge WHERE src = ? AND predicate = ?", Int::class.java, w.id, ns + "eligibleFor"))
        // the nominee is the spouse dependant
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM graph.edge WHERE worker_id = ? AND predicate = ?", Int::class.java, w.id, ns + "nomineeIsDependant"))

        // RLS: own region sees, another region and the worker role see nothing; global scheme nodes are visible to staff
        fun count(role: String, regions: List<UUID>, user: UUID? = null) = withRls(role, regions, user) { c ->
            c.prepareStatement("SELECT (SELECT count(*) FROM graph.node WHERE worker_id = ?) + (SELECT count(*) FROM graph.edge WHERE worker_id = ?)").use { ps ->
                ps.setObject(1, w.id); ps.setObject(2, w.id); ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }
        assertTrue(count("district_coordinator", listOf(w.region)) > 10)
        assertEquals(0, count("district_coordinator", listOf(newRegion())))
        assertEquals(0, count("worker", emptyList(), w.id))
        assertEquals(0, withRls("worker", emptyList(), w.id) { c -> c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM graph.node").use { rs -> rs.next(); rs.getInt(1) } } })
        assertEquals(11, withRls("district_coordinator", listOf(UUID.randomUUID())) { c -> c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM graph.node WHERE kind = 'scheme'").use { rs -> rs.next(); rs.getInt(1) } } })

        // a later change flows through change_log: a soft-deleted dependant leaves the graph
        val dep = owner.queryForObject("SELECT id FROM dependant WHERE worker_id = ? AND relation = 'daughter'", UUID::class.java, w.id)!!
        owner.update("UPDATE dependant SET deleted_at = now(), deleted_reason = 'test', version = version + 1 WHERE id = ?", dep)
        drainProjection()
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM graph.node WHERE id = ?", Int::class.java, dep))
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM graph.node WHERE worker_id = ? AND kind = 'dependant'", Int::class.java, w.id))
    }

    @Test
    fun `graph_projection job drains change_log from its cursor`() {
        val w = enrolled()
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM graph.node WHERE worker_id = ?", Int::class.java, w.id))
        owner.update("DELETE FROM job WHERE kind = 'graph_projection' AND status IN ('queued', 'running')")
        queue.enqueue(org.bocw.platform.jobs.JobKind.GRAPH_PROJECTION, mapOf("source" to "test"), dedupeKey = "graph_projection")
        drainJobs()
        assertTrue(owner.queryForObject("SELECT count(*) FROM graph.node WHERE worker_id = ?", Int::class.java, w.id)!! > 5)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM job WHERE kind = 'graph_projection' AND status IN ('queued', 'running', 'dead')", Int::class.java))
    }

    @Test
    fun `erasure deletes the worker's nodes and edges and a later projection does not bring them back`() {
        val w = enrolled()
        drainProjection()
        assertTrue(owner.queryForObject("SELECT count(*) FROM graph.node WHERE worker_id = ?", Int::class.java, w.id)!! > 5)
        twoChecks(w.id)
        post("/v1/admin/workers/${w.id}/erase", superToken(), mapOf("reason" to "DPDP erasure request (test)")).expect(200)
        fun left() = owner.queryForObject(
            "SELECT (SELECT count(*) FROM graph.node WHERE worker_id = ? OR id = ?) + (SELECT count(*) FROM graph.edge WHERE worker_id = ? OR src = ? OR dst = ?)",
            Int::class.java, w.id, w.id, w.id, w.id, w.id,
        )
        assertEquals(0, left())
        drainJobs(); drainProjection()
        assertEquals(0, left())
    }

    // ================================================================== neighbourhood endpoint

    @Test
    fun `neighbourhood returns ids kinds and predicates in the caller's region only, audited`() {
        val w = enrolled()
        drainProjection()
        val token = adminToken(Role.DISTRICT_COORDINATOR, w.region)
        val before = auditCountFor("graph.neighbourhood", w.id)
        val body = get("/v1/admin/graph/neighbourhood", token, "node" to w.id.toString(), "depth" to "1").expect(200)
        val text = body.text()
        listOf(w.name, w.phone, w.nominee, "Fake Spouse One").forEach { assertFalse(text.contains(it), "personal value in the response") }
        val json = body.body()
        assertEquals(w.id.toString(), json["root"].asText())
        val kinds = json["nodes"].map { it["kind"].asText() }
        assertTrue(kinds.containsAll(listOf("worker", "dependant", "nominee", "enrollment", "scheme", "region")), kinds.toString())
        json["nodes"].forEach { n -> assertEquals(setOf("id", "kind", "depth"), n.fieldNames().asSequence().toSet()) }
        json["edges"].forEach { e -> assertEquals(setOf("src", "dst", "predicate"), e.fieldNames().asSequence().toSet()); assertTrue(e["predicate"].asText().startsWith(ns)) }
        assertEquals(before + 1, auditCountFor("graph.neighbourhood", w.id))

        // depth 2 reaches the other workers eligible for the same schemes in the region (here: none outside it)
        val two = get("/v1/admin/graph/neighbourhood", token, "node" to w.id.toString(), "depth" to "2").expect(200).body()
        assertTrue(two["nodes"].size() >= json["nodes"].size())

        get("/v1/admin/graph/neighbourhood", adminToken(Role.DISTRICT_COORDINATOR, newRegion()), "node" to w.id.toString()).expect(404)
        get("/v1/admin/graph/neighbourhood", token, "node" to UUID.randomUUID().toString()).expect(404)
        get("/v1/admin/graph/neighbourhood", token, "node" to w.id.toString(), "depth" to "3").expect(422)
        get("/v1/admin/graph/neighbourhood", w.tech.token, "node" to w.id.toString()).expect(403)
        get("/v1/admin/graph/neighbourhood", workerToken(w.id), "node" to w.id.toString()).expect(403)
    }

    // ================================================================== analytics + catalog

    @Test
    fun `graph_edges_agg is de-identified, region scoped and small cells are suppressed`() {
        val w = enrolled()
        drainProjection()
        val token = adminToken(Role.DISTRICT_COORDINATOR, w.region)
        val res = ask(token, "SELECT src_kind, src_key, predicate, dst_kind, dst_key, n FROM graph_edges_agg ORDER BY predicate, src_key").expect(200)
        val rows = rows(res)
        val byPred = rows.groupBy { it[2].asText() }
        val trade = byPred["has_workers_in"]!!.single()
        assertEquals(w.district, trade[1].asText()); assertEquals("mason", trade[4].asText()); assertEquals("<10", trade[5].asText())
        assertTrue(byPred["eligible_in"]!!.any { it[1].asText() == "DEATH_NATURAL" && it[4].asText() == w.district })
        assertEquals(setOf(w.district), rows.flatMap { listOf(it[0].asText() to it[1].asText(), it[3].asText() to it[4].asText()) }.filter { it.first == "district" }.map { it.second }.toSet())
        // another district sees none of it
        assertTrue(rows(ask(adminToken(Role.DISTRICT_COORDINATOR, newRegion()), "SELECT src_key, n FROM graph_edges_agg").expect(200)).isEmpty())
        // filtering on the count column is refused like on every other view
        ask(token, "SELECT src_key FROM graph_edges_agg WHERE n > 3").expect(422)
    }

    @Test
    fun `catalog lists ontology concepts with labels, synonyms and bound view columns`() {
        val d = newDistrict()
        val body = get("/v1/admin/analytics/catalog", coordinator(d)).expect(200).body()
        assertEquals("https://ontology.bocw.example/bocw/1.0.0", body["ontology_version"].asText())
        assertTrue(body["relations"].any { it["name"].asText() == "graph_edges_agg" })
        val concepts = body["concepts"].associateBy { it["iri"].asText() }
        val mason = concepts[ns + "Trade_mason"]!!
        assertEquals("mason", mason["code"].asText()); assertEquals("తాపీ మేస్త్రి", mason["labels"]["te"].asText()); assertEquals("राजमिस्त्री", mason["labels"]["hi"].asText())
        assertTrue(mason["synonyms"]["en"].any { it.asText() == "mistri" })
        assertTrue(mason["bound_to"].any { it.asText() == "enrollments_by_district_month.trade" })
        assertEquals(ns + "TradeScheme", mason["scheme_iri"].asText())
        assertNotNull(concepts[ns + "districtName"], "data properties bound to views are listed")
        assertNotNull(concepts[ns + "ReasonCode_unlock_wait"])
        // personal data properties are never listed (none is bound to an analytics view)
        assertTrue(concepts.keys.none { it == ns + "fullName" || it == ns + "socialCategory" })
    }

    // ================================================================== explanations

    @Test
    fun `worker explanation walks the engine checks with SKOS labels in the requested language and no personal data`() {
        val w = enrolled()
        val m = ontology.model
        val res = get("/v1/me/schemes/MARRIAGE_ASSISTANCE/explanation", workerToken(w.id), "lang" to "te").expect(200)
        listOf(w.name, w.phone, w.nominee).forEach { assertFalse(res.text().contains(it)) }
        val b = res.body()
        assertEquals("unlocks_on", b["state"].asText()); assertEquals("unlock_wait", b["reason_code"].asText()); assertEquals("te", b["language"].asText())
        val steps = b["steps"].associateBy { it["step"].asText() }
        assertEquals("met", steps["registration"]!!["value_class"].asText())
        assertEquals("future", steps["waiting_period"]!!["value_class"].asText())
        assertEquals(ns + "waitingDays", steps["waiting_period"]!!["concept_iri"].asText())
        assertEquals("మీ నమోదు తర్వాత వేచి ఉండే సమయం పూర్తయ్యాక ఇది తెరవబడుతుంది.", steps["waiting_period"]!!["reason_label"].asText())
        assertEquals("వేచి ఉండే సమయం", steps["waiting_period"]!!["step_label"].asText())
        assertEquals("outcome", b["steps"].last()["step"].asText()); assertEquals("unlocks_on", b["steps"].last()["value_class"].asText())
        b["steps"].forEach { s ->
            assertNotNull(m.term(s["concept_iri"].asText()), s["concept_iri"].asText())
            assertNotNull(m.concept("ReasonCodeScheme", s["reason_code"].asText()), s["reason_code"].asText())
        }
        // codes are case-insensitive; an unsupported language falls back to English
        assertEquals("hi", get("/v1/me/schemes/death_natural/explanation", workerToken(w.id), "lang" to "hi").expect(200).body()["language"].asText())
        val death = get("/v1/me/schemes/DEATH_NATURAL/explanation", workerToken(w.id), "lang" to "xx").expect(200).body()
        assertEquals("en", death["language"].asText()); assertEquals("active", death["state"].asText())
        assertEquals("Nominee", death["steps"].first { it["step"].asText() == "subject" }["concept_label"].asText())
        get("/v1/me/schemes/NO_SUCH_SCHEME/explanation", workerToken(w.id)).expect(404)
    }

    @Test
    fun `staff explanation is region scoped and audited`() {
        val w = enrolled()
        val before = auditCountFor("worker.scheme.explanation", w.id)
        val b = get("/v1/workers/${w.id}/schemes/EDU_SCHOLARSHIP/explanation", w.tech.token).expect(200).body()
        assertEquals("not_eligible", b["state"].asText()); assertEquals("details_missing", b["reason_code"].asText())
        val subject = b["steps"].first { it["step"].asText() == "subject" }
        assertEquals(ns + "Dependant", subject["concept_iri"].asText()); assertEquals("unknown", subject["value_class"].asText())
        assertEquals(before + 1, auditCountFor("worker.scheme.explanation", w.id))
        get("/v1/workers/${w.id}/schemes/EDU_SCHOLARSHIP/explanation", adminToken(Role.DISTRICT_COORDINATOR, newRegion())).expect(404)
        get("/v1/workers/${w.id}/schemes/EDU_SCHOLARSHIP/explanation", adminToken(Role.DISTRICT_COORDINATOR, w.region)).expect(200)
        get("/v1/workers/${w.id}/schemes/EDU_SCHOLARSHIP/explanation", workerToken(w.id)).expect(403)
    }
}
