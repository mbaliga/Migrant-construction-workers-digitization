/**
 * graph module (docs/APPS_PLAN.md §6.6): the operational semantic graph (`graph.node` / `graph.edge`, ids, codes, enums and dates only,
 * region RLS) projected from `change_log` by the `graph_projection` job, erased with the worker, queried by the admin neighbourhood
 * endpoint and summarised de-identified in `analytics.graph_edges_agg`. Plain Postgres tables, not Apache AGE.
 */
package org.bocw.platform.graph
