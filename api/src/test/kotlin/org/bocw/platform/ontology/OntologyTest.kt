package org.bocw.platform.ontology

import java.io.File
import org.bocw.platform.graph.GraphProjector
import org.bocw.shared.enums.ClaimStatus
import org.bocw.shared.enums.EnrollmentStatus
import org.bocw.shared.enums.Relation
import org.bocw.shared.enums.Trade
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The ontology file itself: parses, has the required classes, privacy on every data property, en/te/hi labels on every concept. */
class OntologyTest {
    private val service = OntologyService()
    private val m = service.model

    @Test
    fun `the TTL parses with a version IRI and the classpath copy equals docs ontology bocw ttl`() {
        assertEquals("https://ontology.bocw.example/bocw/1.0.0", m.versionIri)
        assertEquals(64, m.checksum.length)
        val docs = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "docs/ontology/bocw.ttl") }.firstOrNull { it.isFile }
        assertNotNull(docs, "docs/ontology/bocw.ttl not found above the working directory")
        assertArrayEquals(docs!!.readBytes(), service.bytes(), "processResources copies docs/ontology/bocw.ttl to the classpath")
    }

    @Test
    fun `required classes exist with labels in en te and hi`() {
        val required = listOf(
            "Worker", "Dependant", "Nominee", "Enrollment", "Scheme", "SchemeRule", "Claim", "ClaimFollowup", "Site", "Region", "FieldTech", "Device",
            "Shift", "CaptureBundle", "DocumentScan", "VoiceNote", "FieldValue", "Consent", "EligibilityState",
        )
        required.forEach { name ->
            val t = m.local(name)
            assertNotNull(t, name); assertEquals(TermKind.CLASS, t!!.kind, name)
            assertEquals(setOf("en", "te", "hi"), t.labels.keys, name)
        }
        assertEquals(m.iriOf("Region"), m.local("District")!!.parentIri)
    }

    @Test
    fun `every data property has a privacy class and a column, restricted ones are social category and aadhaar`() {
        val props = m.terms.values.filter { it.kind == TermKind.DATA_PROPERTY }
        assertTrue(props.size > 80)
        props.forEach { p ->
            assertNotNull(p.privacy, p.localName)
            assertTrue(m.bindings.any { it.iri == p.iri && it.relation == "column" }, "${p.localName} is bound to a column")
            assertNotNull(p.labels["en"], p.localName)
        }
        assertEquals(setOf("socialCategory", "aadhaarRef", "aadhaarLast4"), props.filter { it.privacy == Privacy.RESTRICTED }.map { it.localName }.toSet())
        // every object property has a domain and a column
        m.terms.values.filter { it.kind == TermKind.OBJECT_PROPERTY }.forEach { p ->
            assertNotNull(p.parentIri, p.localName)
            assertTrue(m.bindings.any { it.iri == p.iri && it.relation == "column" }, p.localName)
        }
    }

    @Test
    fun `SKOS schemes mirror the shared-model codes with en te hi labels and synonyms`() {
        fun codes(scheme: String) = m.conceptsOf(scheme).mapNotNull { it.code }.toSet()
        assertEquals(Trade.entries.map { it.code }.toSet(), codes("TradeScheme"))
        assertEquals(Relation.entries.map { it.code }.toSet(), codes("RelationScheme"))
        assertEquals(ClaimStatus.entries.map { it.code }.toSet(), codes("ClaimStatusScheme"))
        assertEquals(EnrollmentStatus.entries.map { it.code }.toSet(), codes("EnrollmentStatusScheme"))
        assertEquals(setOf("cash", "insurance", "in-kind"), codes("BenefitTypeScheme")) // scheme.benefit_type CHECK (V3)
        assertEquals(setOf("active", "unlocks_on", "not_eligible", "claimed"), codes("EligibilityStateScheme"))
        m.terms.values.filter { it.kind == TermKind.CONCEPT || it.kind == TermKind.CONCEPT_SCHEME }.forEach { c ->
            assertEquals(setOf("en", "te", "hi"), c.labels.keys, c.localName)
        }
        // synonyms seeded from the shared-model lists resolve back to the concept's code
        m.conceptsOf("TradeScheme").forEach { c -> c.synonyms["en"].orEmpty().filter { it != "other" }.forEach { s -> assertEquals(c.code, Trade.normalise(s)?.code, "$s -> ${c.code}") } }
        m.conceptsOf("RelationScheme").forEach { c -> c.synonyms.values.flatten().forEach { s -> Relation.normalise(s)?.let { assertEquals(c.code, it.code, s) } } }
        assertTrue(m.concept("TradeScheme", "mason")!!.synonyms["te"].orEmpty().contains("తాపీ"))
    }

    @Test
    fun `every engine reason code and explanation step has a concept, engine codes are bound to voice phrases`() {
        val engineCodes = listOf(
            "active", "active_unlocked", "unlock_wait", "unlock_member", "unlock_age", "pending_approval", "no_registration", "lapsed", "deceased",
            "age_exceeded", "age_unknown", "no_nominee", "details_missing", "card_date_missing", "no_dependant", "paused", "condition_not_met", "no_rule", "claimed",
        )
        engineCodes.forEach { code ->
            val c = m.concept("ReasonCodeScheme", code)
            assertNotNull(c, code)
            assertTrue(m.bindings.contains(OntologyBinding(c!!.iri, "tts_phrase", "reason.$code")), code)
        }
        listOf("rule_in_force", "registration_approved", "registration_valid", "subject_found", "condition_met", "age_within_limit", "waiting_complete",
            "membership_complete", "claims_within_limit", "registration_not_required", "withheld").forEach { assertNotNull(m.concept("ReasonCodeScheme", it), it) }
        listOf("rule_in_force", "registration", "registration_valid", "subject", "condition", "condition_gender", "condition_relation", "condition_is_student",
            "condition_school_class", "condition_disability", "age_limit", "waiting_period", "membership_years", "claim_limit", "outcome").forEach { assertNotNull(m.concept("ExplanationStepScheme", it), it) }
    }

    @Test
    fun `every column the graph projects is bound to a public or pseudonymous property`() {
        GraphProjector.PROJECTED_COLUMNS.forEach { (kind, props) ->
            props.forEach { (name, column) ->
                val p = m.propertyForColumn(column)
                assertNotNull(p, "$kind.$name -> $column is not bound in the ontology")
                assertTrue(p!!.privacy!!.graphSafe, "$kind.$name -> $column is ${p.privacy}: may not enter the graph")
            }
        }
    }

    @Test
    fun `parser rejects a data property without privacy and broken turtle`() {
        val bad = """
            @prefix bocw: <https://ontology.bocw.example/bocw#> . @prefix owl: <http://www.w3.org/2002/07/owl#> .
            <https://ontology.bocw.example/bocw> a owl:Ontology ; owl:versionIRI <https://ontology.bocw.example/bocw/0> .
            bocw:x a owl:DatatypeProperty ; bocw:column "worker.x" .
        """.trimIndent()
        assertThrows<OntologyParseException> { OntologyParser.parse(bad.toByteArray()) }
        assertThrows<OntologyParseException> { OntologyParser.parse("this is not turtle".toByteArray()) }
    }
}
