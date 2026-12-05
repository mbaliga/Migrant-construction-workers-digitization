-- V3: enrollment, scheme, scheme_rule, eligibility, claim. (enrollment.capture_bundle_id FK is added in V4.)

CREATE TABLE enrollment (
    id                   uuid PRIMARY KEY,
    worker_id            uuid NOT NULL REFERENCES worker (id),
    board                text NOT NULL,
    form_code            text NOT NULL,
    application_no       text,
    registration_no      text,
    acknowledgement_no   text,
    membership_term      text NOT NULL CHECK (membership_term IN ('1y', '5y')),
    registration_fee_inr smallint,
    membership_fee_inr   smallint,
    fee_paid_on          date,
    declared_on          date,
    declared_place       text,
    signature_type       text CHECK (signature_type IN ('signature', 'thumb_impression')),
    documents_attached   text[],
    enrolled_on          date,
    valid_until          date,
    renewal_due_on       date,
    capture_bundle_id    uuid,
    status               text NOT NULL CHECK (status IN ('captured', 'submitted', 'approved', 'rejected', 'lapsed')),
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    created_by           uuid,
    version              integer     NOT NULL DEFAULT 1,
    deleted_at           timestamptz,
    deleted_reason       text
);
CREATE INDEX enrollment_worker_idx ON enrollment (worker_id);
CREATE INDEX enrollment_bundle_idx ON enrollment (capture_bundle_id);
CREATE INDEX enrollment_renewal_idx ON enrollment (renewal_due_on) WHERE status = 'approved' AND deleted_at IS NULL;
CREATE UNIQUE INDEX enrollment_application_no_uq ON enrollment (board, application_no)
    WHERE application_no IS NOT NULL AND deleted_at IS NULL;

CREATE TABLE scheme (
    id              uuid PRIMARY KEY,
    code            text NOT NULL UNIQUE,
    name_en         text NOT NULL,
    names_i18n      jsonb,
    board           text NOT NULL,
    state           text,
    benefit_type    text CHECK (benefit_type IN ('cash', 'insurance', 'in-kind')),
    amount_inr      integer,
    amount_verified boolean NOT NULL DEFAULT false,   -- extra: false = PLACEHOLDER amount awaiting NGO verification
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    created_by      uuid,
    version         integer     NOT NULL DEFAULT 1,
    deleted_at      timestamptz,
    deleted_reason  text
);

CREATE TABLE scheme_rule (
    id             uuid PRIMARY KEY,
    scheme_id      uuid NOT NULL REFERENCES scheme (id),
    waiting_days   integer NOT NULL DEFAULT 365 CHECK (waiting_days >= 0),
    min_age        smallint,
    max_age        smallint,
    applies_to     text NOT NULL CHECK (applies_to IN ('worker', 'dependant', 'nominee')),
    conditions     jsonb,
    effective_from date NOT NULL,
    effective_to   date,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text
);
CREATE INDEX scheme_rule_scheme_idx ON scheme_rule (scheme_id, effective_from);

-- Computed table: exception to the common columns (no created_by/deleted_*; rows are recomputed, not soft-deleted).
CREATE TABLE eligibility (
    worker_id   uuid NOT NULL REFERENCES worker (id),
    scheme_id   uuid NOT NULL REFERENCES scheme (id),
    state       text NOT NULL CHECK (state IN ('active', 'unlocks_on', 'not_eligible', 'claimed')),
    unlocks_on  date,
    reason      text,
    computed_at timestamptz NOT NULL DEFAULT now(),   -- extra
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    version     integer     NOT NULL DEFAULT 1,
    PRIMARY KEY (worker_id, scheme_id)
);
CREATE INDEX eligibility_worker_idx ON eligibility (worker_id);
CREATE INDEX eligibility_scheme_idx ON eligibility (scheme_id);
CREATE INDEX eligibility_unlocks_idx ON eligibility (unlocks_on) WHERE state = 'unlocks_on';

CREATE TABLE claim (
    id               uuid PRIMARY KEY,
    worker_id        uuid NOT NULL REFERENCES worker (id),
    scheme_id        uuid NOT NULL REFERENCES scheme (id),
    claimant_type    text NOT NULL CHECK (claimant_type IN ('worker', 'nominee', 'dependant')),
    claimant_id      uuid,
    filed_on         date,
    status           text NOT NULL CHECK (status IN ('draft', 'filed', 'under_review', 'paid', 'rejected')),
    amount_inr       integer,
    board_ref_no     text,
    last_followup_at timestamptz,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    created_by       uuid,
    version          integer     NOT NULL DEFAULT 1,
    deleted_at       timestamptz,
    deleted_reason   text
);
CREATE INDEX claim_worker_idx ON claim (worker_id);
CREATE INDEX claim_scheme_idx ON claim (scheme_id);
CREATE INDEX claim_status_idx ON claim (status) WHERE deleted_at IS NULL;
