-- V61: analytics (milestone 11), part 2: the de-identified views = the semantic layer read by the admin AI query endpoint.
--
-- Rules for everything in schema `analytics`:
--  * no names, phone numbers, Aadhaar data, addresses, exact dates of birth, worker ids or free text; only aggregates by coarse dimensions;
--  * every view filters rows with app.region_visible(<region>) itself (the transaction-local RLS settings of the caller), so a district
--    coordinator only sees their district even when the owner role bypasses table RLS (superuser); security_barrier keeps user predicates
--    from being pushed below that filter;
--  * the view owner (not the querying role) needs table access: bocw_analytics_ro has no privilege on `public`;
--  * COMMENT ON documents each relation and column. A column comment starts with its semantic tag, which the API parses:
--      [dimension] group-by label, [count] number of workers/claims/... in the group (small-cell suppression applies: < 10 is shown as "<10"),
--      [measure] derived number for a group of workers (median, average, ...; masked when a count of the same row is suppressed),
--      [metric] a plain number about staff (not workers): never suppressed or restricted,
--      [identifying] never returned (none exist today).
--    A relation comment may start with [perm:<permission>]: the caller must hold that permission to query it.
--  * "today" is the India calendar date.

-- ------------------------------------------------------------------ enrollments_by_district_month
CREATE VIEW analytics.enrollments_by_district_month WITH (security_barrier = true) AS
SELECT coalesce(r.district, r.state, 'unknown')                                                           AS district,
       date_trunc('month', coalesce(e.enrolled_on, (e.created_at AT TIME ZONE 'Asia/Kolkata')::date)::timestamp)::date AS month,
       coalesce(w.trade, 'unknown')                                                                        AS trade,
       count(*)                                                                                            AS enrollments,
       count(*) FILTER (WHERE e.status = 'captured')                                                       AS captured,
       count(*) FILTER (WHERE e.status = 'submitted')                                                      AS submitted,
       count(*) FILTER (WHERE e.status = 'approved')                                                       AS approved,
       count(*) FILTER (WHERE e.status = 'rejected')                                                       AS rejected,
       count(*) FILTER (WHERE e.status = 'lapsed')                                                         AS lapsed
  FROM public.enrollment e
  JOIN public.worker w ON w.id = e.worker_id
  JOIN public.region r ON r.id = w.region_id
 WHERE e.deleted_at IS NULL AND w.deleted_at IS NULL AND app.region_visible(w.region_id)
 GROUP BY 1, 2, 3;

COMMENT ON VIEW analytics.enrollments_by_district_month IS
    'Form XXVII enrollments (welfare board applications) per district, month and trade, split by application status. One row per (district, month, trade). Month = the enrolment date, else the date the form was captured. Erased workers are excluded.';
COMMENT ON COLUMN analytics.enrollments_by_district_month.district IS '[dimension] District of the worker''s region (Telangana district name).';
COMMENT ON COLUMN analytics.enrollments_by_district_month.month IS '[dimension] First day of the month of enrolment (date).';
COMMENT ON COLUMN analytics.enrollments_by_district_month.trade IS '[dimension] Worker trade: mason, carpenter, centring_worker, painter, electrician, plumber, construction_labourer, other, or unknown.';
COMMENT ON COLUMN analytics.enrollments_by_district_month.enrollments IS '[count] Number of enrollments in the group (all statuses). Equals captured + submitted + approved + rejected + lapsed.';
COMMENT ON COLUMN analytics.enrollments_by_district_month.captured IS '[count] Enrollments captured by a field tech, not yet submitted to the board.';
COMMENT ON COLUMN analytics.enrollments_by_district_month.submitted IS '[count] Enrollments submitted to the board and waiting for a decision.';
COMMENT ON COLUMN analytics.enrollments_by_district_month.approved IS '[count] Enrollments approved by the board (active registrations).';
COMMENT ON COLUMN analytics.enrollments_by_district_month.rejected IS '[count] Enrollments rejected by the board.';
COMMENT ON COLUMN analytics.enrollments_by_district_month.lapsed IS '[count] Approved enrollments whose registration lapsed because it was not renewed.';

