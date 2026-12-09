-- V80: ontology + semantic graph (docs/APPS_PLAN.md §6.6).
--  * schema ontology: the terms of docs/ontology/bocw.ttl (OWL classes/properties, SKOS concepts) and their bindings to database
--    columns, analytics view columns and engine reason codes. Written only by OntologyLoader at startup (keyed on the file checksum);
--    reference data, no personal data, no RLS.
--  * schema graph: an operational property graph projected from the relational tables by the graph_projection job. Nodes and edges
--    carry ids, codes, enums and dates only (ontology privacy public / pseudonymous): names, phones, addresses and every _enc column
--    stay in their tables and are read through the audited services. Region RLS like worker_region; workers never see the graph.
--    Erasure hard-deletes a worker's nodes and edges (WorkerService.erase hook).
--  * analytics.graph_edges_agg: de-identified aggregate of the graph (district, trade, scheme code, month, tech code keys; counts
--    small-cell suppressed by the ask layer like every [count] column).
-- Plain Postgres tables, not Apache AGE: managed Postgres (RDS) has no AGE and Cypher would bypass RLS and the SQL guard.

-- ---------------------------------------------------------------- ontology
CREATE SCHEMA ontology;
COMMENT ON SCHEMA ontology IS 'Terms of docs/ontology/bocw.ttl and their bindings. Loaded by the api from the classpath copy, keyed on its checksum.';

-- one row: what is loaded (append-only history would add nothing: the file is in git)
CREATE TABLE ontology.load_state (
    id          smallint    PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    checksum    text        NOT NULL,                       -- sha-256 hex of the TTL bytes
    version_iri text        NOT NULL,
    terms       integer     NOT NULL,
    bindings    integer     NOT NULL,
    loaded_at   timestamptz NOT NULL DEFAULT now()
);

