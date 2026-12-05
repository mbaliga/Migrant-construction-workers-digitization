-- V6: offline sync change feed + conflict review, analytics schema stub, generic triggers.

-- Append-only feed: exception to the common columns.
-- cursor is a monotonically increasing identity. Concurrent transactions can commit out of cursor order, so
-- readers must only serve rows with txid < pg_snapshot_xmin(pg_current_snapshot()) (see docs/DECISIONS.md).
CREATE TABLE change_log (
    cursor      bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entity      text NOT NULL,
    entity_id   uuid NOT NULL,
    region_id   uuid,
    op          text NOT NULL CHECK (op IN ('insert', 'update')),    -- soft delete is an update
    version     integer,
    txid        xid8 NOT NULL DEFAULT pg_current_xact_id(),
    changed_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX change_log_region_cursor_idx ON change_log (region_id, cursor);

CREATE TABLE conflict_review (
    id               uuid PRIMARY KEY,
    entity           text NOT NULL,
    entity_id        uuid NOT NULL,
    region_id        uuid,
    tech_id          uuid REFERENCES field_tech (id),
    device_id        uuid REFERENCES device (id),
    base_version     integer,                            -- version the client edited
    server_version   integer,                            -- version found on the server
    client_payload_enc bytea,                            -- rejected client write, encrypted
    status           text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'resolved_client', 'resolved_server', 'dismissed')),
    resolved_by      uuid,
    resolved_at      timestamptz,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    created_by       uuid,
    version          integer     NOT NULL DEFAULT 1,
    deleted_at       timestamptz,
    deleted_reason   text
);
CREATE INDEX conflict_review_region_idx ON conflict_review (region_id, status);
CREATE INDEX conflict_review_entity_idx ON conflict_review (entity, entity_id);

CREATE FUNCTION log_change() RETURNS trigger LANGUAGE plpgsql AS
$$
DECLARE
    rec      jsonb := to_jsonb(NEW);
    v_region uuid;
BEGIN
    IF TG_TABLE_NAME = 'worker' THEN
        v_region := (rec ->> 'region_id')::uuid;
    ELSE
        SELECT w.region_id INTO v_region FROM worker w WHERE w.id = (rec ->> 'worker_id')::uuid;
    END IF;
    INSERT INTO change_log (entity, entity_id, region_id, op, version)
    VALUES (TG_TABLE_NAME, (rec ->> 'id')::uuid, v_region, lower(TG_OP), (rec ->> 'version')::int);
    RETURN NULL;
END
$$;

CREATE TRIGGER worker_change_log     AFTER INSERT OR UPDATE ON worker     FOR EACH ROW EXECUTE FUNCTION log_change();
CREATE TRIGGER dependant_change_log  AFTER INSERT OR UPDATE ON dependant  FOR EACH ROW EXECUTE FUNCTION log_change();
CREATE TRIGGER nominee_change_log    AFTER INSERT OR UPDATE ON nominee    FOR EACH ROW EXECUTE FUNCTION log_change();
CREATE TRIGGER enrollment_change_log AFTER INSERT OR UPDATE ON enrollment FOR EACH ROW EXECUTE FUNCTION log_change();
CREATE TRIGGER consent_change_log    AFTER INSERT OR UPDATE ON consent    FOR EACH ROW EXECUTE FUNCTION log_change();
CREATE TRIGGER claim_change_log      AFTER INSERT OR UPDATE ON claim      FOR EACH ROW EXECUTE FUNCTION log_change();

-- updated_at maintenance for every table that has the column
DO $$
DECLARE t text;
BEGIN
    FOR t IN
        SELECT c.table_name FROM information_schema.columns c
        JOIN information_schema.tables tb ON tb.table_schema = c.table_schema AND tb.table_name = c.table_name
        WHERE c.table_schema = 'public' AND c.column_name = 'updated_at' AND tb.table_type = 'BASE TABLE'
    LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE ON %I FOR EACH ROW EXECUTE FUNCTION touch_updated_at()',
                       t || '_touch_updated_at', t);
    END LOOP;
END
$$;

-- Analytics: de-identified views are added by the analytics milestone (this is the stub).
CREATE SCHEMA analytics;
COMMENT ON SCHEMA analytics IS 'De-identified, aggregate-only views for the admin AI query endpoint. No personal data.';
GRANT USAGE ON SCHEMA analytics TO bocw_analyst, bocw_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA analytics GRANT SELECT ON TABLES TO bocw_analyst;
