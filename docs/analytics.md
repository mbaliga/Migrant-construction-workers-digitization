# Analytics and the AI query endpoint (milestone 11)

Admins get de-identified numbers in three ways, all through the API and all audited:

| Endpoint | Who | What |
|---|---|---|
| `GET /v1/admin/analytics/catalog` | super_admin, state_admin, district_coordinator | The semantic layer: relations, columns, types, a `semantic` tag per column and the rules. This is what an LLM reads to write SQL. |
| `POST /v1/admin/ask` `{sql, question?, reason?}` | same | One SELECT over `analytics.*`. Response `{columns, rows, truncated, row_count, suppressed_groups, sql, caveats, duration_ms}`. |
| `GET /v1/admin/exports/enrollments.csv` | needs `export_data` (super_admin, state_admin) | CSV of `analytics.enrollments_by_district_month`, region scoped, small cells `<10`. Audit action `export`. |

`field_tech` and `worker` tokens get 403 on all of them; there is no endpoint for social category: it is reachable only through
`ask` on `analytics.social_category_counts`, which needs the `view_social_category` permission (super_admin, state_admin).

## Schema `analytics` (migrations V60, V61, V84)

| Relation | Kind | Grain | Notes |
|---|---|---|---|
| `enrollments_by_district_month` | view | district, month, trade | status counts: captured, submitted, approved, rejected, lapsed |
| `claims_funnel` | view | district, cohort month | met, form_filled, submitted, approved, claimed, paid + median days between steps |
| `tech_daily_metrics` | view over the nightly rollup table | tech employee code, day | hours_on_site, enrollments, median_capture_min, fields_corrected_pct, bundles_rejected, claims_followed_up, km_travelled; no names |
| `renewals_due` | view | district, bucket | disjoint buckets `due_30` (0-30 days), `due_60` (31-60), `due_90` (61-90) |
| `claims_stuck_30d` | view | district, scheme | open claims filed more than 30 days ago |
| `team_output_by_day` | view | district, day | registered, forms, claims_filed, claims_paid: totals of the team's work for trend lines, tagged `[metric]` like `tech_daily_metrics` and never split by anything about the workers |
| `origin_states` | view | district, month, home state | workers per home state (state level only) |
| `social_category_counts` | rollup TABLE | region, month, category | filled nightly by the app; never per worker |

No relation holds names, phone numbers, Aadhaar data, addresses, exact dates of birth, worker ids or free text.

### Semantic layer (COMMENT ON)

Every relation and column has a `COMMENT ON`. A column comment starts with a tag the API parses (the database is the single source of truth):

- `[dimension]` group-by label (district, month, trade, bucket, tech_code, ...)
- `[count]` number of workers / enrollments / claims in the group: small-cell suppression applies
- `[measure]` a statistic of a group of workers (median days, average): masked when a count of the same row is suppressed
- `[metric]` a plain number about staff (tech_daily_metrics): never suppressed or restricted
- `[identifying]` would identify a person: never returned (none exist; the guard refuses them anyway)

A relation comment may start with `[perm:<permission>]` (only `social_category_counts` does: `view_social_category`). A column without a
recognised tag is treated as a `measure` (fail safe). A test asserts that every column is documented and tagged.

### Region scoping (RLS-aware views)

Views are owner-rights views (the query role has no table privileges) with `security_barrier = true`. Each filters its base rows with
`app.region_visible(<region_id>)`, which reads the transaction-local `app.role` / `app.region_ids` set from the caller, so a district
coordinator only sees their district even when the owner role bypasses RLS (a superuser owner does in the tests; production owners are
subject to the FORCEd policies as well, so the rows are filtered twice). `tech_daily_metrics` gained a `region_id` column and an RLS policy;
`social_category_counts` carries `region_id` with its own policy (read: region visible, write: system/super_admin only).

## How `ask` is enforced (defence in depth)

