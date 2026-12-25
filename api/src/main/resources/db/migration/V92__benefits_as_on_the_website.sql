-- V92: the apps offer the same benefits as the website (site/src/text/*.json, the board's own list). Four were missing here; money for school is
-- not on that list, so it is switched off until the NGO has asked the board. To switch it on again: UPDATE scheme SET deleted_at = NULL WHERE code = 'EDU_SCHOLARSHIP'.

-- open from the day of the card, for when something happens (an accident, an illness, a death): nobody gets an SMS "you can ask for something new" about it
ALTER TABLE scheme ADD COLUMN when_needed boolean NOT NULL DEFAULT false;
UPDATE scheme SET when_needed = true, version = version + 1 WHERE code IN ('DEATH_NATURAL', 'DEATH_ACCIDENTAL', 'FUNERAL_EXPENSES');

INSERT INTO scheme (id, code, name_en, names_i18n, board, state, benefit_type, amount_inr, amount_verified, needs_verification, verification_note, description_en, sort_order, when_needed) VALUES
('018f4000-0000-7000-8000-000000000010', 'HOSPITAL', 'Hospital (PLACEHOLDER)',
 '{"te": "హాస్పిటల్ (ప్లేస్‌హోల్డర్)", "hi": "अस्पताल (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'When you are in hospital after an accident or with an illness that cannot be cured. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 32, true),
('018f4000-0000-7000-8000-000000000011', 'DISABILITY', 'Disability (PLACEHOLDER)',
 '{"te": "వైకల్యం (ప్లేస్‌హోల్డర్)", "hi": "विकलांगता (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'cash', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'When an accident leaves you disabled for life. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 34, true),
('018f4000-0000-7000-8000-000000000012', 'DISABILITY_AIDS', 'Aids for disability (PLACEHOLDER)',
 '{"te": "దివ్యాంగులకి సాయపడే వస్తువులు (ప్లేస్‌హోల్డర్)", "hi": "विकलांग मजदूर के लिए मदद का सामान (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'in-kind', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'Equipment that helps a disabled worker. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 36, true),
('018f4000-0000-7000-8000-000000000013', 'SKILL_TRAINING', 'Skill training (PLACEHOLDER)',
 '{"te": "పని ట్రైనింగ్ (ప్లేస్‌హోల్డర్)", "hi": "हुनर की ट्रेनिंग (प्लेसहोल्डर)"}',
 'TS-BOCWWB', 'Telangana', 'in-kind', 11111, false, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification',
 'For a worker’s family. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification', 38, true);

INSERT INTO scheme_rule (id, scheme_id, waiting_days, min_age, max_age, applies_to, conditions, effective_from, effective_to, needs_verification, description) VALUES
('018f4001-0000-7000-8000-000000000010', '018f4000-0000-7000-8000-000000000010', 0, NULL, NULL, 'worker',
 '{"requires": ["approved", "not_lapsed"]}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: registration approved and not lapsed; the board decides'),
('018f4001-0000-7000-8000-000000000011', '018f4000-0000-7000-8000-000000000011', 0, NULL, NULL, 'worker',
 '{"requires": ["approved", "not_lapsed"]}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: registration approved and not lapsed; the board decides'),
('018f4001-0000-7000-8000-000000000012', '018f4000-0000-7000-8000-000000000012', 0, NULL, NULL, 'worker',
 '{"requires": ["approved", "not_lapsed"]}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: registration approved and not lapsed; the board decides'),
('018f4001-0000-7000-8000-000000000013', '018f4000-0000-7000-8000-000000000013', 0, NULL, NULL, 'worker',
 '{"requires": ["approved", "not_lapsed"]}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: registration approved and not lapsed; the board decides');

UPDATE scheme SET deleted_at = now(), deleted_reason = 'Not on the board''s list as the website has it: ask the NGO', version = version + 1 WHERE code = 'EDU_SCHOLARSHIP';

-- who birth and marriage money is for, in the website's words: a woman worker, a worker's wife (birth), and up to two daughters
UPDATE scheme SET version = version + 1, description_en = 'For a woman worker, a worker''s wife, or up to 2 daughters of a worker. For up to 2 births. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification' WHERE code = 'MATERNITY';
UPDATE scheme SET version = version + 1, description_en = 'For a woman worker who is not yet married. Also for up to 2 daughters of a worker. PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification' WHERE code = 'MARRIAGE_ASSISTANCE';
UPDATE scheme_rule SET version = version + 1, min_age = 18, conditions = '{"requires": ["approved", "not_lapsed"], "gender": "female", "unmarried": true, "max_claims_per_worker": 3}',
       description = 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: woman worker who is not married, waiting 365 days; her own marriage and two daughters'
 WHERE id = '018f4001-0000-7000-8000-000000000007';
INSERT INTO scheme_rule (id, scheme_id, waiting_days, min_age, max_age, applies_to, conditions, effective_from, effective_to, needs_verification, description) VALUES
('018f4001-0000-7000-8000-000000000014', '018f4000-0000-7000-8000-000000000006', 365, 18, NULL, 'dependant',
 '{"requires": ["approved", "not_lapsed"], "relation": ["daughter"], "max_claims_per_worker": 2}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: daughter of the worker, 18 or older, waiting 365 days, up to two'),
('018f4001-0000-7000-8000-000000000015', '018f4000-0000-7000-8000-000000000005', 365, 18, 45, 'dependant',
 '{"requires": ["approved", "not_lapsed"], "relation": ["daughter"], "max_claims_per_worker": 2}', DATE '2020-01-01', NULL, true,
 'PLACEHOLDER — NEEDS NGO VERIFICATION against current TS BOCW notification: daughter of the worker, waiting 365 days, first two deliveries');

-- everybody's answers are worked out again in the next night; the nightly run also finds whoever has none for a new benefit
SELECT set_config('app.role', 'system', true);
UPDATE eligibility SET recheck_on = current_date;
SELECT set_config('app.role', '', true);
