-- V84: two more de-identified views for the web dashboard (docs/analytics.md). Same rules as V61: region filter inside the view, tagged comments, explicit grants.

-- ------------------------------------------------------------------ team_output_by_day
-- How much the team got done each day, for trend lines. Like tech_daily_metrics these are tallies of staff work, split by nothing but district and day
-- (no trade, status, category, age or place of origin), so they carry the [metric] tag and are not suppressed.
CREATE VIEW analytics.team_output_by_day WITH (security_barrier = true) AS
SELECT coalesce(r.district, r.state, 'unknown') AS district,
       x.day,
       sum(x.registered)::bigint                AS registered,
       sum(x.forms)::bigint                     AS forms,
       sum(x.claims_filed)::bigint              AS claims_filed,
       sum(x.claims_paid)::bigint               AS claims_paid
  FROM (
        SELECT w.region_id, (w.created_at AT TIME ZONE 'Asia/Kolkata')::date AS day, 1 AS registered, 0 AS forms, 0 AS claims_filed, 0 AS claims_paid
          FROM public.worker w WHERE w.deleted_at IS NULL
        UNION ALL
        SELECT w.region_id, (e.created_at AT TIME ZONE 'Asia/Kolkata')::date, 0, 1, 0, 0
          FROM public.enrollment e JOIN public.worker w ON w.id = e.worker_id WHERE e.deleted_at IS NULL AND w.deleted_at IS NULL
        UNION ALL
        SELECT w.region_id, c.filed_on, 0, 0, 1, 0
          FROM public.claim c JOIN public.worker w ON w.id = c.worker_id WHERE c.deleted_at IS NULL AND w.deleted_at IS NULL AND c.filed_on IS NOT NULL
        UNION ALL
        SELECT w.region_id, (c.status_changed_at AT TIME ZONE 'Asia/Kolkata')::date, 0, 0, 0, 1
          FROM public.claim c JOIN public.worker w ON w.id = c.worker_id
         WHERE c.deleted_at IS NULL AND w.deleted_at IS NULL AND c.status = 'paid' AND c.status_changed_at IS NOT NULL
       ) x
  JOIN public.region r ON r.id = x.region_id
 WHERE app.region_visible(x.region_id)
 GROUP BY 1, 2;

COMMENT ON VIEW analytics.team_output_by_day IS
    'What the team got done per district and day (India time): workers registered, forms captured, claims filed, claims paid. For trend lines and period comparisons. Totals of staff work, never split by anything about the workers.';
COMMENT ON COLUMN analytics.team_output_by_day.district IS '[dimension] District the worker is registered in.';
COMMENT ON COLUMN analytics.team_output_by_day.day IS '[dimension] Calendar day, India time.';
COMMENT ON COLUMN analytics.team_output_by_day.registered IS '[metric] Workers the team registered that day.';
COMMENT ON COLUMN analytics.team_output_by_day.forms IS '[metric] Form XXVII captured by the team that day.';
COMMENT ON COLUMN analytics.team_output_by_day.claims_filed IS '[metric] Claims the team filed with the board that day.';
COMMENT ON COLUMN analytics.team_output_by_day.claims_paid IS '[metric] Claims recorded as paid that day.';

-- ------------------------------------------------------------------ origin_states
CREATE VIEW analytics.origin_states WITH (security_barrier = true) AS
SELECT coalesce(r.district, r.state, 'unknown')                              AS district,
       date_trunc('month', (w.created_at AT TIME ZONE 'Asia/Kolkata'))::date AS month,
       coalesce(nullif(trim(w.origin_state), ''), CASE WHEN w.is_migrant THEN 'unknown' ELSE r.state END, 'unknown') AS origin_state,
       count(*)                                                              AS workers
  FROM public.worker w JOIN public.region r ON r.id = w.region_id
 WHERE w.deleted_at IS NULL AND app.region_visible(w.region_id)
 GROUP BY 1, 2, 3;

COMMENT ON VIEW analytics.origin_states IS
    'Where registered workers come from: workers per home state, by the district they work in and the month they were first registered. State level only, never a village or a district of origin.';
COMMENT ON COLUMN analytics.origin_states.district IS '[dimension] District the worker is registered in.';
COMMENT ON COLUMN analytics.origin_states.month IS '[dimension] First day of the month in which the worker was first registered, India time.';
COMMENT ON COLUMN analytics.origin_states.origin_state IS '[dimension] Home state as recorded on the form; the state they work in for a worker who did not migrate; unknown when it was not recorded.';
COMMENT ON COLUMN analytics.origin_states.workers IS '[count] Number of workers in the group.';

GRANT SELECT ON analytics.team_output_by_day, analytics.origin_states TO bocw_analytics_ro;
