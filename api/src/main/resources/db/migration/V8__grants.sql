-- V8: least-privilege grants for the application role. Later migrations must GRANT on the tables they add
-- (default privileges below cover SELECT/INSERT/UPDATE for future tables in public).

GRANT USAGE ON SCHEMA public TO bocw_app;
GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA public TO bocw_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO bocw_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE ON TABLES TO bocw_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO bocw_app;

-- Records are soft-deleted; hard DELETE only for transient / recomputed tables.
GRANT DELETE ON job, otp_challenge, eligibility TO bocw_app;

-- audit_log is append-only: no UPDATE, DELETE or TRUNCATE for the app (triggers enforce it for everyone else).
REVOKE UPDATE, DELETE, TRUNCATE ON audit_log FROM bocw_app;
DO $$
DECLARE p record;
BEGIN
    FOR p IN SELECT inhrelid::regclass AS name FROM pg_inherits WHERE inhparent = 'audit_log'::regclass LOOP
        EXECUTE format('REVOKE UPDATE, DELETE, TRUNCATE ON %s FROM bocw_app', p.name);
    END LOOP;
END
$$;
-- change_log is append-only too
REVOKE UPDATE, DELETE, TRUNCATE ON change_log FROM bocw_app;

-- Partition creation for new months is run by the owner (see audit_log_ensure_partition), not the app.
-- Default privileges would grant on future partitions automatically; revoke again in that function's caller.
