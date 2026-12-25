-- A worker may name several nominees, each with a share: each of them asks for their own. Everything else stays one open claim per worker and benefit.
DROP INDEX claim_one_open_per_scheme_uq;
CREATE UNIQUE INDEX claim_one_open_per_scheme_uq ON claim (worker_id, scheme_id, (CASE WHEN claimant_type = 'nominee' THEN claimant_id END)) NULLS NOT DISTINCT
    WHERE status IN ('draft', 'filed', 'under_review') AND deleted_at IS NULL;

-- A change that collided is settled when the same person's later change of the same fields went through.
ALTER TABLE conflict_review DROP CONSTRAINT conflict_review_resolution_check;
ALTER TABLE conflict_review ADD CONSTRAINT conflict_review_resolution_check CHECK (resolution IN ('keep_server', 'apply_client', 'merge', 'superseded'));

-- A code from staff works once. When the answer got lost on the way, the same screen may ask again with the same code: this says it is the same screen.
ALTER TABLE worker_signin_code ADD COLUMN used_by_hash bytea;
