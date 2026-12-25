-- A worker may name several nominees, each with a share: each of them asks for their own. Everything else stays one open claim per worker and benefit.
DROP INDEX claim_one_open_per_scheme_uq;
CREATE UNIQUE INDEX claim_one_open_per_scheme_uq ON claim (worker_id, scheme_id, (CASE WHEN claimant_type = 'nominee' THEN claimant_id END)) NULLS NOT DISTINCT
    WHERE status IN ('draft', 'filed', 'under_review') AND deleted_at IS NULL;
