-- V1: extensions, DB roles, RLS helper functions, places and field team.
-- Flyway runs as the owner role (bocw); the application connects as bocw_app.
-- Every table carries created_at, updated_at, created_by, version, deleted_at, deleted_reason
-- except documented exceptions (tech_daily_metrics, audit_log, change_log, job, otp_challenge, eligibility).

CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- ---------------------------------------------------------------- roles
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bocw_app') THEN
        CREATE ROLE bocw_app LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bocw_analyst') THEN
        CREATE ROLE bocw_analyst NOLOGIN NOSUPERUSER NOBYPASSRLS;
    END IF;
END
$$;
ALTER ROLE bocw_app WITH PASSWORD '${app_db_password}' NOSUPERUSER NOBYPASSRLS;
GRANT bocw_analyst TO bocw_app;   -- lets the app SET LOCAL ROLE bocw_analyst for the AI-query endpoint

-- ---------------------------------------------------------------- RLS helpers
-- Transaction-local settings (set via set_config(..., true)):
--   app.role        super_admin | state_admin | district_coordinator | field_tech | worker | system
--   app.region_ids  comma separated uuids (already expanded to descendants); empty = none
--   app.actor_id    id of the acting principal
--   app.user_id     id of the end user (worker id for worker role)
CREATE SCHEMA IF NOT EXISTS app;
GRANT USAGE ON SCHEMA app TO bocw_app, bocw_analyst;

CREATE FUNCTION app.current_role_name() RETURNS text LANGUAGE sql STABLE AS
$$ SELECT nullif(current_setting('app.role', true), '') $$;

CREATE FUNCTION app.region_ids() RETURNS uuid[] LANGUAGE sql STABLE AS
$$ SELECT coalesce(string_to_array(nullif(current_setting('app.region_ids', true), ''), ',')::uuid[], '{}'::uuid[]) $$;

CREATE FUNCTION app.actor_id() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT nullif(current_setting('app.actor_id', true), '')::uuid $$;

CREATE FUNCTION app.user_id() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT nullif(current_setting('app.user_id', true), '')::uuid $$;

-- 'system' is the role used by background jobs, login and ml-worker result ingestion.
CREATE FUNCTION app.is_privileged() RETURNS boolean LANGUAGE sql STABLE AS
$$ SELECT coalesce(app.current_role_name() IN ('super_admin', 'system'), false) $$;

-- true if the row's region is visible to the current (non-worker) context
CREATE FUNCTION app.region_visible(r uuid) RETURNS boolean LANGUAGE sql STABLE AS
$$ SELECT app.is_privileged()
       OR (coalesce(app.current_role_name() IN ('state_admin', 'district_coordinator', 'field_tech'), false)
           AND r = ANY (app.region_ids())) $$;

GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA app TO bocw_app, bocw_analyst;

CREATE FUNCTION touch_updated_at() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    NEW.updated_at := now();
    RETURN NEW;
END
$$;

