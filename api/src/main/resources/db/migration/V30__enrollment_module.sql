-- V30: enrollment module (milestone 7). Append-only history: earlier migrations are untouched.
-- (Numbered out of the way of concurrent milestones, like V20.)

-- ------------------------------------------------------------------ consent
-- Consent given by a guardian on behalf of a dependant under 18 is recorded explicitly: given_by = 'guardian_for_minor'
-- plus the dependant it covers. Consent of the worker themselves is given_by = 'self' with no dependant.
ALTER TABLE consent
    ADD COLUMN given_by     text NOT NULL DEFAULT 'self' CHECK (given_by IN ('self', 'guardian_for_minor')),
    ADD COLUMN dependant_id uuid REFERENCES dependant (id),
    ADD CONSTRAINT consent_guardian_ck CHECK ((given_by = 'guardian_for_minor') = (dependant_id IS NOT NULL)),
    ADD CONSTRAINT consent_purpose_ck CHECK (purpose IN ('enrollment', 'benefit_tracking', 'research'));
CREATE INDEX consent_dependant_idx ON consent (dependant_id) WHERE dependant_id IS NOT NULL;

-- ------------------------------------------------------------------ activation rule (database level)
-- A worker cannot become 'active' unless their OWN (given_by = 'self') enrollment and benefit_tracking consents exist
-- and are neither withdrawn nor deleted. Runs as the caller (SECURITY INVOKER): the caller can see the worker, hence the consents.
CREATE FUNCTION worker_has_required_consents(p_worker uuid) RETURNS boolean LANGUAGE sql STABLE AS
$$
SELECT (SELECT count(DISTINCT c.purpose)
          FROM consent c
         WHERE c.worker_id = p_worker AND c.given_by = 'self' AND c.withdrawn_at IS NULL AND c.deleted_at IS NULL
           AND c.purpose IN ('enrollment', 'benefit_tracking')) = 2
$$;

CREATE FUNCTION worker_activation_requires_consent() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.status = 'active' AND (TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM 'active') THEN
        IF NOT worker_has_required_consents(NEW.id) THEN
            RAISE EXCEPTION 'consent_required' USING ERRCODE = '23514',
                DETAIL = 'A worker needs enrollment and benefit_tracking consent before becoming active';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER worker_activation_consent
    BEFORE INSERT OR UPDATE OF status ON worker
    FOR EACH ROW EXECUTE FUNCTION worker_activation_requires_consent();

-- Withdrawing (or deleting) a required consent of an ACTIVE worker is refused: the application first moves the worker
-- back to 'draft' in the same transaction, then withdraws.
CREATE FUNCTION consent_withdrawal_guard() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.purpose IN ('enrollment', 'benefit_tracking') AND NEW.given_by = 'self'
       AND (NEW.withdrawn_at IS NOT NULL OR NEW.deleted_at IS NOT NULL)
       AND OLD.withdrawn_at IS NULL AND OLD.deleted_at IS NULL THEN
        IF EXISTS (SELECT 1 FROM worker w WHERE w.id = NEW.worker_id AND w.status = 'active')
           AND NOT worker_has_required_consents(NEW.worker_id) THEN
            RAISE EXCEPTION 'consent_required' USING ERRCODE = '23514',
                DETAIL = 'An active worker cannot lose a required consent';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE CONSTRAINT TRIGGER consent_withdrawal_guard
    AFTER UPDATE ON consent
    DEFERRABLE INITIALLY IMMEDIATE
    FOR EACH ROW EXECUTE FUNCTION consent_withdrawal_guard();

-- ------------------------------------------------------------------ receipts
-- One row per acknowledgement SMS sent for an enrollment: rate limiting and idempotency. No phone number, no message body.
CREATE TABLE enrollment_receipt (
    id            uuid PRIMARY KEY,
    enrollment_id uuid        NOT NULL REFERENCES enrollment (id),
    worker_id     uuid        NOT NULL REFERENCES worker (id),
    reference_no  text        NOT NULL,                 -- acknowledgement_no, else application_no (an office number, not personal data)
    language      text        NOT NULL,
    sent_at       timestamptz NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    created_by    uuid,
    version       integer     NOT NULL DEFAULT 1,
    deleted_at    timestamptz,
    deleted_reason text
);
CREATE INDEX enrollment_receipt_enrollment_idx ON enrollment_receipt (enrollment_id, sent_at DESC);

ALTER TABLE enrollment_receipt ENABLE ROW LEVEL SECURITY;
ALTER TABLE enrollment_receipt FORCE ROW LEVEL SECURITY;
CREATE POLICY enrollment_receipt_via_worker ON enrollment_receipt
    USING (EXISTS (SELECT 1 FROM worker w WHERE w.id = enrollment_receipt.worker_id))
    WITH CHECK (EXISTS (SELECT 1 FROM worker w WHERE w.id = enrollment_receipt.worker_id));

CREATE TRIGGER enrollment_receipt_touch_updated_at BEFORE UPDATE ON enrollment_receipt
    FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

-- ------------------------------------------------------------------ lookups
CREATE INDEX worker_present_district_idx ON worker (present_district) WHERE deleted_at IS NULL;
CREATE INDEX worker_created_idx ON worker (created_at DESC, id) WHERE deleted_at IS NULL;
