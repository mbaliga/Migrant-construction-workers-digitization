-- V10: fieldops. Append-only log of accepted signed shift events (check-in / check-out). It backs replay protection
-- (unique nonce and unique device timestamp per device) and the "previous event" lookup for impossible-travel detection.
-- Exception to the common columns: append-only log, only created_at (never updated or deleted).
CREATE TABLE shift_event (
    id             uuid PRIMARY KEY,
    shift_id       uuid        NOT NULL REFERENCES shift (id),
    tech_id        uuid        NOT NULL REFERENCES field_tech (id),
    device_id      uuid        NOT NULL REFERENCES device (id),
    region_id      uuid        NOT NULL REFERENCES region (id),
    site_id        uuid        NOT NULL REFERENCES site (id),
    kind           text        NOT NULL CHECK (kind IN ('check_in', 'check_out')),
    nonce          text        NOT NULL,
    device_at      timestamptz NOT NULL,          -- device clock, as signed
    received_at    timestamptz NOT NULL,          -- server clock
    lat            double precision NOT NULL,
    lng            double precision NOT NULL,
    accuracy_m     real        NOT NULL,
    in_geofence    boolean,                       -- NULL = site has no geofence
    integrity_flags text[]     NOT NULL DEFAULT '{}',
    payload_sha256 bytea       NOT NULL,          -- SHA-256 of the canonical payload bytes (idempotent retry check)
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT shift_event_nonce_uq UNIQUE (device_id, nonce),
    CONSTRAINT shift_event_device_at_uq UNIQUE (device_id, device_at)
);
CREATE INDEX shift_event_tech_time_idx ON shift_event (tech_id, device_at DESC);
CREATE INDEX shift_event_shift_idx ON shift_event (shift_id);

-- one open shift per tech, enforced by the database (double check-in race)
CREATE UNIQUE INDEX shift_one_open_per_tech_uq ON shift (tech_id) WHERE check_out_at IS NULL AND deleted_at IS NULL;

ALTER TABLE shift_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE shift_event FORCE ROW LEVEL SECURITY;
CREATE POLICY shift_event_region ON shift_event
    USING (app.region_visible(region_id)) WITH CHECK (app.region_visible(region_id));

GRANT SELECT, INSERT ON shift_event TO bocw_app;
REVOKE UPDATE, DELETE, TRUNCATE ON shift_event FROM bocw_app;
