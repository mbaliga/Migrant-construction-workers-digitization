-- V88: a form from the field ends as a worker's record, and sign-in tries are counted for each address as well as for each person.

-- why a form is not a record yet: a stable code for the office and the field tech, never a value from the form. NULL: finished, or not tried yet
ALTER TABLE capture_bundle ADD COLUMN record_problem text CHECK (length(record_problem) <= 60);
CREATE INDEX capture_bundle_open_idx ON capture_bundle (region_id, captured_at DESC) WHERE worker_id IS NULL AND deleted_at IS NULL;

-- one row for each sign-in that failed (or is being checked right now). Kept for a day, then purged with the other short-lived credentials.
CREATE TABLE signin_try (
    id      bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind    text        NOT NULL CHECK (kind IN ('pin', 'code')),
    address text        NOT NULL CHECK (length(address) <= 60),     -- an IPv4 address, or the /64 network of an IPv6 one
    at      timestamptz NOT NULL
);
CREATE INDEX signin_try_address_idx ON signin_try (kind, address, at);
CREATE INDEX signin_try_at_idx ON signin_try (kind, at);
GRANT DELETE ON signin_try TO bocw_app;
