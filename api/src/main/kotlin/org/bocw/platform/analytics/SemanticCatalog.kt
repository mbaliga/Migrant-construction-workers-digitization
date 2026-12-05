package org.bocw.platform.analytics

import java.time.Clock
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/** Meaning of an analytics column, from the `[tag]` that starts its COMMENT (the semantic layer, written in the migrations). */
enum class Semantic(val tag: String) {
    /** Group-by label (district, month, ...). */
    DIMENSION("dimension"),

    /** Number of workers/claims in the group: subject to small-cell suppression. */
    COUNT("count"),

    /** Derived number about a group of workers (median, average): masked together with a suppressed count in the same row. */
    MEASURE("measure"),

    /** Plain number about staff (not workers): never suppressed or restricted. */
    METRIC("metric"),

    /** Would identify a person: never returned (none exist today; enforced anyway). */
    IDENTIFYING("identifying");

    companion object {
        fun fromTag(tag: String): Semantic? = entries.firstOrNull { it.tag == tag }
    }
}

data class CatalogColumn(val name: String, val type: String, val semantic: Semantic, val description: String)

data class CatalogRelation(
    val name: String,
    /** `view` or `table` */
    val kind: String,
    val description: String,
    /** Permission the caller needs (`[perm:x]` at the start of the relation comment), or null. */
    val requiredPermission: String?,
    val columns: List<CatalogColumn>,
) {
    fun column(name: String) = columns.firstOrNull { it.name == name }
}

/** Snapshot of the analytics schema read from the database: relations, columns and their documentation. */
class SemanticSnapshot(val relations: Map<String, CatalogRelation>) {
    /** Column name (across all relations) to the union of its semantics: the name-based lookup of the SQL guard and the suppressor. */
    val semanticsByColumn: Map<String, Set<Semantic>> by lazy {
        val m = HashMap<String, MutableSet<Semantic>>()
        relations.values.forEach { r -> r.columns.forEach { c -> m.getOrPut(c.name) { mutableSetOf() }.add(c.semantic) } }
        m
    }
}

/**
 * Reads the semantic layer (relations, columns, comments) from `pg_catalog`. The database is the single source of truth: the
 * COMMENTs in V60/V61 feed this class, the catalog endpoint (what the LLM reads) and the suppression rules.
 */
@Component
class SemanticCatalog(private val jdbc: JdbcTemplate, private val clock: Clock, private val props: AnalyticsProperties) {
    @Volatile private var cached: SemanticSnapshot? = null
    @Volatile private var loadedAt: Instant = Instant.EPOCH

    fun snapshot(): SemanticSnapshot {
        val c = cached
        if (c != null && Instant.now(clock).isBefore(loadedAt.plusSeconds(props.catalogTtlSeconds))) return c
        return reload()
    }

    @Synchronized
    fun reload(): SemanticSnapshot {
        val rows = jdbc.query(
            """SELECT c.relname, c.relkind::text, coalesce(obj_description(c.oid, 'pg_class'), ''), a.attname, format_type(a.atttypid, a.atttypmod),
                      coalesce(col_description(c.oid, a.attnum), '')
                 FROM pg_class c
                 JOIN pg_namespace n ON n.oid = c.relnamespace
                 JOIN pg_attribute a ON a.attrelid = c.oid
                WHERE n.nspname = 'analytics' AND c.relkind IN ('v', 'r', 'm', 'p') AND a.attnum > 0 AND NOT a.attisdropped
                ORDER BY c.relname, a.attnum""",
        ) { rs, _ -> listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)) }
        val byRel = LinkedHashMap<String, MutableList<List<String>>>()
        rows.forEach { byRel.getOrPut(it[0]) { mutableListOf() }.add(it) }
        val relations = byRel.mapValues { (name, cols) ->
            val (perm, desc) = parseRelationComment(cols.first()[2])
            CatalogRelation(
                name = name, kind = if (cols.first()[1] == "v" || cols.first()[1] == "m") "view" else "table", description = desc, requiredPermission = perm,
                columns = cols.map { r ->
                    val (sem, text) = parseColumnComment(r[5])
                    CatalogColumn(r[3], r[4], sem, text)
                },
            )
        }
        return SemanticSnapshot(relations).also { cached = it; loadedAt = Instant.now(clock) }
    }

    companion object {
        private val PERM = Regex("^\\[perm:([a-z_]+)]\\s*")
        private val TAG = Regex("^\\[([a-z]+)]\\s*")

        fun parseRelationComment(comment: String): Pair<String?, String> {
            val m = PERM.find(comment) ?: return null to comment
            return m.groupValues[1] to comment.substring(m.range.last + 1)
        }

        /** A column without a recognised tag is treated as a MEASURE (masked next to suppressed counts, not usable in filters): fail safe. */
        fun parseColumnComment(comment: String): Pair<Semantic, String> {
            val m = TAG.find(comment) ?: return Semantic.MEASURE to comment
            val sem = Semantic.fromTag(m.groupValues[1]) ?: return Semantic.MEASURE to comment
            return sem to comment.substring(m.range.last + 1)
        }
    }
}
