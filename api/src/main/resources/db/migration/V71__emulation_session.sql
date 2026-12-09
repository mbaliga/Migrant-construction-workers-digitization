-- V71: admin "view as field tech" sessions (docs/APPS_PLAN.md §6.2).
-- A session is read-only, short (its token is the session: <= 10 min, no refresh) and bound to one admin and one tech.
-- Every request made with the session's token is checked against this table (ended or expired = token dead at once).
-- region_id = the tech's assigned region at start (RLS); region_ids = what the token may see (tech regions ∩ admin regions).

CREATE TABLE emulation_session (
    id             uuid PRIMARY KEY,
    admin_id       uuid        NOT NULL REFERENCES admin_user (id),
    admin_role     text        NOT NULL CHECK (admin_role IN ('super_admin', 'state_admin', 'district_coordinator')),
    tech_id        uuid        NOT NULL REFERENCES field_tech (id),
    region_id      uuid        REFERENCES region (id),
    region_ids     uuid[]      NOT NULL DEFAULT '{}',
    reason         text        NOT NULL CHECK (length(btrim(reason)) BETWEEN 10 AND 500),
    scope          text        NOT NULL DEFAULT 'read' CHECK (scope = 'read'),
    started_at     timestamptz NOT NULL,
    expires_at     timestamptz NOT NULL,
    ended_at       timestamptz,
    ended_reason   text        CHECK (ended_reason IN ('admin_ended', 'superseded', 'expired', 'tech_exited')),
    request_id     text,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text,
    CHECK (expires_at > started_at)
);
-- at most one open session per admin (an expired session is closed before a new one starts)
CREATE UNIQUE INDEX emulation_session_open_uq ON emulation_session (admin_id) WHERE ended_at IS NULL;
CREATE INDEX emulation_session_tech_idx ON emulation_session (tech_id, started_at DESC);
CREATE INDEX emulation_session_admin_idx ON emulation_session (admin_id, started_at DESC);
CREATE TRIGGER emulation_session_touch BEFORE UPDATE ON emulation_session FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

GRANT SELECT, INSERT, UPDATE ON emulation_session TO bocw_app;

-- Region-scoped like the tech it is about; an admin always sees their own sessions. Never visible to tech or worker roles.
ALTER TABLE emulation_session ENABLE ROW LEVEL SECURITY;
ALTER TABLE emulation_session FORCE ROW LEVEL SECURITY;
CREATE POLICY emulation_session_scope ON emulation_session
    USING (app.is_privileged()
           OR (app.current_role_name() IN ('state_admin', 'district_coordinator')
               AND (admin_id = app.actor_id() OR app.region_visible(region_id))))
    WITH CHECK (app.is_privileged()
           OR (app.current_role_name() IN ('state_admin', 'district_coordinator') AND admin_id = app.actor_id()));
