-- V20: capture pipeline (milestone 5). Append-only history: the earlier migrations are untouched.

-- Per-bundle data keys: field values captured before the worker row exists are encrypted under the BUNDLE's key
-- (purpose 'bundle', or 'social_category' for item 2) and re-encrypted under the worker's keys when the worker is attached.
ALTER TABLE data_key DROP CONSTRAINT IF EXISTS data_key_owner_type_check;
ALTER TABLE data_key ADD CONSTRAINT data_key_owner_type_check
    CHECK (owner_type IN ('worker', 'dependant', 'nominee', 'field_tech', 'system', 'bundle'));
ALTER TABLE data_key DROP CONSTRAINT IF EXISTS data_key_purpose_check;
ALTER TABLE data_key ADD CONSTRAINT data_key_purpose_check
    CHECK (purpose IN ('worker_data', 'aadhaar', 'social_category', 'bundle'));

-- Upload tracking: rows exist from POST /v1/bundles on (object key + presigned PUT), the file arrives later.
ALTER TABLE document_scan
    ADD COLUMN upload_status text NOT NULL DEFAULT 'awaiting_upload' CHECK (upload_status IN ('awaiting_upload', 'uploaded')),
    ADD COLUMN content_type  text,
    ADD COLUMN size_bytes    bigint;

ALTER TABLE voice_note
    ADD COLUMN upload_status text NOT NULL DEFAULT 'awaiting_upload' CHECK (upload_status IN ('awaiting_upload', 'uploaded')),
    ADD COLUMN content_type  text,
    ADD COLUMN size_bytes    bigint,
    ADD COLUMN language_hint text;

-- The exact signed envelope (canonical JSON), encrypted, so the device signature stays verifiable later
-- (it holds field values, hence encrypted; capture_bundle.manifest keeps only non-personal file metadata).
ALTER TABLE capture_bundle ADD COLUMN signed_payload_enc bytea;

CREATE INDEX job_status_kind_idx ON job (status, kind);
