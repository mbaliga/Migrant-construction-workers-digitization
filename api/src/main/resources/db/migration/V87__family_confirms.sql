-- V87: deleting for good when the worker cannot say yes any more. Four steps in this order, and a missing one leaves the record hidden:
--  1. the record is hidden (V86);  2. somebody of the family says yes, and a field tech looks at their papers;  3. one admin approves;
--  4. a second admin approves, which deletes. A worker who can answer keeps the last word: the way of V86 does not change.
ALTER TABLE erase_request
    ADD COLUMN path                text        NOT NULL DEFAULT 'worker' CHECK (path IN ('worker', 'family')),
    ADD COLUMN cannot              text        CHECK (cannot IN ('died', 'cannot_reach')),     -- why the worker cannot answer
    ADD COLUMN family_name_enc     bytea,                                                      -- under the worker's key; wiped when the request ends
    ADD COLUMN family_relation     text        CHECK (family_relation IN ('spouse', 'child', 'parent', 'sibling', 'other')),
    ADD COLUMN family_papers       text[]      CHECK (family_papers <@ ARRAY['death_certificate', 'family_proof']),
    ADD COLUMN family_confirmed_at timestamptz,
    ADD COLUMN first_admin_id      uuid        REFERENCES admin_user (id),
    ADD COLUMN first_admin_at      timestamptz;

-- papers that show the person is family are always needed, and a death needs its certificate; the field tech's check is given with the family's yes
ALTER TABLE erase_request ADD CONSTRAINT erase_request_family CHECK (
    CASE path
        WHEN 'worker' THEN cannot IS NULL AND family_relation IS NULL AND family_papers IS NULL AND family_confirmed_at IS NULL AND first_admin_id IS NULL
        ELSE worker_confirmed_at IS NULL AND cannot IS NOT NULL AND family_relation IS NOT NULL AND family_confirmed_at IS NOT NULL AND tech_confirmed_at IS NOT NULL
             AND family_papers IS NOT NULL AND 'family_proof' = ANY (family_papers) AND (cannot <> 'died' OR 'death_certificate' = ANY (family_papers))
    END);
ALTER TABLE erase_request ADD CONSTRAINT erase_request_first_admin CHECK ((first_admin_id IS NULL) = (first_admin_at IS NULL));

ALTER TABLE erase_request DROP CONSTRAINT erase_request_three_checks;
ALTER TABLE erase_request ADD CONSTRAINT erase_request_all_checks CHECK (status <> 'done' OR (tech_confirmed_at IS NOT NULL AND admin_id IS NOT NULL AND
    CASE path WHEN 'worker' THEN worker_confirmed_at IS NOT NULL ELSE family_confirmed_at IS NOT NULL AND first_admin_id IS NOT NULL AND first_admin_id <> admin_id END));

-- the first step cannot be left out either: the family is asked about a hidden record only, and it is still hidden at the end
CREATE FUNCTION family_needs_hidden_record() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.path = 'family' AND NEW.status <> 'cancelled' AND NOT EXISTS (SELECT 1 FROM worker w WHERE w.id = NEW.worker_id AND w.deleted_at IS NOT NULL) THEN
        RAISE EXCEPTION 'the record has to be hidden before the family can confirm' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER erase_request_hidden_first BEFORE INSERT OR UPDATE ON erase_request FOR EACH ROW EXECUTE FUNCTION family_needs_hidden_record();
