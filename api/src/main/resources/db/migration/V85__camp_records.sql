-- V85: the NGO's own camp records (who came to which camp, and what became of the labour card), imported from its workbook on the server
-- (org.bocw.platform.records), and the sign-ins that need: several workers on one mobile, and workers without one.

-- ---------------------------------------------------------------- one mobile, several workers
-- A family or a gang often gives one number. Only workers marked phone_shared may repeat a number; everybody else still cannot.
-- A code sent to a shared number is not enough to sign in: the server also asks for the last digits of the worker's own card.
ALTER TABLE worker DROP CONSTRAINT worker_phone_bidx_key;
ALTER TABLE worker ADD COLUMN phone_shared boolean NOT NULL DEFAULT false;
CREATE UNIQUE INDEX worker_phone_own_uq ON worker (phone_bidx) WHERE NOT phone_shared;
CREATE INDEX worker_phone_shared_idx ON worker (phone_bidx) WHERE phone_shared;

-- ---------------------------------------------------------------- the record
CREATE TABLE camp_record (
    id                  uuid PRIMARY KEY,
    worker_id           uuid        NOT NULL UNIQUE REFERENCES worker (id),
    registration_no_enc bytea,                               -- the board's number, under the worker's key
    registration_bidx   bytea,
    receipt_no_enc      bytea,
    village_enc         bytea,
    card_status         text        NOT NULL CHECK (card_status IN ('approved', 'renewal', 'waiting', 'not_approved', 'rejected')),
    card_received       text        NOT NULL CHECK (card_received IN ('yes', 'no', 'unknown')),   -- unknown: the sheet was left blank
    is_renewal          boolean     NOT NULL DEFAULT false,
    has_eshram          boolean,
    has_pmsby           boolean,
    health_screened     boolean,
    needs_check         text[]      NOT NULL DEFAULT '{}',   -- registration_clash, maybe_twice, registration_odd
    person_key          bytea,                               -- keyed hash of the name with the mobile, receipt or camp: finds the person again
    source_mark         bytea       NOT NULL,                -- keyed hash of what was imported: an unchanged line is left alone
    imported_at         timestamptz NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    created_by          uuid,
    version             integer     NOT NULL DEFAULT 1,
    deleted_at          timestamptz,
    deleted_reason      text
);
CREATE UNIQUE INDEX camp_record_registration_uq ON camp_record (registration_bidx) WHERE registration_bidx IS NOT NULL AND deleted_at IS NULL;
CREATE INDEX camp_record_person_idx ON camp_record (person_key);
CREATE INDEX camp_record_status_idx ON camp_record (card_status, id) WHERE deleted_at IS NULL;

CREATE TABLE camp_visit (
    id           uuid PRIMARY KEY,
    worker_id    uuid        NOT NULL REFERENCES worker (id),
    camp_date    date,                                       -- null: missing or not a possible date in the sheet
    district     text        NOT NULL,
    mandal       text,
    site         text,
    field_worker text,                                       -- NGO staff who ran the camp
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX camp_visit_worker_idx ON camp_visit (worker_id, camp_date DESC);
GRANT DELETE ON camp_visit TO bocw_app;                      -- replaced as a whole when a line changes, removed by erasure

-- people who were erased here must not come back with the next copy of the sheet. Keyed hashes only.
CREATE TABLE camp_suppressed (
    mark       bytea       PRIMARY KEY CHECK (length(mark) = 32),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TRIGGER camp_record_touch_updated_at BEFORE UPDATE ON camp_record FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

-- ---------------------------------------------------------------- signing in without a mobile, or with a shared one
CREATE TABLE worker_signin_code (
    id         uuid PRIMARY KEY,
    worker_id  uuid        NOT NULL REFERENCES worker (id),
    code_hash  bytea       NOT NULL UNIQUE,                  -- keyed hash, never the code
    expires_at timestamptz NOT NULL,
    used_at    timestamptz,
    revoked_at timestamptz,
    created_by uuid        NOT NULL,                         -- the member of staff who handed it over
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX worker_signin_code_worker_idx ON worker_signin_code (worker_id);
GRANT DELETE ON worker_signin_code TO bocw_app;

-- after a right code on a shared number, until the worker has said which record is theirs. Hashes and times only, so no row security.
CREATE TABLE worker_choice (
    ticket_hash bytea       PRIMARY KEY CHECK (length(ticket_hash) = 32),
    phone_bidx  bytea       NOT NULL,
    attempts    integer     NOT NULL DEFAULT 0,
    expires_at  timestamptz NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);
GRANT DELETE ON worker_choice TO bocw_app;

-- ---------------------------------------------------------------- who sees what: exactly those who see the worker
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['camp_record', 'camp_visit', 'worker_signin_code'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format($p$CREATE POLICY %I ON %I
            USING (EXISTS (SELECT 1 FROM worker w WHERE w.id = %I.worker_id))
            WITH CHECK (EXISTS (SELECT 1 FROM worker w WHERE w.id = %I.worker_id))$p$,
            t || '_via_worker', t, t, t);
    END LOOP;
END
$$;

-- ---------------------------------------------------------------- the import does not fill phones
-- Field techs' phones keep a copy of their region from change_log. Thousands of imported people do not belong on every phone: a tech looks
-- one up when needed, and that look is logged. The importer sets app.quiet_changes for its own transactions.
CREATE OR REPLACE FUNCTION log_change() RETURNS trigger LANGUAGE plpgsql AS
$$
DECLARE
    rec      jsonb := to_jsonb(NEW);
    v_region uuid;
BEGIN
    IF current_setting('app.quiet_changes', true) = 'on' THEN
        RETURN NULL;
    END IF;
    IF TG_TABLE_NAME IN ('worker', 'site') THEN
        v_region := (rec ->> 'region_id')::uuid;
    ELSIF TG_TABLE_NAME IN ('scheme', 'scheme_rule') THEN
        v_region := NULL;
    ELSE
        SELECT w.region_id INTO v_region FROM worker w WHERE w.id = (rec ->> 'worker_id')::uuid;
    END IF;
    INSERT INTO change_log (entity, entity_id, region_id, op, version)
    VALUES (TG_TABLE_NAME, (rec ->> 'id')::uuid, v_region, lower(TG_OP), (rec ->> 'version')::int);
    RETURN NULL;
END
$$;
