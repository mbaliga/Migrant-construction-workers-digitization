package org.bocw.platform.graph

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class GraphNodeView(val id: UUID, val kind: String, @field:Schema(description = "Hops from the root (0 = root)") val depth: Int)

data class GraphEdgeView(val src: UUID, val dst: UUID, @field:Schema(description = "Ontology object property IRI, e.g. https://ontology.bocw.example/bocw#hasDependant") val predicate: String)

data class GraphNeighbourhood(
    val root: UUID,
    val depth: Int,
    val nodes: List<GraphNodeView>,
    val edges: List<GraphEdgeView>,
    @field:Schema(description = "true when the edge limit was reached; ask again from a nearer node") val truncated: Boolean,
)

/**
 * Neighbourhood of a node in the semantic graph: ids, kinds and predicates only (no props, no personal data). Runs in the caller's RLS
 * context, so nodes and edges outside the caller's regions are invisible (an invisible root answers 404, like a missing one).
 */
@Service
class GraphQueryService(private val named: NamedParameterJdbcTemplate, private val tx: RlsTransactions, private val audit: AuditService, private val props: GraphProperties) {
    fun neighbourhood(root: UUID, depth: Int): GraphNeighbourhood {
        CurrentActor.require(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        if (depth !in 1..2) {
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to "depth", "code" to "depth.range"))))
        }
        val max = props.neighbourhoodMaxEdges.coerceIn(1, 5000)
        val result = tx.runAsCurrent {
            val rootKind = named.query("SELECT kind FROM graph.node WHERE id = :id", mapOf("id" to root)) { rs, _ -> rs.getString(1) }.firstOrNull()
                ?: throw NotFoundException("Node not found", "node_not_found")
            val p = MapSqlParameterSource().addValue("root", root).addValue("depth", depth).addValue("lim", max + 1)
            // breadth-first walk over visible edges in both directions; the node list is re-read through RLS so an edge to an invisible node is dropped
            val nodes = named.query(
                """WITH RECURSIVE walk(id, d) AS (
                       SELECT CAST(:root AS uuid), 0
                       UNION
                       SELECT CASE WHEN e.src = w.id THEN e.dst ELSE e.src END, w.d + 1
                         FROM walk w JOIN graph.edge e ON e.src = w.id OR e.dst = w.id
                        WHERE w.d < :depth
                   )
                   SELECT n.id, n.kind, min(w.d) FROM walk w JOIN graph.node n ON n.id = w.id GROUP BY n.id, n.kind ORDER BY 3, 2, 1""",
                p,
            ) { rs, _ -> GraphNodeView(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getInt(3)) }
            val ids = nodes.map { it.id }
            val inner = nodes.filter { it.depth < depth }.map { it.id }
            val edges = named.query(
                """SELECT e.src, e.dst, e.predicate FROM graph.edge e
                    WHERE (e.src IN (:inner) OR e.dst IN (:inner)) AND e.src IN (:ids) AND e.dst IN (:ids)
                    ORDER BY e.predicate, e.src, e.dst LIMIT :lim""",
                p.addValue("inner", inner).addValue("ids", ids),
            ) { rs, _ -> GraphEdgeView(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3)) }
            val truncated = edges.size > max
            val kept = edges.take(max)
            val used = kept.flatMap { listOf(it.src, it.dst) }.toSet() + root
            Triple(rootKind, nodes.filter { it.id in used }, kept) to truncated
        }
        val (triple, truncated) = result
        audit.record(
            "graph.neighbourhood", "graph_node", root,
            detail = mapOf("kind" to triple.first, "depth" to depth.toString(), "nodes" to triple.second.size.toString(), "edges" to triple.third.size.toString(), "truncated" to truncated.toString()),
        )
        return GraphNeighbourhood(root, depth, triple.second, triple.third, truncated)
    }
}

@RestController
@Tag(name = "Graph", description = "Semantic graph projected from the operational data (ids, codes and predicates only). Admin roles, region scoped, audited.")
@SecurityRequirement(name = "bearerAuth")
class GraphController(private val graph: GraphQueryService) {
    @GetMapping("/v1/admin/graph/neighbourhood")
    @Operation(
        summary = "Nodes and edges around a node (admin)",
        description = "Walks the semantic graph up to `depth` hops (1 or 2) from `node` (an entity id: worker, enrollment, scheme, site, ...) in both directions. " +
            "Returns ids, kinds and predicates (ontology object property IRIs) only: no names or other values. Region row-level security applies: nodes outside the caller's " +
            "regions are left out and an invisible or unknown root answers 404 `node_not_found`. At most `bocw.graph.neighbourhood-max-edges` edges (`truncated`). Audit logged as `graph.neighbourhood`.",
    )
    fun neighbourhood(
        @Parameter(description = "Root node id") @RequestParam("node") node: UUID,
        @Parameter(description = "1 or 2 (default 1)") @RequestParam("depth", required = false, defaultValue = "1") depth: Int,
    ): GraphNeighbourhood = graph.neighbourhood(node, depth)
}
