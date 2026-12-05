-- V9: identity module support tables (refresh tokens, field-tech enrolment codes, device login challenges).
-- All three are ephemeral/credential tables: exception to the common columns (no version/deleted_*).

CREATE TABLE refresh_token (
    id             uuid PRIMARY KEY,
    family_id      uuid        NOT NULL,                 -- one login = one family; reuse of a rotated token revokes the family
    subject_kind   text        NOT NULL CHECK (subject_kind IN ('worker', 'field_tech', 'admin')),
    subject_id     uuid        NOT NULL,
    device_id      uuid        REFERENCES device (id),   -- field techs: token dies with the device
    token_hash     bytea       NOT NULL UNIQUE,          -- SHA-256 of the opaque token; the token itself is never stored
    issued_at      timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL,
    used_at        timestamptz,                          -- set when rotated
    replaced_by    uuid,
    revoked_at     timestamptz,
    revoked_reason text
);
CREATE INDEX refresh_token_family_idx ON refresh_token (family_id);
CREATE INDEX refresh_token_subject_idx ON refresh_token (subject_kind, subject_id);
CREATE INDEX refresh_token_device_idx ON refresh_token (device_id) WHERE device_id IS NOT NULL;

CREATE TABLE tech_enrollment_code (
    id              uuid PRIMARY KEY,
    tech_id         uuid        NOT NULL REFERENCES field_tech (id),
    code_hash       bytea       NOT NULL,                -- keyed hash, never the code
    expires_at      timestamptz NOT NULL,
    failed_attempts integer     NOT NULL DEFAULT 0,
    max_attempts    integer     NOT NULL DEFAULT 5,
    used_at         timestamptz,
    revoked_at      timestamptz,
    created_by      uuid,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX tech_enrollment_code_tech_idx ON tech_enrollment_code (tech_id, created_at DESC);

CREATE TABLE device_login_challenge (
    id         uuid PRIMARY KEY,
    tech_id    uuid        NOT NULL REFERENCES field_tech (id),
    nonce      bytea       NOT NULL,
    expires_at timestamptz NOT NULL,
    used_at    timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX device_login_challenge_expiry_idx ON device_login_challenge (expires_at);

GRANT DELETE ON device_login_challenge, refresh_token TO bocw_app;   -- housekeeping of expired rows
