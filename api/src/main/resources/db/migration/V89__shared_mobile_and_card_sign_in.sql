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

-- a number that staff wrote down or put right is not overwritten by the next copy of the NGO's list
ALTER TABLE camp_record ADD COLUMN number_by_staff boolean NOT NULL DEFAULT false;

-- Records that had been deleted for good after a backup and came back with it (`ankita restore`). Only the owner of the database adds to it; the
-- application deletes them again (WorkerService.eraseAgain). All the checks were there the first time, so the keys may go without asking again.
CREATE TABLE erase_again (
    worker_id  uuid PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT now(),
    done_at    timestamptz
);
REVOKE INSERT, UPDATE, DELETE ON erase_again FROM bocw_app;
GRANT SELECT, UPDATE (done_at) ON erase_again TO bocw_app;
CREATE OR REPLACE FUNCTION worker_key_needs_three_checks() RETURNS trigger LANGUAGE plpgsql AS
$$
DECLARE
    v_role    text := coalesce(current_setting('app.role', true), '');
    v_missing boolean;
BEGIN
    IF OLD.owner_type = 'worker' AND OLD.destroyed_at IS NULL AND NEW.destroyed_at IS NOT NULL THEN
        PERFORM set_config('app.role', 'system', true);      -- keys are destroyed outside any caller's row security: look at every row
        v_missing := EXISTS (SELECT 1 FROM worker w WHERE w.id = OLD.owner_id)
                 AND NOT EXISTS (SELECT 1 FROM erase_request e WHERE e.worker_id = OLD.owner_id AND e.status = 'done')
                 AND NOT EXISTS (SELECT 1 FROM erase_again a WHERE a.worker_id = OLD.owner_id);
        PERFORM set_config('app.role', v_role, true);
        IF v_missing THEN
            RAISE EXCEPTION 'erasing a worker needs the worker, a field tech and an admin' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END
$$;
