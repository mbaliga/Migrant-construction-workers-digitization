-- V55: offline sync (milestone 9). Append-only history: earlier migrations are untouched.
-- (Numbered out of the way of concurrent milestones, like V20 / V30 / V40.)

-- ------------------------------------------------------------------ change feed: gap-safe ordering
-- Readers order by (txid, cursor) and only serve rows with txid < pg_snapshot_xmin(pg_current_snapshot()): see docs/sync.md.
CREATE INDEX change_log_region_txid_idx ON change_log (region_id, txid, cursor);
CREATE INDEX change_log_entity_idx      ON change_log (entity, entity_id, txid, cursor);

-- Reference data (scheme, scheme_rule) has no region: every non-worker role may read those rows. Row visibility of the
-- entity itself is still decided by the entity table's own RLS when the payload is read.
DROP POLICY change_log_read ON change_log;
CREATE POLICY change_log_read ON change_log FOR SELECT USING (
    app.region_visible(region_id)
    OR (region_id IS NULL AND app.current_role_name() IN ('field_tech', 'state_admin', 'district_coordinator'))
);

CREATE OR REPLACE FUNCTION log_change() RETURNS trigger LANGUAGE plpgsql AS
$$
DECLARE
    rec      jsonb := to_jsonb(NEW);
    v_region uuid;
BEGIN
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

CREATE TRIGGER scheme_change_log      AFTER INSERT OR UPDATE ON scheme      FOR EACH ROW EXECUTE FUNCTION log_change();
CREATE TRIGGER scheme_rule_change_log AFTER INSERT OR UPDATE ON scheme_rule FOR EACH ROW EXECUTE FUNCTION log_change();
CREATE TRIGGER site_change_log        AFTER INSERT OR UPDATE ON site        FOR EACH ROW EXECUTE FUNCTION log_change();

-- rows that existed before these triggers must reach a first (snapshot) sync too
INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT 'scheme', id, NULL, 'insert', version FROM scheme;
INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT 'scheme_rule', id, NULL, 'insert', version FROM scheme_rule;
INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT 'site', id, region_id, 'insert', version FROM site;

-- ------------------------------------------------------------------ conflict review
-- client_payload_enc (V6) = proposed patch, encrypted under the worker's data key (worker_id is the key owner).
-- patch_fields = names of the fields only (no values), so lists never need a decryption.
ALTER TABLE conflict_review
    ADD COLUMN worker_id         uuid REFERENCES worker (id),
    ADD COLUMN submitted_by      uuid,
    ADD COLUMN submitted_role    text,
    ADD COLUMN patch_fields      text[] NOT NULL DEFAULT '{}',
    ADD COLUMN op_id             uuid,
    ADD COLUMN resolution        text CHECK (resolution IN ('keep_server', 'apply_client', 'merge')),
    ADD COLUMN resolved_patch_enc bytea;

UPDATE conflict_review SET status = 'resolved' WHERE status <> 'open';
ALTER TABLE conflict_review DROP CONSTRAINT conflict_review_status_check;
ALTER TABLE conflict_review ADD CONSTRAINT conflict_review_status_check CHECK (status IN ('open', 'resolved'));
ALTER TABLE conflict_review ADD CONSTRAINT conflict_review_entity_ck
    CHECK (entity IN ('worker', 'dependant', 'nominee', 'enrollment', 'claim'));
CREATE INDEX conflict_review_open_idx ON conflict_review (created_at) WHERE status = 'open';

-- ------------------------------------------------------------------ idempotent batch push
-- One row per client operation id (UUIDv7). Transient bookkeeping, no personal data (the result holds statuses and versions only):
-- exception to the common columns.
CREATE TABLE sync_op (
    op_id        uuid PRIMARY KEY,
    submitted_by uuid        NOT NULL,
    device_id    uuid,
    entity       text        NOT NULL,
    entity_id    uuid        NOT NULL,
    status       text        NOT NULL CHECK (status IN ('pending', 'applied', 'conflict', 'rejected')),
    result       jsonb,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now()
);
CREATE TRIGGER sync_op_touch_updated_at BEFORE UPDATE ON sync_op FOR EACH ROW EXECUTE FUNCTION touch_updated_at();
ALTER TABLE sync_op ENABLE ROW LEVEL SECURITY;
ALTER TABLE sync_op FORCE ROW LEVEL SECURITY;
CREATE POLICY sync_op_owner ON sync_op
    USING (app.is_privileged() OR submitted_by = app.actor_id()) WITH CHECK (app.is_privileged() OR submitted_by = app.actor_id());
