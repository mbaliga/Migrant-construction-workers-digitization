package org.bocw.platform.ontology

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.vocabulary.OWL
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.model.vocabulary.SKOS
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.Rio

/** Privacy classes of `bocw:privacy`, least to most sensitive. Only public / pseudonymous values may enter the semantic graph. */
enum class Privacy(val wire: String) {
    PUBLIC("public"), PSEUDONYMOUS("pseudonymous"), PII("pii"), RESTRICTED("restricted");

    val graphSafe: Boolean get() = this == PUBLIC || this == PSEUDONYMOUS

    companion object {
        fun fromWire(v: String?): Privacy? = entries.firstOrNull { it.wire == v }
    }
}

enum class TermKind(val wire: String) {
    CLASS("class"), OBJECT_PROPERTY("object_property"), DATA_PROPERTY("data_property"), ANNOTATION_PROPERTY("annotation_property"),
    CONCEPT("concept"), CONCEPT_SCHEME("concept_scheme"), ONTOLOGY("ontology"),
}

data class OntologyTerm(
    val iri: String,
    val kind: TermKind,
    val localName: String,
    /** SKOS `bocw:code`: the value stored in the database (e.g. `mason`). */
    val code: String?,
    /** Language tag to label (rdfs:label / skos:prefLabel). */
    val labels: Map<String, String>,
    /** Language tag to skos:altLabel values. */
    val synonyms: Map<String, List<String>>,
    val privacy: Privacy?,
    /** rdfs:subClassOf (class), rdfs:domain (property) or skos:inScheme (concept). */
    val parentIri: String?,
    val rangeIri: String?,
) {
    /** First language of [langs] that has a label, then English. */
    fun label(langs: List<String>): String? = (langs + "en").firstNotNullOfOrNull { labels[it] }
}

/** `table`: "worker"; `column`: "worker.phone_enc"; `view_column`: "enrollments_by_district_month.trade" (analytics); `tts_phrase`: "reason.lapsed". */
data class OntologyBinding(val iri: String, val relation: String, val target: String)

/** The parsed ontology: immutable, safe to share. */
class OntologyModel(val versionIri: String, val checksum: String, val terms: Map<String, OntologyTerm>, val bindings: List<OntologyBinding>) {
    private val byLocal: Map<String, OntologyTerm> = terms.values.associateBy { it.localName }
    private val columnTerms: Map<String, OntologyTerm> = bindings.filter { it.relation == "column" }.mapNotNull { b -> terms[b.iri]?.let { b.target to it } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, ts) -> ts.firstOrNull { it.kind == TermKind.DATA_PROPERTY } ?: ts.first() }

    fun term(iri: String): OntologyTerm? = terms[iri]
    fun local(name: String): OntologyTerm? = byLocal[name]
    fun iriOf(localName: String): String = NS + localName

    /** The data property bound to "table.column", or null. */
    fun propertyForColumn(tableDotColumn: String): OntologyTerm? = columnTerms[tableDotColumn]?.takeIf { it.kind == TermKind.DATA_PROPERTY }

    /** The SKOS concept with `bocw:code` [code] in scheme [schemeLocal] (e.g. `ReasonCodeScheme`, `unlock_wait`). */
    fun concept(schemeLocal: String, code: String): OntologyTerm? =
        terms.values.firstOrNull { it.kind == TermKind.CONCEPT && it.parentIri == NS + schemeLocal && it.code == code }

    fun conceptsOf(schemeLocal: String): List<OntologyTerm> = terms.values.filter { it.kind == TermKind.CONCEPT && it.parentIri == NS + schemeLocal }.sortedBy { it.iri }

    companion object {
        const val NS = "https://ontology.bocw.example/bocw#"
    }
}

class OntologyParseException(message: String) : RuntimeException(message)

