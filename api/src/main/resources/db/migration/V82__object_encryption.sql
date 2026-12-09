-- V82: application-level encryption of stored objects and queued object deletion (review rep5 §7 #1-#2).
--  * Every scan, voice note, spoken question and worker-scoped TTS clip is stored ENCRYPTED by the api: a random per-object data key
--    (AES-256-GCM, AAD = object key) seals the bytes; that object key is itself encrypted (FieldCipher) under the owning worker's
--    worker_data key, or the bundle's key while the bundle has no worker, and kept in `content_dek_enc` of the row.
--    Attaching a worker re-encrypts only `content_dek_enc` (the object is not rewritten); destroying the worker's (or bundle's)
--    keys makes the object unreadable even before, or without, its deletion.
--  * Phones and the ml-worker upload plaintext only to `incoming/<final key>`; the api seals it and deletes the staging copy.
--  * job kind object_delete: deletions after erasure are queued in the same transaction and retried with backoff.
--  Public TTS clips (catalog phrases with non-PII parameters) stay plaintext and shared. Rows uploaded before V82 have no
--  `content_dek_enc`; the api refuses to serve them (TODO-PRODUCTION: one-off re-encryption).

ALTER TABLE document_scan ADD COLUMN content_dek_enc bytea;
ALTER TABLE voice_note    ADD COLUMN content_dek_enc bytea;
ALTER TABLE voice_query   ADD COLUMN content_dek_enc bytea;
ALTER TABLE tts_clip      ADD COLUMN content_dek_enc bytea;

COMMENT ON COLUMN document_scan.content_dek_enc IS 'per-object AES key of the encrypted scan object, FieldCipher-encrypted under the worker (or bundle) key';
COMMENT ON COLUMN voice_note.content_dek_enc    IS 'per-object AES key of the encrypted audio object, FieldCipher-encrypted under the worker (or bundle) key';
COMMENT ON COLUMN voice_query.content_dek_enc   IS 'per-object AES key of the encrypted question audio, under the worker key; nulled once transcribed';
COMMENT ON COLUMN tts_clip.content_dek_enc      IS 'worker clips only: per-object AES key of the encrypted audio, under the worker key';

-- a ready worker clip must be encrypted (public clips are never encrypted); NOT VALID: clips rendered before V82 are left as they are
ALTER TABLE tts_clip ADD CONSTRAINT tts_clip_worker_encrypted_ck
    CHECK (scope = 'public' OR status <> 'ready' OR content_dek_enc IS NOT NULL) NOT VALID;
ALTER TABLE tts_clip ADD CONSTRAINT tts_clip_public_plain_ck CHECK (scope = 'worker' OR content_dek_enc IS NULL);

ALTER TABLE job DROP CONSTRAINT IF EXISTS job_kind_check;
ALTER TABLE job ADD CONSTRAINT job_kind_check CHECK (kind IN (
    'ocr', 'asr', 'eligibility_recompute', 'notification', 'analytics_rollup',
    'tts', 'asr_query', 'tts_prerender', 'graph_projection', 'object_delete'));
