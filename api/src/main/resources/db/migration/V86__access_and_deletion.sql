-- V86: one sign-in for everybody (a mobile number), roles and people an admin manages on the web, and deleting in two steps.
--  * access_role: what a member of staff may do. Four are built in; an admin adds others from the web. The base decides which records are in
--    reach (row security knows the base only), the permissions decide what may be done with them.
--  * staff_login: a member of staff signs in with a code to their mobile AND a six-digit PIN. The first PIN can only be made while an admin has
--    opened the set-up, so a number alone is never enough.
--  * hiding a worker (soft delete) can be undone; erasing one needs the worker, a field tech and an admin.

-- ---------------------------------------------------------------- roles
CREATE TABLE access_role (
    id             uuid PRIMARY KEY,
    name           text        NOT NULL CHECK (length(name) BETWEEN 2 AND 60),
    base_role      text        NOT NULL CHECK (base_role IN ('super_admin', 'state_admin', 'district_coordinator', 'field_tech')),
    perms          text[]      NOT NULL DEFAULT '{}',
    built_in       boolean     NOT NULL DEFAULT false,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text
);
CREATE UNIQUE INDEX access_role_name_uq ON access_role (lower(name)) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX access_role_built_in_uq ON access_role (base_role) WHERE built_in;
CREATE TRIGGER access_role_touch BEFORE UPDATE ON access_role FOR EACH ROW EXECUTE FUNCTION touch_updated_at();
-- the permissions of the built-in ones live in RolePermissions.kt and are never read from here
INSERT INTO access_role (id, name, base_role, built_in) VALUES
    ('0a000000-0000-4000-8000-000000000001', 'Admin', 'super_admin', true),
    ('0a000000-0000-4000-8000-000000000002', 'State office', 'state_admin', true),
    ('0a000000-0000-4000-8000-000000000003', 'District office', 'district_coordinator', true),
    ('0a000000-0000-4000-8000-000000000004', 'Field tech', 'field_tech', true);

ALTER TABLE field_tech ADD COLUMN role_id uuid REFERENCES access_role (id);        -- null: the built-in one
ALTER TABLE admin_user ADD COLUMN role_id uuid REFERENCES access_role (id);

-- ---------------------------------------------------------------- office staff get a mobile too
ALTER TABLE admin_user ALTER COLUMN email DROP NOT NULL;
ALTER TABLE admin_user ADD COLUMN phone_enc bytea, ADD COLUMN phone_bidx bytea;
ALTER TABLE admin_user ADD CONSTRAINT admin_user_reachable CHECK (email IS NOT NULL OR phone_bidx IS NOT NULL);
CREATE UNIQUE INDEX admin_user_phone_uq ON admin_user (phone_bidx) WHERE phone_bidx IS NOT NULL AND deleted_at IS NULL AND status = 'active';
ALTER TABLE data_key DROP CONSTRAINT IF EXISTS data_key_owner_type_check;
ALTER TABLE data_key ADD CONSTRAINT data_key_owner_type_check
    CHECK (owner_type IN ('worker', 'dependant', 'nominee', 'field_tech', 'system', 'bundle', 'admin_user'));

-- ---------------------------------------------------------------- the PIN that goes with a staff mobile. Keyed hashes only, so no row security.
CREATE TABLE staff_login (
    phone_bidx      bytea       PRIMARY KEY CHECK (length(phone_bidx) = 32),
    pin_hash        text,                                    -- null: not made yet
    failed_attempts integer     NOT NULL DEFAULT 0,
    locked_until    timestamptz,
    setup_until     timestamptz,                             -- an admin opened the set-up: a (new) PIN may be made until then
    set_at          timestamptz,
    opened_by       uuid,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now()
);
GRANT DELETE ON staff_login TO bocw_app;

-- after a right code, until the PIN. Same idea as worker_choice.
CREATE TABLE staff_ticket (
    ticket_hash bytea       PRIMARY KEY CHECK (length(ticket_hash) = 32),
    phone_bidx  bytea       NOT NULL,
    app         text        NOT NULL CHECK (app IN ('field', 'office')),
    makes_pin   boolean     NOT NULL,
    attempts    integer     NOT NULL DEFAULT 0,
    expires_at  timestamptz NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);
GRANT DELETE ON staff_ticket TO bocw_app;

-- ---------------------------------------------------------------- hiding a worker, and bringing them back
ALTER TABLE worker ADD COLUMN hidden_by uuid, ADD COLUMN hidden_by_role text;
CREATE INDEX worker_hidden_idx ON worker (deleted_at DESC) WHERE deleted_at IS NOT NULL;

-- ---------------------------------------------------------------- deleting for good: worker, field tech, admin
CREATE TABLE erase_request (
    id                  uuid PRIMARY KEY,
    worker_id           uuid        NOT NULL REFERENCES worker (id),
    status              text        NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'cancelled', 'done')),
    asked_by            uuid        NOT NULL,
    asked_by_role       text        NOT NULL,
    reason              text,                                -- wiped when the request ends
    worker_confirmed_at timestamptz,
    tech_id             uuid        REFERENCES field_tech (id),
    tech_confirmed_at   timestamptz,
    admin_id            uuid        REFERENCES admin_user (id),
    ended_at            timestamptz,
    expires_at          timestamptz NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    version             integer     NOT NULL DEFAULT 1,
    CHECK ((tech_id IS NULL) = (tech_confirmed_at IS NULL)),
    -- the rule itself, where no code can forget it
    CONSTRAINT erase_request_three_checks CHECK (status <> 'done' OR (worker_confirmed_at IS NOT NULL AND tech_confirmed_at IS NOT NULL AND admin_id IS NOT NULL))
);
CREATE UNIQUE INDEX erase_request_open_uq ON erase_request (worker_id) WHERE status = 'open';
CREATE INDEX erase_request_status_idx ON erase_request (status, created_at);
CREATE TRIGGER erase_request_touch BEFORE UPDATE ON erase_request FOR EACH ROW EXECUTE FUNCTION touch_updated_at();
ALTER TABLE erase_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE erase_request FORCE ROW LEVEL SECURITY;
CREATE POLICY erase_request_via_worker ON erase_request
    USING (EXISTS (SELECT 1 FROM worker w WHERE w.id = erase_request.worker_id))
    WITH CHECK (EXISTS (SELECT 1 FROM worker w WHERE w.id = erase_request.worker_id));

-- the database refuses to destroy a worker's keys unless the three checks are there, whatever the application does
CREATE FUNCTION worker_key_needs_three_checks() RETURNS trigger LANGUAGE plpgsql AS
$$
DECLARE
    v_role    text := coalesce(current_setting('app.role', true), '');
    v_missing boolean;
BEGIN
    IF OLD.owner_type = 'worker' AND OLD.destroyed_at IS NULL AND NEW.destroyed_at IS NOT NULL THEN
        PERFORM set_config('app.role', 'system', true);      -- keys are destroyed outside any caller's row security: look at every row
        v_missing := EXISTS (SELECT 1 FROM worker w WHERE w.id = OLD.owner_id)
                 AND NOT EXISTS (SELECT 1 FROM erase_request e WHERE e.worker_id = OLD.owner_id AND e.status = 'done');
        PERFORM set_config('app.role', v_role, true);
        IF v_missing THEN
            RAISE EXCEPTION 'erasing a worker needs the worker, a field tech and an admin' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER data_key_three_checks BEFORE UPDATE ON data_key FOR EACH ROW EXECUTE FUNCTION worker_key_needs_three_checks();
