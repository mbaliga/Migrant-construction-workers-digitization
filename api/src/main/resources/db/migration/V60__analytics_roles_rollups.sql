-- V60: analytics (milestone 11), part 1: the read-only analytics role, region-aware rollup tables.
-- (Numbered out of the way of concurrent milestones, like V20 / V30 / V40 / V55.) Views and the semantic layer: V61.

-- ------------------------------------------------------------------ the read-only role used by POST /v1/admin/ask
-- The application connects as bocw_app and runs each ask query inside `SET LOCAL ROLE bocw_analytics_ro` (READ ONLY transaction,
-- search_path = analytics). The role owns nothing and has no privilege on any table in `public`: only SELECT on the analytics relations
-- granted explicitly in V61 / below. NOLOGIN: it can only be reached through the app's role switch.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bocw_analytics_ro') THEN
        CREATE ROLE bocw_analytics_ro NOLOGIN NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE;
    END IF;
END
$$;
ALTER ROLE bocw_analytics_ro SET search_path = analytics;
ALTER ROLE bocw_analytics_ro SET default_transaction_read_only = on;
ALTER ROLE bocw_analytics_ro SET statement_timeout = '5s';
GRANT bocw_analytics_ro TO bocw_app;

-- No access to the public schema at all: PUBLIC loses USAGE on it (the application roles keep explicit grants, see V8).
REVOKE USAGE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO bocw_app, bocw_analyst;
GRANT USAGE ON SCHEMA analytics TO bocw_analytics_ro;
-- RLS policies on the analytics rollup tables call the app.* helpers as the querying role.
GRANT USAGE ON SCHEMA app TO bocw_analytics_ro;
GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA app TO bocw_analytics_ro;

-- ------------------------------------------------------------------ tech_daily_metrics: region scope + RLS
-- region_id = the tech's assigned region when the nightly rollup computed the row. Rows without a region are visible to super_admin/system only.
ALTER TABLE tech_daily_metrics ADD COLUMN region_id uuid REFERENCES region (id);
CREATE INDEX tech_daily_metrics_region_day_idx ON tech_daily_metrics (region_id, day);
ALTER TABLE tech_daily_metrics ENABLE ROW LEVEL SECURITY;
ALTER TABLE tech_daily_metrics FORCE ROW LEVEL SECURITY;
CREATE POLICY tech_daily_metrics_region ON tech_daily_metrics
    USING (app.region_visible(region_id)) WITH CHECK (app.region_visible(region_id));

-- ------------------------------------------------------------------ social_category_counts: aggregate rollup TABLE
-- Populated ONLY by the nightly rollup job (AnalyticsRollupService), which decrypts each worker's social category under the dedicated
-- 'social_category' data key IN MEMORY and writes aggregated counts. The table has no worker, tech, enrollment or any other row-level
-- identifier and no per-row timestamps: a row is "N workers of category C registered in district D in month M". Crypto-shredded workers
-- cannot be decrypted and are left out. Fully rebuilt on every run (DELETE + INSERT in one transaction).
-- Exception to the common columns: derived rollup.
CREATE TABLE analytics.social_category_counts (
    region_id    uuid        NOT NULL REFERENCES region (id),
    district     text        NOT NULL,
    month        date        NOT NULL,
    category     text        NOT NULL,
    workers      integer     NOT NULL CHECK (workers > 0),
    computed_at  timestamptz NOT NULL,
    PRIMARY KEY (region_id, month, category)
);
ALTER TABLE analytics.social_category_counts ENABLE ROW LEVEL SECURITY;
ALTER TABLE analytics.social_category_counts FORCE ROW LEVEL SECURITY;
CREATE POLICY social_category_counts_read ON analytics.social_category_counts FOR SELECT USING (app.region_visible(region_id));
CREATE POLICY social_category_counts_write_ins ON analytics.social_category_counts FOR INSERT WITH CHECK (app.is_privileged());
CREATE POLICY social_category_counts_write_del ON analytics.social_category_counts FOR DELETE USING (app.is_privileged());
GRANT SELECT, INSERT, DELETE ON analytics.social_category_counts TO bocw_app;
GRANT SELECT ON analytics.social_category_counts TO bocw_analytics_ro;
REVOKE UPDATE, TRUNCATE ON analytics.social_category_counts FROM bocw_app;

COMMENT ON TABLE analytics.social_category_counts IS
    '[perm:view_social_category] Registered workers by district, registration month and social category (Form XXVII item 2). RESTRICTED: only for roles holding view_social_category (super_admin, state_admin). Aggregate-only rollup rebuilt nightly; it never holds a row per worker. Groups with fewer than 10 workers are shown as "<10". Categories: SC, ST, BC, MINORITIES, OTHERS (as recorded on the form).';
COMMENT ON COLUMN analytics.social_category_counts.region_id IS '[dimension] Region (district) id, for joins and regional access control only.';
COMMENT ON COLUMN analytics.social_category_counts.district IS '[dimension] District name.';
COMMENT ON COLUMN analytics.social_category_counts.month IS '[dimension] First day of the month in which the worker was first registered (met by a field tech), India time.';
COMMENT ON COLUMN analytics.social_category_counts.category IS '[dimension] Social category code as recorded on the form (SC, ST, BC, MINORITIES, OTHERS).';
COMMENT ON COLUMN analytics.social_category_counts.workers IS '[count] Number of workers in the group. Values below 10 are suppressed ("<10") in ask results.';
COMMENT ON COLUMN analytics.social_category_counts.computed_at IS '[dimension] When the nightly rollup computed this table (same value on every row).';