-- Reference data written in one transaction by the loader: no soft-delete / version columns (the version is the ontology's).
CREATE TABLE ontology.term (
    iri         text        PRIMARY KEY,
    kind        text        NOT NULL CHECK (kind IN ('class', 'object_property', 'data_property', 'annotation_property', 'concept', 'concept_scheme', 'ontology')),
    local_name  text        NOT NULL,
    code        text,                                       -- SKOS bocw:code (the stored value), e.g. 'mason'
    label_en    text,
    labels      jsonb       NOT NULL DEFAULT '{}'::jsonb,   -- {"en": "...", "te": "...", "hi": "..."}
    synonyms    jsonb       NOT NULL DEFAULT '{}'::jsonb,   -- {"en": ["..."], "te": ["..."]} (skos:altLabel)
    privacy     text        CHECK (privacy IN ('public', 'pseudonymous', 'pii', 'restricted')),
    parent_iri  text,                                       -- rdfs:subClassOf / rdfs:domain / skos:inScheme
    range_iri   text,
    version_iri text        NOT NULL,
    CHECK (kind <> 'data_property' OR privacy IS NOT NULL)
);
CREATE INDEX term_kind_idx ON ontology.term (kind);
CREATE INDEX term_parent_idx ON ontology.term (parent_iri);

CREATE TABLE ontology.binding (
    iri       text NOT NULL REFERENCES ontology.term (iri) ON DELETE CASCADE,
    -- table: "worker"; column: "worker.phone_enc"; view_column: "enrollments_by_district_month.trade" (schema analytics);
    -- tts_phrase: "reason.unlock_wait"
    relation  text NOT NULL CHECK (relation IN ('table', 'column', 'view_column', 'tts_phrase')),
    target    text NOT NULL,
    PRIMARY KEY (iri, relation, target)
);
CREATE INDEX binding_target_idx ON ontology.binding (relation, target);

GRANT USAGE ON SCHEMA ontology TO bocw_app, bocw_analyst;
GRANT SELECT, INSERT, UPDATE, DELETE ON ontology.load_state, ontology.term, ontology.binding TO bocw_app;
GRANT SELECT ON ontology.load_state, ontology.term, ontology.binding TO bocw_analyst;

-- ---------------------------------------------------------------- graph
CREATE SCHEMA graph;
COMMENT ON SCHEMA graph IS 'Operational property graph (ids, codes, enums, dates only), projected from the relational tables by the graph_projection job. Region RLS.';

-- Derived data rebuilt from the relational tables: no created_by / soft delete (a node that should go is deleted, also on erasure).
CREATE TABLE graph.node (
    id          uuid        PRIMARY KEY,                    -- = the entity id (worker.id, scheme.id, ...)
    kind        text        NOT NULL CHECK (kind IN ('worker', 'dependant', 'nominee', 'enrollment', 'claim', 'consent', 'capture_bundle',
                                                         'scheme', 'region', 'site', 'field_tech', 'device', 'shift')),
    region_id   uuid,                                       -- null = global reference node (scheme)
    worker_id   uuid,                                       -- owner: set for the worker's own subgraph, erased with it
    props       jsonb       NOT NULL DEFAULT '{}'::jsonb,   -- ids / codes / enums / dates only (projection allow-list, ontology tested)
    version     integer     NOT NULL DEFAULT 1,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CHECK (jsonb_typeof(props) = 'object')
);
CREATE INDEX node_worker_idx ON graph.node (worker_id) WHERE worker_id IS NOT NULL;
CREATE INDEX node_kind_region_idx ON graph.node (kind, region_id);

CREATE TABLE graph.edge (
    id          uuid        PRIMARY KEY,
    src         uuid        NOT NULL REFERENCES graph.node (id) ON DELETE CASCADE,
    dst         uuid        NOT NULL REFERENCES graph.node (id) ON DELETE CASCADE,
    predicate   text        NOT NULL,                       -- ontology object property IRI
    region_id   uuid,
    worker_id   uuid,
    valid_from  date,
    valid_to    date,
    props       jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (src, predicate, dst),
    CHECK (jsonb_typeof(props) = 'object')
);
CREATE INDEX edge_src_pred_idx ON graph.edge (src, predicate);
CREATE INDEX edge_dst_pred_idx ON graph.edge (dst, predicate);
CREATE INDEX edge_worker_idx ON graph.edge (worker_id) WHERE worker_id IS NOT NULL;

-- projection progress over change_log: (txid, cursor) like the sync cursor (gap safe: only txids below the snapshot xmin are read)
CREATE TABLE graph.projection_cursor (
    name        text        PRIMARY KEY,
    txid        xid8        NOT NULL DEFAULT '0'::xid8,
    seq         bigint      NOT NULL DEFAULT 0,
    updated_at  timestamptz NOT NULL DEFAULT now()
);
INSERT INTO graph.projection_cursor (name) VALUES ('change_log');

-- staff see their regions' nodes plus global reference nodes (schemes); the worker role sees nothing; system / super_admin all
CREATE FUNCTION graph.visible(r uuid) RETURNS boolean LANGUAGE sql STABLE AS
$$ SELECT app.region_visible(r)
       OR (r IS NULL AND coalesce(app.current_role_name() IN ('state_admin', 'district_coordinator', 'field_tech'), false)) $$;

ALTER TABLE graph.node ENABLE ROW LEVEL SECURITY;
ALTER TABLE graph.node FORCE ROW LEVEL SECURITY;
CREATE POLICY node_region ON graph.node USING (graph.visible(region_id)) WITH CHECK (graph.visible(region_id));
ALTER TABLE graph.edge ENABLE ROW LEVEL SECURITY;
ALTER TABLE graph.edge FORCE ROW LEVEL SECURITY;
CREATE POLICY edge_region ON graph.edge USING (graph.visible(region_id)) WITH CHECK (graph.visible(region_id));

GRANT USAGE ON SCHEMA graph TO bocw_app;
GRANT EXECUTE ON FUNCTION graph.visible(uuid) TO bocw_app, bocw_analyst, bocw_analytics_ro;
GRANT SELECT, INSERT, UPDATE, DELETE ON graph.node, graph.edge TO bocw_app;
GRANT SELECT, UPDATE ON graph.projection_cursor TO bocw_app;

-- ---------------------------------------------------------------- analytics.graph_edges_agg
-- Only aggregate keys: district, trade, scheme code, month and tech code. No worker / dependant / nominee node ever appears.
-- Filters with app.region_visible itself (V61 rule) so a coordinator only aggregates their district even if table RLS is bypassed.
CREATE VIEW analytics.graph_edges_agg WITH (security_barrier = true) AS
WITH w AS (
    SELECT n.id, n.region_id, coalesce(r.props ->> 'district', r.props ->> 'state', 'unknown') AS district,
           coalesce(n.props ->> 'trade', 'unknown') AS trade
      FROM graph.node n
      LEFT JOIN graph.node r ON r.id = n.region_id AND r.kind = 'region'
     WHERE n.kind = 'worker' AND app.region_visible(n.region_id)
)
SELECT 'district'::text AS src_kind, w.district AS src_key, 'has_workers_in'::text AS predicate, 'trade'::text AS dst_kind, w.trade AS dst_key,
       NULL::date AS month, count(*) AS n
  FROM w GROUP BY w.district, w.trade
UNION ALL
SELECT 'scheme', s.props ->> 'code', 'eligible_in', 'district', w.district, NULL::date, count(DISTINCT w.id)
  FROM graph.edge e JOIN w ON w.id = e.src JOIN graph.node s ON s.id = e.dst AND s.kind = 'scheme'
 WHERE e.predicate = 'https://ontology.bocw.example/bocw#eligibleFor' AND e.props ->> 'state' = 'active'
 GROUP BY s.props ->> 'code', w.district
UNION ALL
SELECT 'scheme', s.props ->> 'code', 'claimed_in', 'district', w.district,
       date_trunc('month', (c.props ->> 'filed_on')::date)::date, count(*)
  FROM graph.node c
  JOIN w ON w.id = c.worker_id
  JOIN graph.edge e ON e.src = c.id AND e.predicate = 'https://ontology.bocw.example/bocw#claims'
  JOIN graph.node s ON s.id = e.dst AND s.kind = 'scheme'
 WHERE c.kind = 'claim' AND coalesce(c.props ->> 'status', 'draft') <> 'draft'
 GROUP BY s.props ->> 'code', w.district, 6
UNION ALL
SELECT 'tech_code', t.props ->> 'employee_code', 'captured_in', 'district', w.district,
       date_trunc('month', (b.props ->> 'captured_on')::date)::date, count(DISTINCT b.worker_id)
  FROM graph.node b
  JOIN w ON w.id = b.worker_id
  JOIN graph.edge e ON e.src = b.id AND e.predicate = 'https://ontology.bocw.example/bocw#capturedBy'
  JOIN graph.node t ON t.id = e.dst AND t.kind = 'field_tech'
 WHERE b.kind = 'capture_bundle'
 GROUP BY t.props ->> 'employee_code', w.district, 6;

COMMENT ON VIEW analytics.graph_edges_agg IS
    'De-identified summary of the semantic graph: how districts, trades, schemes and field techs are connected through workers. One row per (src_kind, src_key, predicate, dst_kind, dst_key, month). Predicates: has_workers_in (district -> trade, workers), eligible_in (scheme -> district, workers for whom the scheme is active now), claimed_in (scheme -> district, non-draft claims per filing month), captured_in (tech_code -> district, distinct workers captured per month). Rebuilt continuously from the operational tables; erased workers are excluded. Concept meanings: GET /v1/admin/analytics/catalog concepts[].';
COMMENT ON COLUMN analytics.graph_edges_agg.src_kind IS '[dimension] Kind of the source key: district, scheme or tech_code.';
COMMENT ON COLUMN analytics.graph_edges_agg.src_key IS '[dimension] Source key: a district name, a scheme code (e.g. DEATH_NATURAL) or a field-tech employee code.';
COMMENT ON COLUMN analytics.graph_edges_agg.predicate IS '[dimension] Relationship: has_workers_in, eligible_in, claimed_in or captured_in.';
COMMENT ON COLUMN analytics.graph_edges_agg.dst_kind IS '[dimension] Kind of the target key: trade or district.';
COMMENT ON COLUMN analytics.graph_edges_agg.dst_key IS '[dimension] Target key: a trade code (mason, carpenter, ...) or a district name.';
COMMENT ON COLUMN analytics.graph_edges_agg.month IS '[dimension] First day of the month (claimed_in: filing month; captured_in: capture month); null for has_workers_in and eligible_in (current state).';
COMMENT ON COLUMN analytics.graph_edges_agg.n IS '[count] Number of workers (claims for claimed_in) behind the relationship.';

GRANT SELECT ON analytics.graph_edges_agg TO bocw_analytics_ro;
-- the view reads graph.* as its owner; the restricted query role needs the visibility helper only (granted above)
