-- V57: claims (milestone 10). Append-only history: earlier migrations are untouched.

-- Follow-up calls / visits on a claim. The note is free text (can mention people): encrypted under the worker's key.
CREATE TABLE claim_followup (
    id             uuid PRIMARY KEY,
    claim_id       uuid        NOT NULL REFERENCES claim (id),
    worker_id      uuid        NOT NULL REFERENCES worker (id),   -- key owner / RLS anchor
    by_user        uuid        NOT NULL,                          -- admin, tech or worker id of the caller
    by_role        text        NOT NULL,
    at             timestamptz NOT NULL,
    note_enc       bytea,
    outcome        text CHECK (outcome IN ('contacted', 'no_answer', 'documents_requested', 'escalated', 'status_checked', 'other')),
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text
);
CREATE INDEX claim_followup_claim_idx ON claim_followup (claim_id, at DESC);
CREATE TRIGGER claim_followup_touch_updated_at BEFORE UPDATE ON claim_followup FOR EACH ROW EXECUTE FUNCTION touch_updated_at();
ALTER TABLE claim_followup ENABLE ROW LEVEL SECURITY;
ALTER TABLE claim_followup FORCE ROW LEVEL SECURITY;
CREATE POLICY claim_followup_via_worker ON claim_followup
    USING (EXISTS (SELECT 1 FROM worker w WHERE w.id = claim_followup.worker_id))
    WITH CHECK (EXISTS (SELECT 1 FROM worker w WHERE w.id = claim_followup.worker_id));

-- Claims: who changed the status last and why (reopen / rejection reasons are not personal data), plus the eligibility override.
ALTER TABLE claim
    ADD COLUMN status_changed_at timestamptz,
    ADD COLUMN status_reason     text,
    ADD COLUMN override_reason   text;      -- admin override of the 'scheme must be active' rule (audited too)
UPDATE claim SET status_changed_at = created_at WHERE status_changed_at IS NULL;

-- stale list: open claims by filing date
CREATE INDEX claim_open_filed_idx ON claim (filed_on) WHERE status IN ('filed', 'under_review') AND deleted_at IS NULL;

-- At most one OPEN claim per worker and scheme (race-safe; the service answers 409 `claim_exists`).
CREATE UNIQUE INDEX claim_one_open_per_scheme_uq ON claim (worker_id, scheme_id)
    WHERE status IN ('draft', 'filed', 'under_review') AND deleted_at IS NULL;