-- ---------------------------------------------------------------- places
CREATE TABLE region (
    id            uuid PRIMARY KEY,
    state         text,
    district      text,
    parent_id     uuid REFERENCES region (id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    created_by    uuid,
    version       integer     NOT NULL DEFAULT 1,
    deleted_at    timestamptz,
    deleted_reason text
);
CREATE INDEX region_parent_idx ON region (parent_id);

CREATE TABLE site (
    id            uuid PRIMARY KEY,
    region_id     uuid REFERENCES region (id),
    name          text,
    site_type     text,                          -- construction site, labour camp, naka
    geofence      geography(Polygon, 4326),
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    created_by    uuid,
    version       integer     NOT NULL DEFAULT 1,
    deleted_at    timestamptz,
    deleted_reason text
);
CREATE INDEX site_region_idx ON site (region_id);
CREATE INDEX site_geofence_gix ON site USING gist (geofence);

-- ---------------------------------------------------------------- field team
CREATE TABLE field_tech (
    id                    uuid PRIMARY KEY,
    employee_code         text NOT NULL UNIQUE,
    full_name             text NOT NULL,
    phone_enc             bytea,
    email                 text,
    role                  text NOT NULL CHECK (role IN ('field_tech', 'supervisor', 'coordinator')),
    reports_to            uuid REFERENCES field_tech (id),
    home_district         text,
    assigned_region_id    uuid REFERENCES region (id),
    languages             text[],
    joined_on             date,
    employment_type       text CHECK (employment_type IN ('staff', 'contract', 'volunteer')),
    emergency_contact_enc bytea,
    blood_group           text,
    training_completed    jsonb,
    status                text NOT NULL CHECK (status IN ('active', 'on_leave', 'exited')),
    created_at            timestamptz NOT NULL DEFAULT now(),
    updated_at            timestamptz NOT NULL DEFAULT now(),
    created_by            uuid,
    version               integer     NOT NULL DEFAULT 1,
    deleted_at            timestamptz,
    deleted_reason        text
);
CREATE INDEX field_tech_region_idx ON field_tech (assigned_region_id);
CREATE INDEX field_tech_reports_to_idx ON field_tech (reports_to);

CREATE TABLE device (
    id              uuid PRIMARY KEY,
    tech_id         uuid REFERENCES field_tech (id),
    model           text,
    android_version text,
    public_key      bytea NOT NULL,             -- DER SubjectPublicKeyInfo, ECDSA P-256
    key_algorithm   text  NOT NULL DEFAULT 'ECDSA_P256',   -- extra: allows key-algorithm agility
    enrolled_at     timestamptz,
    last_seen_at    timestamptz,                -- extra
    revoked_at      timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    created_by      uuid,
    version         integer     NOT NULL DEFAULT 1,
    deleted_at      timestamptz,
    deleted_reason  text
);
CREATE INDEX device_tech_idx ON device (tech_id);

CREATE TABLE shift (
    id                 uuid PRIMARY KEY,
    tech_id            uuid NOT NULL REFERENCES field_tech (id),
    site_id            uuid REFERENCES site (id),
    region_id          uuid REFERENCES region (id),   -- extra: denormalised for RLS
    device_id          uuid REFERENCES device (id),   -- extra
    check_in_at        timestamptz NOT NULL,
    check_in_device_at timestamptz,                   -- extra: device clock, for skew check
    check_in_lat       double precision,
    check_in_lng       double precision,
    check_in_accuracy_m real,                         -- extra
    check_in_payload   text,                          -- extra: canonical JSON that was signed
    check_in_sig       bytea NOT NULL,
    check_out_at       timestamptz,
    check_out_device_at timestamptz,                  -- extra
    check_out_lat      double precision,              -- extra
    check_out_lng      double precision,              -- extra
    check_out_accuracy_m real,                        -- extra
    check_out_payload  text,                          -- extra
    check_out_sig      bytea,
    in_geofence        boolean,
    out_geofence       boolean,                       -- extra
    integrity_flags    text[],                        -- mock_location, clock_skew, impossible_travel
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    created_by         uuid,
    version            integer     NOT NULL DEFAULT 1,
    deleted_at         timestamptz,
    deleted_reason     text
);
CREATE INDEX shift_tech_checkin_idx ON shift (tech_id, check_in_at DESC);
CREATE INDEX shift_site_idx ON shift (site_id);
CREATE INDEX shift_region_idx ON shift (region_id);
CREATE INDEX shift_open_idx ON shift (tech_id) WHERE check_out_at IS NULL AND deleted_at IS NULL;

-- Exception to the common columns: derived rollup, only created_at/updated_at.
CREATE TABLE tech_daily_metrics (
    tech_id              uuid NOT NULL REFERENCES field_tech (id),
    day                  date NOT NULL,
    hours_on_site        real,
    enrollments          integer,
    median_capture_min   real,
    fields_corrected_pct real,
    bundles_rejected     integer,
    claims_followed_up   integer,
    km_travelled         real,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tech_id, day)
);

CREATE TABLE performance_review (
    id            uuid PRIMARY KEY,
    tech_id       uuid NOT NULL REFERENCES field_tech (id),
    period_start  date,
    period_end    date,
    reviewer_id   uuid REFERENCES field_tech (id),
    scores        jsonb,
    notes         text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    created_by    uuid,
    version       integer     NOT NULL DEFAULT 1,
    deleted_at    timestamptz,
    deleted_reason text
);
CREATE INDEX performance_review_tech_idx ON performance_review (tech_id);
