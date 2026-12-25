-- Somebody from the NGO's list is found again by everything the list ever said about them: name with mobile, with receipt, or with a camp.
-- One key was not enough: a mobile that was filled in later, or changed, made a second person, and brought back somebody who was erased.
ALTER TABLE camp_record ADD COLUMN person_keys bytea[] NOT NULL DEFAULT '{}';
UPDATE camp_record SET person_keys = ARRAY[person_key] WHERE person_key IS NOT NULL;
CREATE INDEX camp_record_person_keys_idx ON camp_record USING gin (person_keys);
CREATE INDEX camp_record_mark_idx ON camp_record (source_mark);
