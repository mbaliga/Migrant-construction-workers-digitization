-- V40: eligibility module (milestone 8). Append-only history: earlier migrations are untouched.
-- (Numbered out of the way of concurrent milestones, like V20 / V30.)

-- ------------------------------------------------------------------ schemes and rules: verification flags
-- Every seeded amount and rule below is a PLACEHOLDER until someone at the NGO checks it against the current TS BOCW notification.
ALTER TABLE scheme
    ADD COLUMN needs_verification boolean NOT NULL DEFAULT true,
    ADD COLUMN verification_note  text,
    ADD COLUMN description_en     text,
    ADD COLUMN sort_order         integer NOT NULL DEFAULT 100;

ALTER TABLE scheme_rule
    ADD COLUMN needs_verification boolean NOT NULL DEFAULT true,
    ADD COLUMN description        text;

-- ------------------------------------------------------------------ eligibility: extra precomputed columns
-- reason_code: stable machine code so apps can localise the English `reason`.
-- renewal_due_on / valid_until: of the registration that backs the row (null when there is none) so the app chip needs no join.
-- recheck_on: earliest future date at which the outcome can change by itself (unlock date, lapse, age limit, rule window);
--             the nightly job recomputes every worker with recheck_on <= today.
-- rule_id: the rule that decided the outcome (debugging, admin view).
ALTER TABLE eligibility
    ADD COLUMN reason_code    text,
    ADD COLUMN renewal_due_on date,
    ADD COLUMN valid_until    date,
    ADD COLUMN recheck_on     date,
    ADD COLUMN rule_id        uuid REFERENCES scheme_rule (id);
CREATE INDEX eligibility_recheck_idx ON eligibility (recheck_on, worker_id) WHERE recheck_on IS NOT NULL;
-- the nightly "scheme unlocked" notifications scan state = active rows with a recent unlock date
CREATE INDEX eligibility_unlocked_idx ON eligibility (unlocks_on) WHERE state = 'active' AND unlocks_on IS NOT NULL;
-- claim_in_progress chip lookup
CREATE INDEX claim_worker_scheme_idx ON claim (worker_id, scheme_id) WHERE deleted_at IS NULL;

-- ------------------------------------------------------------------ deceased handling
-- The date of death decides which membership state applied (a lapsed registration cannot pay a death benefit for a later death,
-- a valid one can be claimed afterwards). The trigger stamps it (India date) when the status becomes 'deceased'; staff can correct it.
ALTER TABLE worker ADD COLUMN deceased_on date;

CREATE FUNCTION worker_stamp_deceased_on() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.status = 'deceased' AND NEW.deceased_on IS NULL THEN
        NEW.deceased_on := (now() AT TIME ZONE 'Asia/Kolkata')::date;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER worker_deceased_on
    BEFORE INSERT OR UPDATE OF status ON worker
    FOR EACH ROW EXECUTE FUNCTION worker_stamp_deceased_on();

-- ------------------------------------------------------------------ notification de-duplication
-- One row per (worker, kind, subject, date) that was already turned into a notification job: the nightly job is re-runnable.
--   kind 'scheme_unlocked': ref_id = scheme id, ref_date = the unlock date
--   kind 'renewal_due'    : ref_id = enrollment id, ref_date = valid_until
-- Transient bookkeeping: exception to the common columns (like job and eligibility).
CREATE TABLE eligibility_notice (
    worker_id   uuid NOT NULL REFERENCES worker (id),
    kind        text NOT NULL CHECK (kind IN ('scheme_unlocked', 'renewal_due')),
    ref_id      uuid NOT NULL,
    ref_date    date NOT NULL,
    enqueued_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (worker_id, kind, ref_id, ref_date)
);
ALTER TABLE eligibility_notice ENABLE ROW LEVEL SECURITY;
ALTER TABLE eligibility_notice FORCE ROW LEVEL SECURITY;
CREATE POLICY eligibility_notice_via_worker ON eligibility_notice
    USING (EXISTS (SELECT 1 FROM worker w WHERE w.id = eligibility_notice.worker_id))
    WITH CHECK (EXISTS (SELECT 1 FROM worker w WHERE w.id = eligibility_notice.worker_id));

-- ------------------------------------------------------------------ seed: schemes and rules (ALL PLACEHOLDER)
-- amount_inr 11111 is a deliberately fake round value. Names carry "PLACEHOLDER" so no screen can show them as real.
-- Telugu / Hindi names are machine-written placeholders too (NGO translator to review).
INSERT INTO scheme (id, code, name_en, names_i18n, board, state, benefit_type, amount_inr, amount_verified, needs_verification, verification_note, description_en, sort_order) VALUES
('018f4000-0000-7000-8000-000000000001', 'DEATH_NATURAL', 'Natural death benefit (PLACEHOLDER)',
 '{"te": "సహజ మరణ ప్రయోజనం (ప్లేస్‌హోల్డర్)", "hi": "प्राकृतिक मृत्यु लाभ (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'Paid to the nominee when a registered worker dies a natural death. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 10),