-- ------------------------------------------------------------------ claims_funnel
CREATE VIEW analytics.claims_funnel WITH (security_barrier = true) AS
WITH w AS (
    SELECT w.id, w.created_at, coalesce(r.district, r.state, 'unknown') AS district,
           date_trunc('month', (w.created_at AT TIME ZONE 'Asia/Kolkata'))::date AS month
      FROM public.worker w JOIN public.region r ON r.id = w.region_id
     WHERE w.deleted_at IS NULL AND app.region_visible(w.region_id)
), e AS (
    SELECT en.worker_id,
           min(en.created_at)                                                      AS form_at,
           bool_or(en.status IN ('submitted', 'approved', 'lapsed'))               AS is_submitted,
           bool_or(en.status IN ('approved', 'lapsed'))                            AS is_approved,
           min(en.updated_at) FILTER (WHERE en.status = 'submitted')               AS submitted_at,
           min(en.updated_at) FILTER (WHERE en.status IN ('approved', 'lapsed'))   AS approved_at
      FROM public.enrollment en WHERE en.deleted_at IS NULL GROUP BY en.worker_id
), c AS (
    SELECT cl.worker_id,
           bool_or(cl.status <> 'draft')                                           AS is_claimed,
           bool_or(cl.status = 'paid')                                             AS is_paid,
           min(coalesce(cl.filed_on::timestamp AT TIME ZONE 'Asia/Kolkata', cl.created_at)) FILTER (WHERE cl.status <> 'draft') AS claimed_at,
           min(cl.status_changed_at) FILTER (WHERE cl.status = 'paid')             AS paid_at
      FROM public.claim cl WHERE cl.deleted_at IS NULL GROUP BY cl.worker_id
)
SELECT w.district, w.month,
       count(*)                                         AS met,
       count(e.worker_id)                               AS form_filled,
       count(*) FILTER (WHERE e.is_submitted)           AS submitted,
       count(*) FILTER (WHERE e.is_approved)            AS approved,
       count(*) FILTER (WHERE c.is_claimed)             AS claimed,
       count(*) FILTER (WHERE c.is_paid)                AS paid,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM (e.form_at - w.created_at)) / 86400.0))::numeric, 1)            AS days_met_to_form,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM (e.submitted_at - e.form_at)) / 86400.0)
              FILTER (WHERE e.submitted_at IS NOT NULL))::numeric, 1)                                                                          AS days_form_to_submitted,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM (e.approved_at - e.form_at)) / 86400.0)
              FILTER (WHERE e.approved_at IS NOT NULL))::numeric, 1)                                                                           AS days_form_to_approved,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM (c.claimed_at - e.approved_at)) / 86400.0)
              FILTER (WHERE c.claimed_at IS NOT NULL AND e.approved_at IS NOT NULL))::numeric, 1)                                              AS days_approved_to_claimed,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM (c.paid_at - c.claimed_at)) / 86400.0)
              FILTER (WHERE c.paid_at IS NOT NULL AND c.claimed_at IS NOT NULL))::numeric, 1)                                                  AS days_claimed_to_paid
  FROM w
  LEFT JOIN e ON e.worker_id = w.id
  LEFT JOIN c ON c.worker_id = w.id
 GROUP BY w.district, w.month;

COMMENT ON VIEW analytics.claims_funnel IS
    'Welfare funnel per district and month the worker was first met: met -> form filled -> submitted to the board -> approved -> benefit claimed -> paid. Each stage count is the number of workers (of that district/month cohort) who reached that stage; drop-off = difference between consecutive stages. days_* are median days between consecutive steps. Timing of the middle steps is approximate: the platform keeps no status history yet, so submitted/approved times use the enrollment last-update time (see docs/DECISIONS.md).';
