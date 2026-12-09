package org.bocw.platform.ontology

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import io.swagger.v3.oas.annotations.media.Schema
import org.bocw.platform.common.RlsTransactions
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

data class CatalogConcept(
    val iri: String,
    @field:Schema(description = "concept | concept_scheme | data_property") val kind: String,
    @field:Schema(description = "Stored value of a SKOS concept (e.g. `mason`), null otherwise") val code: String?,
    @field:JsonProperty("scheme_iri") @field:Schema(description = "SKOS concept scheme of a concept; domain class of a property") val schemeIri: String?,
    @field:Schema(description = "Labels by language (en, te, hi)") val labels: Map<String, String>,
    @field:Schema(description = "Synonyms (skos:altLabel) by language: transliterations as `en`, Telugu script as `te`") val synonyms: Map<String, List<String>>,
    @field:JsonProperty("bound_to") @field:Schema(description = "Analytics `view.column`s this concept (or its scheme) is bound to; only relations the caller may query") val boundTo: List<String>,
)

/**
 * The concept side of the semantic catalog (`GET /v1/admin/analytics/catalog` `concepts[]`): what an NL->SQL generator grounds on instead
 * of raw column names. Read from the `ontology` schema loaded by [OntologyLoader] (falls back to the in-memory model before the first load).
 * Only reference data: no personal data, no RLS.
 */
@Component
class OntologyCatalog(private val named: NamedParameterJdbcTemplate, private val tx: RlsTransactions, private val ontology: OntologyService, private val mapper: ObjectMapper) {
    private val mapType = object : TypeReference<Map<String, String>>() {}
    private val listMapType = object : TypeReference<Map<String, List<String>>>() {}

    private class Row(val iri: String, val kind: String, val code: String?, val parent: String?, val labels: String, val synonyms: String)

    fun versionIri(): String = ontology.model.versionIri

    /** Concepts and concept schemes, plus data properties bound to an analytics column; [visibleRelations] filters `bound_to`. */
    fun concepts(visibleRelations: Set<String>): List<CatalogConcept> {
        val (rows, bindings) = tx.runAsCurrent {
            named.query(
                """SELECT iri, kind, code, parent_iri, labels::text, synonyms::text FROM ontology.term
                    WHERE kind IN ('concept', 'concept_scheme', 'data_property') ORDER BY kind, iri""", emptyMap<String, Any>(),
            ) { rs, _ -> Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)) } to
                named.query("SELECT iri, target FROM ontology.binding WHERE relation = 'view_column' ORDER BY target", emptyMap<String, Any>()) { rs, _ -> rs.getString(1) to rs.getString(2) }
                    .groupBy({ it.first }, { it.second })
        }
        if (rows.isEmpty()) return fromModel(visibleRelations)
        fun visible(targets: List<String>?) = targets.orEmpty().filter { it.substringBefore('.') in visibleRelations }
        return rows.mapNotNull { r ->
            val bound = (visible(bindings[r.iri]) + if (r.kind == "concept") visible(bindings[r.parent]) else emptyList()).distinct().sorted()
            if (r.kind == "data_property" && bound.isEmpty()) return@mapNotNull null
            CatalogConcept(r.iri, r.kind, r.code, r.parent, mapper.readValue(r.labels, mapType), mapper.readValue(r.synonyms, listMapType), bound)
        }
    }

    private fun fromModel(visibleRelations: Set<String>): List<CatalogConcept> {
        val m = ontology.model
        val byIri = m.bindings.filter { it.relation == "view_column" && it.target.substringBefore('.') in visibleRelations }.groupBy({ it.iri }, { it.target })
        return m.terms.values.filter { it.kind == TermKind.CONCEPT || it.kind == TermKind.CONCEPT_SCHEME || it.kind == TermKind.DATA_PROPERTY }
            .mapNotNull { t ->
                val bound = (byIri[t.iri].orEmpty() + if (t.kind == TermKind.CONCEPT) byIri[t.parentIri].orEmpty() else emptyList()).distinct().sorted()
                if (t.kind == TermKind.DATA_PROPERTY && bound.isEmpty()) null
                else CatalogConcept(t.iri, t.kind.wire, t.code, t.parentIri, t.labels, t.synonyms, bound)
            }.sortedWith(compareBy({ it.kind }, { it.iri }))
    }
}
