-- V5: consent, append-only audit log (monthly partitions), job queue, credentials.

CREATE TABLE consent (
    id             uuid PRIMARY KEY,
    worker_id      uuid NOT NULL REFERENCES worker (id),
    purpose        text NOT NULL,                -- enrollment, benefit_tracking, research
    notice_version text NOT NULL,
    language       text NOT NULL,
    given_at       timestamptz NOT NULL,
    method         text NOT NULL CHECK (method IN ('thumbprint_on_form', 'voice_recorded', 'app_tap')),
    evidence_key   text,
    withdrawn_at   timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text
);
CREATE INDEX consent_worker_idx ON consent (worker_id, purpose);

-- Append-only log: exception to the common columns (no updated_at/version/deleted_*).
-- Hash chain: row_hash = sha256(prev_hash || canonical row fields), computed by AuditService under an advisory lock.
-- Partitioned monthly by "at"; the primary key must include the partition key.
CREATE TABLE audit_log (
    id          bigint GENERATED ALWAYS AS IDENTITY,
    at          timestamptz NOT NULL DEFAULT now(),
    actor_type  text,
    actor_id    uuid,
    actor_role  text,                             -- extra
    action      text,                             -- view, create, update, export, ai_query, ...
    entity      text,
    entity_id   uuid,
    reason      text,
    ip          inet,
    request_id  text,                             -- extra
    detail      jsonb,                            -- extra: non-personal metadata only
    prev_hash   bytea,
    row_hash    bytea,
    PRIMARY KEY (id, at)
) PARTITION BY RANGE (at);

CREATE TABLE audit_log_default PARTITION OF audit_log DEFAULT;

CREATE FUNCTION audit_log_ensure_partition(month_start date) RETURNS void LANGUAGE plpgsql AS
$$
DECLARE
    first_day date := date_trunc('month', month_start)::date;
    part_name text := 'audit_log_' || to_char(first_day, 'YYYY_MM');
BEGIN
    IF to_regclass(part_name) IS NULL THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF audit_log FOR VALUES FROM (%L) TO (%L)',
                       part_name, first_day, (first_day + interval '1 month')::date);
        EXECUTE format('REVOKE UPDATE, DELETE, TRUNCATE ON %I FROM bocw_app', part_name);
    END IF;
END
$$;

DO $$
DECLARE m date := date '2026-01-01';
BEGIN
    WHILE m < date '2029-01-01' LOOP
        PERFORM audit_log_ensure_partition(m);
        m := (m + interval '1 month')::date;
    END LOOP;
END
$$;

CREATE INDEX audit_log_entity_idx ON audit_log (entity, entity_id, at DESC);
CREATE INDEX audit_log_actor_idx ON audit_log (actor_id, at DESC);
CREATE INDEX audit_log_at_idx ON audit_log (at DESC);

CREATE FUNCTION audit_log_immutable() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'audit_log is append-only (% not allowed)', TG_OP USING ERRCODE = 'insufficient_privilege';
END
$$;

CREATE TRIGGER audit_log_no_update_delete
    BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION audit_log_immutable();
CREATE TRIGGER audit_log_no_truncate
    BEFORE TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION audit_log_immutable();

-- Job queue (claimed with FOR UPDATE SKIP LOCKED). Transient: exception to the common columns.
CREATE TABLE job (
    id           uuid PRIMARY KEY,
    kind         text NOT NULL CHECK (kind IN ('ocr', 'asr', 'eligibility_recompute', 'notification', 'analytics_rollup')),
    status       text NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'running', 'done', 'failed', 'dead')),
    bundle_id    uuid REFERENCES capture_bundle (id),    -- extra: ocr/asr jobs
    payload      jsonb NOT NULL DEFAULT '{}'::jsonb,
    dedupe_key   text,                                   -- extra: coalesces e.g. recompute per worker
    run_after    timestamptz NOT NULL DEFAULT now(),
    attempts     integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL DEFAULT 5,
    locked_by    text,
    locked_until timestamptz,
    last_error   text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    version      integer     NOT NULL DEFAULT 1
);
-- claim: WHERE status='queued' AND run_after <= now() ORDER BY run_after FOR UPDATE SKIP LOCKED
CREATE INDEX job_claim_idx ON job (kind, run_after) WHERE status = 'queued';
-- reaper: running jobs whose lock expired
CREATE INDEX job_lock_expiry_idx ON job (locked_until) WHERE status = 'running';
CREATE UNIQUE INDEX job_dedupe_uq ON job (kind, dedupe_key) WHERE dedupe_key IS NOT NULL AND status IN ('queued', 'running');
CREATE INDEX job_bundle_idx ON job (bundle_id);

-- Credentials
CREATE TABLE worker_pin (
    id              uuid PRIMARY KEY,
    worker_id       uuid NOT NULL UNIQUE REFERENCES worker (id),
    pin_hash        text NOT NULL,                       -- salted slow hash (never the PIN)
    failed_attempts integer NOT NULL DEFAULT 0,
    locked_until    timestamptz,
    set_at          timestamptz NOT NULL DEFAULT now(),
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    created_by      uuid,
    version         integer     NOT NULL DEFAULT 1,
    deleted_at      timestamptz,
    deleted_reason  text
);

-- Ephemeral: exception to the common columns.
CREATE TABLE otp_challenge (
    id           uuid PRIMARY KEY,
    phone_bidx   bytea NOT NULL,                         -- blind index, never the phone number
    purpose      text NOT NULL DEFAULT 'login',
    code_hash    bytea NOT NULL,
    expires_at   timestamptz NOT NULL,
    attempts     integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL DEFAULT 5,
    consumed_at  timestamptz,
    ip           inet,
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX otp_challenge_phone_idx ON otp_challenge (phone_bidx, created_at DESC);
CREATE INDEX otp_challenge_expiry_idx ON otp_challenge (expires_at);

-- Back-office users for the OIDC-ready admin login. Roles: super_admin, state_admin, district_coordinator.
CREATE TABLE admin_user (
    id             uuid PRIMARY KEY,
    email          text NOT NULL,
    display_name   text,
    role           text NOT NULL CHECK (role IN ('super_admin', 'state_admin', 'district_coordinator')),
    region_ids     uuid[] NOT NULL DEFAULT '{}',
    oidc_subject   text UNIQUE,
    perms          text[] NOT NULL DEFAULT '{}',
    status         text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'disabled')),
    last_login_at  timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text
);
CREATE UNIQUE INDEX admin_user_email_uq ON admin_user (lower(email)) WHERE deleted_at IS NULL;
