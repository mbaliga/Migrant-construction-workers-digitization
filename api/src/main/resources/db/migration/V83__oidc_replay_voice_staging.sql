-- V83: (1) server-issued, single-use OIDC login nonces and a replay register of exchanged id_tokens (review: a client-asserted nonce
-- let a stolen id_token be replayed until exp); (2) a marker for the sweep that removes plaintext staging copies of worker voice audio.

-- POST /v1/auth/admin/oidc/start stores sha256(nonce) + sha256(binding); /oidc consumes the row atomically (DELETE ... RETURNING).
-- No personal data: hashes and times only. Not region-scoped (no RLS); expired rows are purged by CredentialPurgeJob.
CREATE TABLE oidc_login_nonce (
    nonce_hash   bytea       PRIMARY KEY CHECK (length(nonce_hash) = 32),
    binding_hash bytea       NOT NULL CHECK (length(binding_hash) = 32),
    expires_at   timestamptz NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX oidc_login_nonce_expires_idx ON oidc_login_nonce (expires_at);

-- sha256 of the token's `iss` + `jti` (or of the whole token when it has no jti), kept until the token's exp + skew: a repeat is refused.
CREATE TABLE oidc_token_seen (
    token_hash bytea       PRIMARY KEY CHECK (length(token_hash) = 32),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX oidc_token_seen_expires_idx ON oidc_token_seen (expires_at);

GRANT SELECT, INSERT, DELETE ON oidc_login_nonce, oidc_token_seen TO bocw_app;

-- Plaintext staging copies (incoming/...) of worker TTS audio and spoken questions: the sweep deletes them once no presigned PUT can
-- still write there and records when it did (reset when a failed clip is queued again).
ALTER TABLE tts_clip ADD COLUMN staging_cleared_at timestamptz;
ALTER TABLE voice_query ADD COLUMN staging_cleared_at timestamptz;
CREATE INDEX tts_clip_staging_sweep_idx ON tts_clip (updated_at) WHERE scope = 'worker' AND status = 'failed' AND staging_cleared_at IS NULL;
CREATE INDEX voice_query_staging_sweep_idx ON voice_query (expires_at) WHERE staging_cleared_at IS NULL;