('018f4000-0000-7000-8000-000000000002', 'DEATH_ACCIDENTAL', 'Accidental death benefit (PLACEHOLDER)',
 '{"te": "ప్రమాద మరణ ప్రయోజనం (ప్లేస్‌హోల్డర్)", "hi": "दुर्घटना मृत्यु लाभ (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'Paid to the nominee when a registered worker dies in an accident. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 20),
('018f4000-0000-7000-8000-000000000003', 'FUNERAL_EXPENSES', 'Funeral expenses (PLACEHOLDER)',
 '{"te": "అంత్యక్రియల ఖర్చులు (ప్లేస్‌హోల్డర్)", "hi": "अंतिम संस्कार खर्च (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'Immediate assistance to the nominee for funeral costs. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 30),
('018f4000-0000-7000-8000-000000000004', 'EDU_SCHOLARSHIP', 'Children''s education scholarship (PLACEHOLDER)',
 '{"te": "పిల్లల విద్యా ఉపకారవేతనం (ప్లేస్‌హోల్డర్)", "hi": "बच्चों की शिक्षा छात्रवृत्ति (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'For a child of the worker who is a student in classes 1 to 12. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 40),
('018f4000-0000-7000-8000-000000000005', 'MATERNITY', 'Maternity benefit (PLACEHOLDER)',
 '{"te": "ప్రసూతి ప్రయోజనం (ప్లేస్‌హోల్డర్)", "hi": "मातृत्व लाभ (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'For a registered woman worker or the spouse of a registered worker; first two deliveries. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 50),
('018f4000-0000-7000-8000-000000000006', 'MARRIAGE_ASSISTANCE', 'Marriage assistance (PLACEHOLDER)',
 '{"te": "వివాహ సహాయం (ప్లేస్‌హోల్డర్)", "hi": "विवाह सहायता (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'One-time assistance for the marriage of a registered worker. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 60),
('018f4000-0000-7000-8000-000000000007', 'PENSION', 'Pension (PLACEHOLDER)',
 '{"te": "పెన్షన్ (ప్లేస్‌హోల్డర్)", "hi": "पेंशन (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'Monthly pension from age 60 after the minimum years of membership. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 70);

INSERT INTO scheme_rule (id, scheme_id, waiting_days, min_age, max_age, applies_to, conditions, effective_from, effective_to, needs_verification, description) VALUES
('018f4001-0000-7000-8000-000000000001', '018f4000-0000-7000-8000-000000000001', 0, NULL, NULL, 'nominee',
 '{"requires": ["approved", "not_lapsed"], "max_claims_per_worker": 1}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: nominee, waiting 0 days, registration approved and not lapsed'),
('018f4001-0000-7000-8000-000000000002', '018f4000-0000-7000-8000-000000000002', 0, NULL, NULL, 'nominee',
 '{"requires": ["approved", "not_lapsed"], "max_claims_per_worker": 1}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: nominee, waiting 0 days, registration approved and not lapsed'),
('018f4001-0000-7000-8000-000000000003', '018f4000-0000-7000-8000-000000000003', 0, NULL, NULL, 'nominee',
 '{"requires": ["approved", "not_lapsed"], "max_claims_per_worker": 1}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: nominee, waiting 0 days'),
('018f4001-0000-7000-8000-000000000004', '018f4000-0000-7000-8000-000000000004', 365, 5, 21, 'dependant',
 '{"requires": ["approved", "not_lapsed"], "relation": ["son", "daughter"], "is_student": true, "school_class": {"min": 1, "max": 12}}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: waiting 365 days, child student in class 1-12, age 5-21'),
('018f4001-0000-7000-8000-000000000005', '018f4000-0000-7000-8000-000000000005', 365, 18, 45, 'worker',
 '{"requires": ["approved", "not_lapsed"], "gender": "female", "max_claims_per_worker": 2}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: woman worker, waiting 365 days, first two deliveries'),
('018f4001-0000-7000-8000-000000000006', '018f4000-0000-7000-8000-000000000005', 365, 18, 45, 'dependant',
 '{"requires": ["approved", "not_lapsed"], "relation": ["spouse"], "gender": "female", "max_claims_per_worker": 2}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: spouse of the worker, waiting 365 days, first two deliveries'),
('018f4001-0000-7000-8000-000000000007', '018f4000-0000-7000-8000-000000000006', 365, NULL, NULL, 'worker',
 '{"requires": ["approved", "not_lapsed"], "max_claims_per_worker": 1}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: waiting 365 days, once per worker'),
('018f4001-0000-7000-8000-000000000008', '018f4000-0000-7000-8000-000000000007', 0, 60, NULL, 'worker',
 '{"requires": ["approved", "not_lapsed"], "min_membership_years": 5}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: age 60 or more and at least 5 years of membership');
