-- V7: region row-level security. Context comes from transaction-local settings (see helpers in V1).
-- Policies are FORCEd so even the table owner (non-superuser) is subject to them.
-- Superusers always bypass RLS: the application must never connect as one.
--
--  * super_admin and system: everything
--  * state_admin / district_coordinator / field_tech: rows whose region_id is in app.region_ids
--  * worker: only their own worker row and rows hanging off it
--  Child tables inherit visibility from their parent via EXISTS (the parent subquery is itself RLS-filtered).

-- worker --------------------------------------------------------------
ALTER TABLE worker ENABLE ROW LEVEL SECURITY;
ALTER TABLE worker FORCE ROW LEVEL SECURITY;
CREATE POLICY worker_region ON worker
    USING (app.region_visible(region_id) OR (app.current_role_name() = 'worker' AND id = app.user_id()))
    WITH CHECK (app.region_visible(region_id) OR (app.current_role_name() = 'worker' AND id = app.user_id()));

-- worker children ------------------------------------------------------
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['dependant', 'nominee', 'enrollment', 'claim', 'eligibility', 'consent'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format($p$CREATE POLICY %I ON %I
            USING (EXISTS (SELECT 1 FROM worker w WHERE w.id = %I.worker_id))
            WITH CHECK (EXISTS (SELECT 1 FROM worker w WHERE w.id = %I.worker_id))$p$,
            t || '_via_worker', t, t, t);
    END LOOP;
END
$$;

-- capture evidence: region scoped, never visible to the worker role ------
ALTER TABLE capture_bundle ENABLE ROW LEVEL SECURITY;
ALTER TABLE capture_bundle FORCE ROW LEVEL SECURITY;
CREATE POLICY capture_bundle_region ON capture_bundle
    USING (app.region_visible(region_id)) WITH CHECK (app.region_visible(region_id));

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['document_scan', 'voice_note', 'field_value'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format($p$CREATE POLICY %I ON %I
            USING (EXISTS (SELECT 1 FROM capture_bundle b WHERE b.id = %I.bundle_id))
            WITH CHECK (EXISTS (SELECT 1 FROM capture_bundle b WHERE b.id = %I.bundle_id))$p$,
            t || '_via_bundle', t, t, t);
    END LOOP;
END
$$;

-- shift ---------------------------------------------------------------
ALTER TABLE shift ENABLE ROW LEVEL SECURITY;
ALTER TABLE shift FORCE ROW LEVEL SECURITY;
CREATE POLICY shift_region ON shift
    USING (app.region_visible(region_id)) WITH CHECK (app.region_visible(region_id));

-- sync tables -----------------------------------------------------------
ALTER TABLE change_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE change_log FORCE ROW LEVEL SECURITY;
CREATE POLICY change_log_read ON change_log FOR SELECT USING (app.region_visible(region_id));
CREATE POLICY change_log_write ON change_log FOR INSERT WITH CHECK (true);   -- written by triggers in any context

ALTER TABLE conflict_review ENABLE ROW LEVEL SECURITY;
ALTER TABLE conflict_review FORCE ROW LEVEL SECURITY;
CREATE POLICY conflict_review_region ON conflict_review
    USING (app.region_visible(region_id)) WITH CHECK (app.region_visible(region_id));
