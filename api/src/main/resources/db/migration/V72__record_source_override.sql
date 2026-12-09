-- V72: provenance of worker records and the admin override log (docs/APPS_PLAN.md §6.3).
--  * record_source on worker, dependant, nominee and enrollment says who wrote the CURRENT state of the row:
--      tech_capture   a field tech, from a capture bundle (scan/voice evidence)
--      tech_typed     a field tech, typed by hand (also a tech's later edits)
--      admin_direct   created by an admin in the office (POST /v1/admin/workers ...)
--      admin_override changed by an admin in the office (PATCH /v1/admin/... with a reason)
--      self_service   the worker, in the worker app
--      import         bulk import (none yet)
--    The tech app shows an "edited by office" badge for admin_*.
--  * record_override: append-only log of every admin add/override. Field NAMES only, never values. The reason is free text
--    typed by an admin (>= 10 characters) and is redacted by worker erasure (record_override_erase), the only change ever made.

-- ---------------------------------------------------------------- record_source + backfill
-- the DEFAULT fills existing rows without a rewrite; rows with capture evidence are then marked tech_capture. User triggers
-- (change_log, updated_at, consent/deceased guards) are disabled for the backfill so it does not re-send every row to every tablet.
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['worker', 'dependant', 'nominee', 'enrollment'] LOOP
        EXECUTE format($f$ALTER TABLE %I ADD COLUMN record_source text NOT NULL DEFAULT 'tech_typed'
            CONSTRAINT %I CHECK (record_source IN ('tech_capture', 'tech_typed', 'admin_direct', 'admin_override', 'self_service', 'import'))$f$,
            t, t || '_record_source_ck');
    END LOOP;
END
$$;

ALTER TABLE worker DISABLE TRIGGER USER;
ALTER TABLE dependant DISABLE TRIGGER USER;
ALTER TABLE nominee DISABLE TRIGGER USER;
ALTER TABLE enrollment DISABLE TRIGGER USER;

UPDATE enrollment SET record_source = 'tech_capture' WHERE capture_bundle_id IS NOT NULL;
UPDATE worker w SET record_source = 'tech_capture' WHERE EXISTS (SELECT 1 FROM capture_bundle b WHERE b.worker_id = w.id)
    OR EXISTS (SELECT 1 FROM enrollment e WHERE e.worker_id = w.id AND e.capture_bundle_id IS NOT NULL);
UPDATE dependant d SET record_source = 'tech_capture' FROM worker w WHERE w.id = d.worker_id AND w.record_source = 'tech_capture';
UPDATE nominee n SET record_source = 'tech_capture' FROM worker w WHERE w.id = n.worker_id AND w.record_source = 'tech_capture';

ALTER TABLE worker ENABLE TRIGGER USER;
ALTER TABLE dependant ENABLE TRIGGER USER;
ALTER TABLE nominee ENABLE TRIGGER USER;
ALTER TABLE enrollment ENABLE TRIGGER USER;

-- ---------------------------------------------------------------- record_override (append-only log: exception to the common columns)
CREATE TABLE record_override (
    id           uuid PRIMARY KEY,
    entity       text        NOT NULL CHECK (entity IN ('worker', 'dependant', 'nominee', 'enrollment')),
    entity_id    uuid        NOT NULL,
    worker_id    uuid        NOT NULL REFERENCES worker (id),
    region_id    uuid        REFERENCES region (id),
    kind         text        NOT NULL CHECK (kind IN ('create', 'override')),
    actor_id     uuid        NOT NULL,
    actor_role   text        NOT NULL CHECK (actor_role IN ('super_admin', 'state_admin', 'district_coordinator')),
    reason       text        NOT NULL CHECK (length(btrim(reason)) BETWEEN 10 AND 500),
    fields       text[]      NOT NULL DEFAULT '{}',          -- names only, never values
    base_version integer,                                    -- override: the version the admin edited
    new_version  integer,                                    -- the version after the write
    bundle_id    uuid,                                       -- set when the row being overridden came from a capture bundle
    request_id   text,
    at           timestamptz NOT NULL DEFAULT now(),
    redacted_at  timestamptz                                 -- set by worker erasure (reason replaced)
);
CREATE INDEX record_override_worker_idx ON record_override (worker_id, at DESC);
CREATE INDEX record_override_entity_idx ON record_override (entity, entity_id, at DESC);
CREATE INDEX record_override_region_idx ON record_override (region_id, at DESC);

CREATE FUNCTION record_override_immutable() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'UPDATE' AND current_setting('app.record_override_erase', true) = 'on'
       AND NEW.id = OLD.id AND NEW.entity = OLD.entity AND NEW.entity_id = OLD.entity_id AND NEW.worker_id = OLD.worker_id
       AND NEW.fields = OLD.fields AND NEW.at = OLD.at AND NEW.actor_id = OLD.actor_id THEN
        RETURN NEW;   -- erasure redacts the free-text reason, nothing else
    END IF;
    RAISE EXCEPTION 'record_override is append-only (% not allowed)', TG_OP USING ERRCODE = 'insufficient_privilege';
END
$$;
CREATE TRIGGER record_override_no_update_delete BEFORE UPDATE OR DELETE ON record_override FOR EACH ROW EXECUTE FUNCTION record_override_immutable();
CREATE TRIGGER record_override_no_truncate BEFORE TRUNCATE ON record_override FOR EACH STATEMENT EXECUTE FUNCTION record_override_immutable();

-- erasure: the app has no UPDATE privilege; this owner-run function replaces the reasons of one worker's overrides
CREATE FUNCTION record_override_erase(p_worker uuid) RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS
$$
DECLARE n integer;
BEGIN
    PERFORM set_config('app.record_override_erase', 'on', true);
    UPDATE record_override SET reason = 'redacted: worker erased', redacted_at = now() WHERE worker_id = p_worker AND redacted_at IS NULL;
    GET DIAGNOSTICS n = ROW_COUNT;
    PERFORM set_config('app.record_override_erase', 'off', true);
    RETURN n;
END
$$;
REVOKE ALL ON FUNCTION record_override_erase(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION record_override_erase(uuid) TO bocw_app;

-- append-only for the app: default privileges (V8) would add UPDATE, so grant explicitly and revoke the rest
GRANT SELECT, INSERT ON record_override TO bocw_app;
REVOKE UPDATE, DELETE, TRUNCATE ON record_override FROM bocw_app;

-- region scoped like the worker; workers and field techs never read it
ALTER TABLE record_override ENABLE ROW LEVEL SECURITY;
ALTER TABLE record_override FORCE ROW LEVEL SECURITY;
CREATE POLICY record_override_read ON record_override FOR SELECT
    USING (app.current_role_name() IN ('super_admin', 'system', 'state_admin', 'district_coordinator') AND app.region_visible(region_id));
CREATE POLICY record_override_insert ON record_override FOR INSERT
    WITH CHECK (app.current_role_name() IN ('super_admin', 'system', 'state_admin', 'district_coordinator') AND app.region_visible(region_id));
-- the erase function runs as the owner (FORCE RLS applies to it too): it may update rows in any region under the system context
CREATE POLICY record_override_erase ON record_override FOR UPDATE
    USING (current_setting('app.record_override_erase', true) = 'on') WITH CHECK (current_setting('app.record_override_erase', true) = 'on');

-- ---------------------------------------------------------------- sync_op: offline creates
-- a create whose entity id already exists answers 'duplicate'; remembered like the other outcomes
ALTER TABLE sync_op DROP CONSTRAINT IF EXISTS sync_op_status_check;
ALTER TABLE sync_op ADD CONSTRAINT sync_op_status_check CHECK (status IN ('pending', 'applied', 'conflict', 'rejected', 'duplicate'));
