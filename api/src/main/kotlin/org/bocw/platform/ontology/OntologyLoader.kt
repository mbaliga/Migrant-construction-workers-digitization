package org.bocw.platform.ontology

import com.fasterxml.jackson.databind.ObjectMapper
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/** The ontology shipped with the build (classpath `ontology/bocw.ttl`, copied from docs/ontology by processResources), parsed once. */
@Component
class OntologyService {
    val model: OntologyModel by lazy { OntologyParser.parse(bytes()) }

    fun bytes(): ByteArray = ClassPathResource(RESOURCE).inputStream.use { it.readAllBytes() }

    companion object {
        const val RESOURCE = "ontology/bocw.ttl"
    }
}

data class OntologyLoadResult(val loaded: Boolean, val checksum: String, val terms: Int, val bindings: Int)

/**
 * Copies the ontology into the `ontology` schema at startup, keyed on the file checksum: when `ontology.load_state` already holds the
 * same checksum nothing is written (idempotent, cheap on every boot and every node). A changed file replaces all terms and bindings in
 * one transaction under an advisory lock, so concurrent nodes never interleave.
 */
@Component
class OntologyLoader(
    private val ontology: OntologyService,
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val mapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        try {
            val r = load()
            log.info("ontology checksum={} loaded={} terms={} bindings={}", r.checksum.take(12), r.loaded, r.terms, r.bindings)
        } catch (e: Exception) {
            // the API keeps serving; catalog concepts / explanations fall back to the in-memory model
            log.warn("ontology load failed type={}", e.javaClass.simpleName)
        }
    }

    fun load(force: Boolean = false): OntologyLoadResult {
        val m = ontology.model
        return tx.run(RlsContext.system()) {
            named.jdbcTemplate.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended('ontology.load', 0))) l", Int::class.java)
            val current = named.query("SELECT checksum FROM ontology.load_state WHERE id = 1", emptyMap<String, Any>()) { rs, _ -> rs.getString(1) }.firstOrNull()
            if (!force && current == m.checksum) {
                val counts = named.query("SELECT terms, bindings FROM ontology.load_state WHERE id = 1", emptyMap<String, Any>()) { rs, _ -> rs.getInt(1) to rs.getInt(2) }.first()
                return@run OntologyLoadResult(false, m.checksum, counts.first, counts.second)
            }
            named.update("DELETE FROM ontology.binding", emptyMap<String, Any>())
            named.update("DELETE FROM ontology.term", emptyMap<String, Any>())
            named.batchUpdate(
                """INSERT INTO ontology.term (iri, kind, local_name, code, label_en, labels, synonyms, privacy, parent_iri, range_iri, version_iri)
                   VALUES (:iri, :kind, :local, :code, :en, CAST(:labels AS jsonb), CAST(:syn AS jsonb), :privacy, :parent, :range, :version)""",
                m.terms.values.map { t ->
                    MapSqlParameterSource().addValue("iri", t.iri).addValue("kind", t.kind.wire).addValue("local", t.localName).addValue("code", t.code)
                        .addValue("en", t.labels["en"]).addValue("labels", mapper.writeValueAsString(t.labels.toSortedMap()))
                        .addValue("syn", mapper.writeValueAsString(t.synonyms.toSortedMap())).addValue("privacy", t.privacy?.wire)
                        .addValue("parent", t.parentIri).addValue("range", t.rangeIri).addValue("version", m.versionIri)
                }.toTypedArray(),
            )
            named.batchUpdate(
                "INSERT INTO ontology.binding (iri, relation, target) VALUES (:iri, :rel, :target)",
                m.bindings.map { MapSqlParameterSource().addValue("iri", it.iri).addValue("rel", it.relation).addValue("target", it.target) }.toTypedArray(),
            )
            named.update(
                """INSERT INTO ontology.load_state (id, checksum, version_iri, terms, bindings, loaded_at) VALUES (1, :c, :v, :t, :b, now())
                   ON CONFLICT (id) DO UPDATE SET checksum = EXCLUDED.checksum, version_iri = EXCLUDED.version_iri, terms = EXCLUDED.terms,
                       bindings = EXCLUDED.bindings, loaded_at = EXCLUDED.loaded_at""",
                MapSqlParameterSource().addValue("c", m.checksum).addValue("v", m.versionIri).addValue("t", m.terms.size).addValue("b", m.bindings.size),
            )
            OntologyLoadResult(true, m.checksum, m.terms.size, m.bindings.size)
        }
    }
}