/** Parses the Turtle file with RDF4J into an [OntologyModel]; fails on a data property without a valid `bocw:privacy`. */
object OntologyParser {
    private val vf = org.eclipse.rdf4j.model.impl.SimpleValueFactory.getInstance()
    private val PRIVACY = vf.createIRI(OntologyModel.NS, "privacy")
    private val COLUMN = vf.createIRI(OntologyModel.NS, "column")
    private val BOUND_TO = vf.createIRI(OntologyModel.NS, "boundTo")
    private val CODE = vf.createIRI(OntologyModel.NS, "code")
    private val TTS = vf.createIRI(OntologyModel.NS, "ttsPhrase")

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun parse(bytes: ByteArray): OntologyModel {
        val model: Model = try {
            Rio.parse(ByteArrayInputStream(bytes), OntologyModel.NS, RDFFormat.TURTLE)
        } catch (e: Exception) {
            throw OntologyParseException("ontology is not valid Turtle: ${e.javaClass.simpleName}")
        }
        val ontology = model.filter(null, RDF.TYPE, OWL.ONTOLOGY).subjects().firstOrNull()
            ?: throw OntologyParseException("no owl:Ontology declared")
        val versionIri = model.filter(ontology, OWL.VERSIONIRI, null).objects().firstOrNull()?.stringValue()
            ?: throw OntologyParseException("owl:versionIRI missing")

        val kinds = linkedMapOf(
            OWL.CLASS to TermKind.CLASS, OWL.OBJECTPROPERTY to TermKind.OBJECT_PROPERTY, OWL.DATATYPEPROPERTY to TermKind.DATA_PROPERTY,
            OWL.ANNOTATIONPROPERTY to TermKind.ANNOTATION_PROPERTY, SKOS.CONCEPT to TermKind.CONCEPT, SKOS.CONCEPT_SCHEME to TermKind.CONCEPT_SCHEME,
            OWL.ONTOLOGY to TermKind.ONTOLOGY,
        )
        val terms = LinkedHashMap<String, OntologyTerm>()
        val bindings = mutableListOf<OntologyBinding>()
        for ((type, kind) in kinds) {
            for (s in model.filter(null, RDF.TYPE, type).subjects().filterIsInstance<IRI>().sortedBy { it.stringValue() }) {
                val iri = s.stringValue()
                if (iri in terms) throw OntologyParseException("term declared with two kinds: ${s.localName}")
                fun literals(p: IRI): List<Literal> = model.filter(s, p, null).objects().filterIsInstance<Literal>()
                fun first(vararg ps: IRI): String? = ps.firstNotNullOfOrNull { p -> model.filter(s, p, null).objects().firstOrNull { it is Resource }?.stringValue() }
                val labels = (literals(RDFS.LABEL) + literals(SKOS.PREF_LABEL)).mapNotNull { l -> l.language.orElse(null)?.lowercase()?.let { it to l.label } }
                    .groupBy({ it.first }, { it.second }).mapValues { it.value.first() }
                val synonyms = literals(SKOS.ALT_LABEL).mapNotNull { l -> l.language.orElse(null)?.lowercase()?.let { it to l.label } }
                    .groupBy({ it.first }, { it.second }).mapValues { (_, v) -> v.sorted() }
                val privacyRaw = literals(PRIVACY).firstOrNull()?.label
                val privacy = privacyRaw?.let { Privacy.fromWire(it) ?: throw OntologyParseException("invalid bocw:privacy on ${s.localName}") }
                if (kind == TermKind.DATA_PROPERTY && privacy == null) throw OntologyParseException("data property without bocw:privacy: ${s.localName}")
                val parent = when (kind) {
                    TermKind.CLASS -> first(RDFS.SUBCLASSOF)
                    TermKind.OBJECT_PROPERTY, TermKind.DATA_PROPERTY -> first(RDFS.DOMAIN)
                    TermKind.CONCEPT -> first(SKOS.IN_SCHEME, SKOS.BROADER)
                    else -> null
                }
                terms[iri] = OntologyTerm(
                    iri, kind, s.localName, literals(CODE).firstOrNull()?.label, labels, synonyms, privacy, parent,
                    if (kind == TermKind.OBJECT_PROPERTY || kind == TermKind.DATA_PROPERTY) first(RDFS.RANGE) else null,
                )
                literals(COLUMN).map { it.label }.sorted().forEach { bindings += OntologyBinding(iri, if ('.' in it) "column" else "table", it) }
                literals(BOUND_TO).map { it.label }.sorted().forEach { bindings += OntologyBinding(iri, "view_column", it) }
                literals(TTS).map { it.label }.sorted().forEach { bindings += OntologyBinding(iri, "tts_phrase", it) }
            }
        }
        // a column may be bound to at most one data property: otherwise its privacy would be ambiguous
        bindings.filter { it.relation == "column" && terms[it.iri]?.kind == TermKind.DATA_PROPERTY }.groupBy { it.target }
            .filterValues { it.size > 1 }.keys.firstOrNull()?.let { throw OntologyParseException("column bound to several data properties: $it") }
        return OntologyModel(versionIri, sha256(bytes), terms, bindings.distinct())
    }
}
