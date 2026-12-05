-- V4: field capture evidence. PII that arrives from OCR/ASR is stored only in *_enc columns;
-- the jsonb columns hold non-personal structure (field keys, confidences, boxes).

CREATE TABLE capture_bundle (
    id                uuid PRIMARY KEY,                   -- client-generated UUIDv7 (idempotency key)
    tech_id           uuid NOT NULL REFERENCES field_tech (id),
    device_id         uuid NOT NULL REFERENCES device (id),
    shift_id          uuid REFERENCES shift (id),
    worker_id         uuid REFERENCES worker (id),
    region_id         uuid REFERENCES region (id),        -- extra: RLS scope (tech's region at capture)
    captured_at       timestamptz NOT NULL,
    received_at       timestamptz,
    lat               double precision,
    lng               double precision,
    gps_accuracy_m    real,
    payload_hash      bytea NOT NULL,
    signature         bytea NOT NULL,
    sig_verified      boolean,
    review_status     text NOT NULL CHECK (review_status IN ('pending', 'auto_ok', 'needs_review', 'accepted')),
    processing_status text NOT NULL DEFAULT 'pending'
                      CHECK (processing_status IN ('pending', 'processing', 'done', 'failed')),   -- extra
    manifest          jsonb,                              -- extra: [{kind, object_key, sha256, bytes}]
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    created_by        uuid,
    version           integer     NOT NULL DEFAULT 1,
    deleted_at        timestamptz,
    deleted_reason    text
);
CREATE INDEX capture_bundle_tech_idx ON capture_bundle (tech_id, captured_at DESC);
CREATE INDEX capture_bundle_device_idx ON capture_bundle (device_id);
CREATE INDEX capture_bundle_shift_idx ON capture_bundle (shift_id);
CREATE INDEX capture_bundle_worker_idx ON capture_bundle (worker_id);
CREATE INDEX capture_bundle_region_idx ON capture_bundle (region_id);
CREATE INDEX capture_bundle_review_idx ON capture_bundle (review_status) WHERE review_status = 'needs_review';

ALTER TABLE enrollment
    ADD CONSTRAINT enrollment_capture_bundle_fk FOREIGN KEY (capture_bundle_id) REFERENCES capture_bundle (id);

CREATE TABLE document_scan (
    id              uuid PRIMARY KEY,
    bundle_id       uuid NOT NULL REFERENCES capture_bundle (id),
    doc_type        text NOT NULL,
    page            smallint,                              -- extra
    template        text,                                  -- extra: e.g. ts_form_xxvii
    object_key      text NOT NULL,
    content_sha256  bytea,                                 -- extra
    ocr_engine      text,
    ocr_status      text NOT NULL DEFAULT 'pending' CHECK (ocr_status IN ('pending', 'done', 'failed', 'skipped')),  -- extra
    ocr_raw         jsonb,                                 -- non-personal: per field_key confidence + bbox
    ocr_raw_enc     bytea,                                 -- extra: full OCR payload incl. values, encrypted
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    created_by      uuid,
    version         integer     NOT NULL DEFAULT 1,
    deleted_at      timestamptz,
    deleted_reason  text
);
CREATE INDEX document_scan_bundle_idx ON document_scan (bundle_id);

CREATE TABLE voice_note (
    id                   uuid PRIMARY KEY,
    bundle_id            uuid NOT NULL REFERENCES capture_bundle (id),
    audio_object_key     text NOT NULL,
    content_sha256       bytea,                            -- extra
    duration_s           real,
    detected_language    text,
    asr_engine           text,                             -- extra
    asr_status           text NOT NULL DEFAULT 'pending' CHECK (asr_status IN ('pending', 'done', 'failed', 'skipped')),  -- extra
    transcript_orig_enc  bytea,
    transcript_en_enc    bytea,
    asr_confidence       real,
    extracted_facts      jsonb,                            -- non-personal: fact types + confidences
    extracted_facts_enc  bytea,                            -- extra: facts with values, encrypted
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    created_by           uuid,
    version              integer     NOT NULL DEFAULT 1,
    deleted_at           timestamptz,
    deleted_reason       text
);
CREATE INDEX voice_note_bundle_idx ON voice_note (bundle_id);

CREATE TABLE field_value (
    id            uuid PRIMARY KEY,
    bundle_id     uuid NOT NULL REFERENCES capture_bundle (id),
    field_key     text NOT NULL,
    value_enc     bytea,
    value_en_enc  bytea,                                   -- extra: English transliteration/translation
    script        text CHECK (script IN ('te', 'en', 'mixed')),   -- extra
    bbox          jsonb,                                   -- extra: [x0,y0,x1,y1]
    source        text NOT NULL CHECK (source IN ('ocr', 'voice', 'typed', 'corrected')),
    confidence    real,
    confirmed_by  uuid,
    confirmed_at  timestamptz,                             -- extra
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    created_by    uuid,
    version       integer     NOT NULL DEFAULT 1,
    deleted_at    timestamptz,
    deleted_reason text
);
CREATE UNIQUE INDEX field_value_bundle_key_source_uq ON field_value (bundle_id, field_key, source);
CREATE INDEX field_value_bundle_idx ON field_value (bundle_id);