COMMENT ON COLUMN analytics.claims_funnel.district IS '[dimension] District of the worker''s region.';
COMMENT ON COLUMN analytics.claims_funnel.month IS '[dimension] First day of the month in which the worker was first registered (met), India time. The cohort month.';
COMMENT ON COLUMN analytics.claims_funnel.met IS '[count] Workers met and registered in this cohort (funnel stage 1).';
COMMENT ON COLUMN analytics.claims_funnel.form_filled IS '[count] Workers with a Form XXVII captured (stage 2).';
COMMENT ON COLUMN analytics.claims_funnel.submitted IS '[count] Workers whose enrollment was submitted to the board (stage 3; includes approved).';
COMMENT ON COLUMN analytics.claims_funnel.approved IS '[count] Workers whose enrollment was approved (stage 4).';
COMMENT ON COLUMN analytics.claims_funnel.claimed IS '[count] Workers with at least one claim filed for a scheme benefit (stage 5).';
COMMENT ON COLUMN analytics.claims_funnel.paid IS '[count] Workers with at least one claim paid (stage 6).';
COMMENT ON COLUMN analytics.claims_funnel.days_met_to_form IS '[measure] Median days from first registration to the Form XXVII being captured.';
COMMENT ON COLUMN analytics.claims_funnel.days_form_to_submitted IS '[measure] Median days from form capture to submission, for enrollments currently waiting at the board (approximate).';
COMMENT ON COLUMN analytics.claims_funnel.days_form_to_approved IS '[measure] Median days from form capture to approval (approximate).';
COMMENT ON COLUMN analytics.claims_funnel.days_approved_to_claimed IS '[measure] Median days from approval to the first claim being filed.';
COMMENT ON COLUMN analytics.claims_funnel.days_claimed_to_paid IS '[measure] Median days from claim filed to paid.';

-- ------------------------------------------------------------------ tech_daily_metrics (view over the nightly rollup table)
CREATE VIEW analytics.tech_daily_metrics WITH (security_barrier = true) AS
SELECT ft.employee_code AS tech_code,
       coalesce(r.district, r.state, 'unknown') AS district,
       m.day,
       m.hours_on_site, m.enrollments, m.median_capture_min, m.fields_corrected_pct, m.bundles_rejected, m.claims_followed_up, m.km_travelled
  FROM public.tech_daily_metrics m
  JOIN public.field_tech ft ON ft.id = m.tech_id
  LEFT JOIN public.region r ON r.id = m.region_id
 WHERE app.region_visible(m.region_id);

COMMENT ON VIEW analytics.tech_daily_metrics IS
    'Field-tech performance per tech and day (India time), rebuilt nightly from shifts, capture bundles, field values and claim follow-ups. Identifies a tech only by employee code (never by name). About staff, not workers: values are not small-cell suppressed.';
COMMENT ON COLUMN analytics.tech_daily_metrics.tech_code IS '[dimension] Field tech employee code (e.g. T-1042). No name is available here.';
COMMENT ON COLUMN analytics.tech_daily_metrics.district IS '[dimension] District the tech was assigned to when the row was computed.';
COMMENT ON COLUMN analytics.tech_daily_metrics.day IS '[dimension] Calendar day, India time.';
COMMENT ON COLUMN analytics.tech_daily_metrics.hours_on_site IS '[metric] Hours between check-in and check-out on completed shifts that started that day.';
COMMENT ON COLUMN analytics.tech_daily_metrics.enrollments IS '[metric] Enrollments (Form XXVII) captured by the tech that day.';
COMMENT ON COLUMN analytics.tech_daily_metrics.median_capture_min IS '[metric] Median minutes from the capture bundle being recorded to its enrollment being saved (capture-to-save time).';
COMMENT ON COLUMN analytics.tech_daily_metrics.fields_corrected_pct IS '[metric] Percent of captured form fields that the tech corrected by hand after OCR/voice (a data-quality proxy).';
COMMENT ON COLUMN analytics.tech_daily_metrics.bundles_rejected IS '[metric] Capture bundles that failed signature verification or processing that day.';
COMMENT ON COLUMN analytics.tech_daily_metrics.claims_followed_up IS '[metric] Claim follow-ups (calls/visits) the tech logged that day.';
COMMENT ON COLUMN analytics.tech_daily_metrics.km_travelled IS '[metric] Straight-line kilometres between consecutive check-in/check-out points that day.';

