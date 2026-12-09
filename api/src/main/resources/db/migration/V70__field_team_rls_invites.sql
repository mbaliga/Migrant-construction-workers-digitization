-- V70: field team management (docs/APPS_PLAN.md §6.1).
--  * field_tech gets a phone blind index, who invited them, exit bookkeeping and the new status 'invited'
--    (login and enrolment still require 'active'; a successful device enrolment flips 'invited' to 'active').
--  * tech phones are encrypted under the tech's OWN data key (owner_type field_tech, purpose staff_data).
--  * tech_invite records each invitation (channel, delivery, acceptance). The enrolment code is kept encrypted only until the
--    notification job has sent it, then wiped.
--  * Row-level security on field_tech, device, admin_user, tech_enrollment_code and tech_invite (until now these were checked in
--    the application only). Login, enrolment and token checks run under the 'system' context.

-- ---------------------------------------------------------------- field_tech
ALTER TABLE field_tech
    ADD COLUMN phone_bidx  bytea,
    ADD COLUMN invited_by  uuid REFERENCES admin_user (id),
    ADD COLUMN exited_at   timestamptz,
    ADD COLUMN exit_reason text;

ALTER TABLE field_tech DROP CONSTRAINT IF EXISTS field_tech_status_check;
ALTER TABLE field_tech ADD CONSTRAINT field_tech_status_check CHECK (status IN ('invited', 'active', 'on_leave', 'exited'));

-- one live tech per phone; an exited tech's phone can be re-used (re-hire = new record)
CREATE UNIQUE INDEX field_tech_phone_bidx_uq ON field_tech (phone_bidx)
    WHERE phone_bidx IS NOT NULL AND deleted_at IS NULL AND status <> 'exited';
CREATE INDEX field_tech_status_idx ON field_tech (status) WHERE deleted_at IS NULL;

-- data keys: staff personal data (tech phone, emergency contact) gets its own purpose
ALTER TABLE data_key DROP CONSTRAINT IF EXISTS data_key_purpose_check;
ALTER TABLE data_key ADD CONSTRAINT data_key_purpose_check
    CHECK (purpose IN ('worker_data', 'aadhaar', 'social_category', 'bundle', 'staff_data'));

-- ---------------------------------------------------------------- tech_invite
CREATE TABLE tech_invite (
    id                 uuid PRIMARY KEY,
    tech_id            uuid        NOT NULL REFERENCES field_tech (id),
    enrollment_code_id uuid        REFERENCES tech_enrollment_code (id) ON DELETE SET NULL,
    channel            text        NOT NULL CHECK (channel IN ('sms', 'in_person')),
    code_enc           bytea,                       -- sms only: the code, encrypted under the tech key, wiped once sent
    job_id             uuid,                        -- notification job (sms only)
    delivery_status    text        NOT NULL DEFAULT 'pending'
                       CHECK (delivery_status IN ('pending', 'queued', 'sent', 'failed', 'handed_over', 'revoked')),
    sent_at            timestamptz,
    accepted_at        timestamptz,                 -- the device enrolment that used this invite's code
    expires_at         timestamptz NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    created_by         uuid,
    version            integer     NOT NULL DEFAULT 1,
    deleted_at         timestamptz,
    deleted_reason     text
);
CREATE INDEX tech_invite_tech_idx ON tech_invite (tech_id, created_at DESC);
CREATE INDEX tech_invite_code_idx ON tech_invite (enrollment_code_id);
CREATE INDEX tech_invite_expiry_idx ON tech_invite (expires_at) WHERE accepted_at IS NULL;
CREATE INDEX tech_enrollment_code_expiry_idx ON tech_enrollment_code (expires_at);
CREATE INDEX refresh_token_expiry_idx ON refresh_token (expires_at);
CREATE TRIGGER tech_invite_touch BEFORE UPDATE ON tech_invite FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

GRANT SELECT, INSERT, UPDATE, DELETE ON tech_invite TO bocw_app;
-- nightly purge of expired credentials (otp_challenge, device_login_challenge and refresh_token already have DELETE)
GRANT DELETE ON tech_enrollment_code TO bocw_app;

-- ---------------------------------------------------------------- row-level security
-- field_tech: admins see techs assigned inside their regions (super_admin/system: all); a tech sees only their own row.
ALTER TABLE field_tech ENABLE ROW LEVEL SECURITY;
ALTER TABLE field_tech FORCE ROW LEVEL SECURITY;
CREATE POLICY field_tech_scope ON field_tech
    USING (app.is_privileged()
           OR (app.current_role_name() IN ('state_admin', 'district_coordinator') AND app.region_visible(assigned_region_id))
           OR (app.current_role_name() = 'field_tech' AND id = app.actor_id()))
    WITH CHECK (app.is_privileged()
           OR (app.current_role_name() IN ('state_admin', 'district_coordinator') AND app.region_visible(assigned_region_id))
           OR (app.current_role_name() = 'field_tech' AND id = app.actor_id()));

-- device: visible with its tech (the subquery is itself RLS filtered)
ALTER TABLE device ENABLE ROW LEVEL SECURITY;
ALTER TABLE device FORCE ROW LEVEL SECURITY;
CREATE POLICY device_via_tech ON device
    USING (app.is_privileged() OR EXISTS (SELECT 1 FROM field_tech t WHERE t.id = device.tech_id))
    WITH CHECK (app.is_privileged() OR EXISTS (SELECT 1 FROM field_tech t WHERE t.id = device.tech_id));

-- enrolment codes and invites: admins of the tech's region only, never the tech (or worker) roles
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['tech_enrollment_code', 'tech_invite'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format($p$CREATE POLICY %I ON %I
            USING (app.is_privileged() OR (app.current_role_name() IN ('state_admin', 'district_coordinator')
                   AND EXISTS (SELECT 1 FROM field_tech t WHERE t.id = %I.tech_id)))
            WITH CHECK (app.is_privileged() OR (app.current_role_name() IN ('state_admin', 'district_coordinator')
                   AND EXISTS (SELECT 1 FROM field_tech t WHERE t.id = %I.tech_id)))$p$,
            t || '_via_tech', t, t, t);
    END LOOP;
END
$$;

-- admin_user: an admin sees their own row; super_admin and system see all (login and principal loading run as system)
ALTER TABLE admin_user ENABLE ROW LEVEL SECURITY;
ALTER TABLE admin_user FORCE ROW LEVEL SECURITY;
CREATE POLICY admin_user_self ON admin_user
    USING (app.is_privileged() OR (app.current_role_name() IN ('state_admin', 'district_coordinator') AND id = app.actor_id()))
    WITH CHECK (app.is_privileged());
