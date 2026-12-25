-- V89: a worker whose mobile belongs to somebody else as well, or who has none, can get a record and sign in with the number on their card.

-- the number on the card in the form that sign-in compares (Registration.signInKey). The importer's records have their own index in camp_record.
ALTER TABLE enrollment ADD COLUMN registration_key text CHECK (length(registration_key) <= 80);
SELECT set_config('app.role', 'system', true);      -- row security holds for the owner too
UPDATE enrollment SET registration_key = left(regexp_replace(regexp_replace(btrim(regexp_replace(upper(regexp_replace(registration_no, '[^A-Za-z0-9/]', '', 'g')), '/+', '/', 'g'), '/'),
           '^(ALO[A-Z]{2,12}[0-9]{0,2}?)/?(20[0-9]{2})/?([0-9]{4,6})$', '\1/\2/\3'),
           '^(ALO[A-Z]{2,12}[0-9]{0,2})/(20[0-9]{2})/0*([0-9]{1,6})$', '\1/\2/\3'), 80)
 WHERE length(regexp_replace(registration_no, '[^0-9]', '', 'g')) >= 4;
CREATE INDEX enrollment_registration_key_idx ON enrollment (registration_key) WHERE registration_key IS NOT NULL AND deleted_at IS NULL;

-- Marks everybody who has this number as sharing it, wherever they live, and says how many there are. A field tech cannot see workers of other
-- districts, so the owner runs it; it changes nothing else and gives nothing away but the count.
CREATE FUNCTION worker_phone_share(p_phone bytea) RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
    SET search_path = public, pg_temp SET app.role = 'system' AS
$$
DECLARE n integer;
BEGIN
    UPDATE worker SET phone_shared = true, version = version + 1 WHERE phone_bidx = p_phone AND deleted_at IS NULL AND NOT phone_shared;
    SELECT count(*) INTO n FROM worker WHERE phone_bidx = p_phone AND deleted_at IS NULL;
    RETURN n;
END
$$;
REVOKE ALL ON FUNCTION worker_phone_share(bytea) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION worker_phone_share(bytea) TO bocw_app;