-- ------------------------------------------------------------------ renewals_due
CREATE VIEW analytics.renewals_due WITH (security_barrier = true) AS
SELECT coalesce(r.district, r.state, 'unknown') AS district,
       CASE WHEN en.valid_until <= ((now() AT TIME ZONE 'Asia/Kolkata')::date + 30) THEN 'due_30'
            WHEN en.valid_until <= ((now() AT TIME ZONE 'Asia/Kolkata')::date + 60) THEN 'due_60'
            ELSE 'due_90' END                  AS bucket,
       count(DISTINCT w.id)                    AS workers
  FROM public.enrollment en
  JOIN public.worker w ON w.id = en.worker_id
  JOIN public.region r ON r.id = w.region_id
 WHERE en.status = 'approved' AND en.deleted_at IS NULL AND w.deleted_at IS NULL AND w.status IN ('active', 'draft')
   AND en.valid_until BETWEEN (now() AT TIME ZONE 'Asia/Kolkata')::date AND ((now() AT TIME ZONE 'Asia/Kolkata')::date + 90)
   AND app.region_visible(w.region_id)
 GROUP BY 1, 2;

COMMENT ON VIEW analytics.renewals_due IS
    'Workers whose approved registration expires within the next 90 days, per district and renewal bucket. Buckets are disjoint: due_30 = expires in 0-30 days, due_60 = 31-60 days, due_90 = 61-90 days; add them up for cumulative figures. Renewal is the main lapse risk: lapsed workers lose benefits.';
COMMENT ON COLUMN analytics.renewals_due.district IS '[dimension] District of the worker''s region.';
COMMENT ON COLUMN analytics.renewals_due.bucket IS '[dimension] Renewal window: due_30, due_60 or due_90 (see view description).';
COMMENT ON COLUMN analytics.renewals_due.workers IS '[count] Workers in the bucket (a worker is counted once per bucket).';

-- ------------------------------------------------------------------ claims_stuck_30d
CREATE VIEW analytics.claims_stuck_30d WITH (security_barrier = true) AS
SELECT coalesce(r.district, r.state, 'unknown') AS district,
       s.code                                    AS scheme_code,
       count(*)                                  AS stuck_claims,
       round(avg(d.days_open)::numeric, 1)       AS avg_days_open,
       max(d.days_open)                          AS max_days_open
  FROM public.claim cl
  JOIN public.worker w ON w.id = cl.worker_id
  JOIN public.region r ON r.id = w.region_id
  JOIN public.scheme s ON s.id = cl.scheme_id
 CROSS JOIN LATERAL (SELECT ((now() AT TIME ZONE 'Asia/Kolkata')::date - coalesce(cl.filed_on, (cl.created_at AT TIME ZONE 'Asia/Kolkata')::date)) AS days_open) d
 WHERE cl.status IN ('filed', 'under_review') AND cl.deleted_at IS NULL AND w.deleted_at IS NULL
   AND d.days_open > 30 AND app.region_visible(w.region_id)
 GROUP BY 1, 2;

COMMENT ON VIEW analytics.claims_stuck_30d IS
    'Open claims (filed or under review at the board) that were filed more than 30 days ago, per district and scheme: where the follow-up effort is needed.';
COMMENT ON COLUMN analytics.claims_stuck_30d.district IS '[dimension] District of the worker''s region.';
COMMENT ON COLUMN analytics.claims_stuck_30d.scheme_code IS '[dimension] Scheme code (e.g. death_natural); scheme names are in the platform documentation.';
COMMENT ON COLUMN analytics.claims_stuck_30d.stuck_claims IS '[count] Open claims older than 30 days in the group.';
COMMENT ON COLUMN analytics.claims_stuck_30d.avg_days_open IS '[measure] Average days since filing.';
COMMENT ON COLUMN analytics.claims_stuck_30d.max_days_open IS '[measure] Longest days since filing.';

-- ------------------------------------------------------------------ grants: explicit, relation by relation (no default privileges)
GRANT SELECT ON analytics.enrollments_by_district_month, analytics.claims_funnel, analytics.tech_daily_metrics,
                analytics.renewals_due, analytics.claims_stuck_30d TO bocw_analytics_ro;
-- bocw_app (member of bocw_analyst, which V6 default privileges let read new analytics objects) is the exporter and rollup writer
COMMENT ON SCHEMA analytics IS 'De-identified, aggregate-only semantic layer for the admin AI query endpoint (POST /v1/admin/ask). No personal data: see V61 for the rules.';