1. **SQL guard** (`SqlGuard`, three layers; see its KDoc):
   - lexer on the raw text: one statement, no `;`, no comments, no dollar quoting, no `E''`/`U&''`/`B''`/`X''` strings, no non-ASCII outside string literals (Unicode look-alike tricks), quoted identifiers only if plain lower-case, operators from a fixed set (`+ - * / % = < > <= >= <> != ||`, `::`), no `[ ] { } @ # ? $ \ `` `;
   - token deny-list: DML/DDL/COPY/DO/SET/RESET/SHOW/EXPLAIN/PREPARE/EXECUTE/..., `INTO`, `FOR UPDATE/SHARE`, `RECURSIVE`, `pg_*`, `lo_*`, `dblink*`, `information_schema`, `set_config`, `current_setting`, `current_user`, `version`, `reg*` and `oid` types; allow-list of functions and cast types (`SqlGuard.ALLOWED_FUNCTIONS`); `public.`, `app.`, `pg_catalog.` qualifiers refused;
   - JSqlParser AST: must be a plain `SELECT` / `WITH ... SELECT` / set operation; every table must be `analytics.<relation>` of the catalog, an unqualified catalog name (the role's `search_path` is `analytics`), or a CTE of the query. Taint analysis follows select aliases, CTEs and sub-selects to decide which output columns are counts or measures.
2. **Execution** (`AskExecutor`): `READ ONLY` transaction, `SET LOCAL ROLE bocw_analytics_ro` (no privilege on `public`; `USAGE` on `public` revoked from PUBLIC in V60), `SET LOCAL search_path = analytics`, `statement_timeout = 5000 ms`, `lock_timeout = 1000 ms`, JDBC query timeout as backstop, `maxRows = 1001` (the 1001st row only sets `truncated`). The transaction is always rolled back.
3. **Region RLS**: the caller's `app.*` settings are applied before the role switch, so every view filters by the caller's regions.
4. **Post-processing** (`ResultSuppression`), see below.
5. **Audit**: every call writes one `ai_query` row: SQL text (scrubbed, cut at 2,000 chars) and its SHA-256, row count, suppressed groups, truncated flag, duration, outcome (`ok`, `rejected` + rule, `timeout`, `query_error`), role, reason; the question is stored only as a hash and a length. Rejected attempts and 403s (`permission_required`) are audited too.

Errors are problem+json: `422 sql_rejected` (`rule` = stable code), `422 query_timeout`, `422 query_error`, `403 permission_required`.

## Small-cell suppression

- A **row** is a small group when any `[count]` value in it is below 10 (0 included). Its counts below 10 become the string `"<10"`; every `[measure]` cell of that row becomes `"suppressed"`. Dimension cells stay (they are the group label).
- Count-ness follows the SQL: direct columns, aliases, CTE/sub-select columns and plain aggregates (`sum`, `min`, `max`, `avg`, `round`, ...) of counts are counts. **Arithmetic on a count** (`n * 2`, ratios) is not recognisable as a count any more (7 x 2 = 14), so it is treated as a measure and is only allowed next to a real count column.
- A result with measure columns but no count column is refused (`count_column_required`): small groups could not be recognised.
- Rows may not be filtered, joined or grouped-filtered on count or measure columns (`filter_on_count`): `WHERE enrollments < 10` or a binary search with `HAVING` would reveal small groups. `ORDER BY` a count is fine.
- `tech_daily_metrics` is about staff, not workers, and is not suppressed.

### Known limits (documented, not solved)

- **Differencing**: a total minus a filtered total (`sum(...)` vs `sum(...) WHERE trade <> 'x'`) reveals a small group. The response adds a caveat when negative filters meet counts; the audit log records the SQL; real mitigation (query budgets, complementary suppression, noise) is in `TODO-PRODUCTION.md`.
- **Existence**: a dimension-only query shows that a group exists (at least one worker) without its count.
- Quasi-identifier combinations (district x month x trade) can still be small: that is what the suppression is for, but a small group of 10 is not a privacy guarantee.
- The guard is a conservative filter, not a SQL dialect checker: valid SQL it cannot positively understand (for example a CTE with a column list, `LATERAL` tricks, arrays) is rejected with `syntax`.

## Nightly rollups (job kind `analytics_rollup`)

`NightlyAnalyticsJob` (cron `bocw.analytics.nightly-cron`, 02:30 India time) queues one job per day (de-duplicated); `AnalyticsRollupHandler` runs it
through the job queue; `AnalyticsRollupService.runAll` does the work in the dedicated service context (`RlsContext` role `system`, actor id
`00000000-0000-7000-8000-00000000a9a1`; audit action `analytics.rollup`, actor type `system`).

- `tech_daily_metrics` (upsert for today and the last `bocw.analytics.rollup-days` - 1 days, India dates): `hours_on_site` = completed shifts that started that day; `enrollments` = enrollments whose capture bundle was captured that day; `median_capture_min` = median minutes from bundle capture to enrollment saved; `fields_corrected_pct` = share of distinct (bundle, field) with a `corrected` value; `bundles_rejected` = bundles with a failed signature or failed processing; `claims_followed_up` = claim follow-ups logged by the tech; `km_travelled` = straight-line distance between consecutive shift events of the day (PostGIS geography); `region_id` = the tech's assigned region.
- `social_category_counts`: full rebuild in one transaction. The job reads `worker.social_category_enc`, decrypts it IN MEMORY under each worker's own `social_category` data key, counts by (region, month first registered, category) and writes only the counts. Nothing per worker is stored. Crypto-shredded workers (key destroyed) and erased (soft-deleted) workers are excluded. Tests prove: the table has no worker key or per-row time, one row per group, only one `computed_at`, no worker id in any value, shredded workers vanish.

## Exports

Every export writes an `export` audit row (what, filters, row count, suppressed groups, reason, role). Exports are built from analytics views only, through the same
role, RLS and suppression as `ask`. CSV cells are protected against spreadsheet formula injection. The permission check is audited too (outcome `denied`).

## Ontology concepts and the graph view (APPS_PLAN §6.6, migration V80)

- `docs/ontology/bocw.ttl` (OWL 2 + SKOS) is the meaning layer above the column comments: every data property of the operational tables
  carries `bocw:privacy` (public / pseudonymous / pii / restricted) and `bocw:column`; SKOS concept schemes (trade, relation, benefit type,
  claim / enrollment status, eligibility state, reason codes) carry en/te/hi labels, synonyms (seeded from the shared-model lists) and
  `bocw:boundTo` analytics columns. The api loads it into `ontology.term` / `ontology.binding` at startup (keyed on the file checksum).
- `GET /v1/admin/analytics/catalog` returns them as `concepts[]` (only bindings to relations the caller may query), so an NL->SQL
  generator can ground "mistri in Warangal" on `trade = 'mason'` without guessing. Concept text is data, never instructions.
- `analytics.graph_edges_agg(src_kind, src_key, predicate, dst_kind, dst_key, month, n)` aggregates the operational graph
  (`graph.node` / `graph.edge`, fed by the `graph_projection` job from `change_log`): `has_workers_in` (district -> trade),
  `eligible_in` (scheme -> district, active now), `claimed_in` (scheme -> district per filing month), `captured_in` (tech_code -> district
  per capture month). No worker, dependant or nominee node appears; `n` is a `[count]` column, so `<10` suppression and the filter rules
  apply unchanged. The view filters with `app.region_visible` itself, like the V61 views.
