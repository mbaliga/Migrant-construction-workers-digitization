-- V2: people (worker, dependant, nominee) per docs/architecture.md "People" + Form XXVII field map.
-- Extras beyond the doc: region_id (RLS), standard audit columns, CHECK constraints, data_key (envelope keys).

CREATE TABLE worker (
    id                     uuid PRIMARY KEY,
    region_id              uuid NOT NULL REFERENCES region (id),   -- extra: RLS scope
    -- Form XXVII item 1
    full_name_enc          bytea NOT NULL,
    name_bidx              bytea,
    phone_enc              bytea,
    phone_bidx             bytea UNIQUE,
    photo_object_key       text,
    -- header: ID cards
    aadhaar_last4          char(4) CHECK (aadhaar_last4 ~ '^[0-9]{4}$'),
    aadhaar_ref_enc        bytea,
    ration_card_no_enc     bytea,
    ration_card_bidx       bytea,
    voter_id_enc           bytea,
    eshram_uan_enc         bytea,
    -- item 2 (restricted; own key, purpose social_category)
    social_category_enc    bytea,
    -- item 3
    dob_enc                bytea,
    age_declared           smallint CHECK (age_declared BETWEEN 0 AND 120),
    birth_year             smallint,
    gender                 text,
    -- item 4
    father_or_husband_enc  bytea,
    -- items 7 and 8
    permanent_address_enc  bytea,
    present_address_enc    bytea,
    present_district       text,
    current_site_id        uuid REFERENCES site (id),
    -- items 9 and 10
    employer_name          text,
    employer_address       text,
    trade                  text CHECK (trade IN ('mason', 'carpenter', 'centring_worker', 'painter',
                                                 'electrician', 'plumber', 'construction_labourer', 'other')),
    work_duration_value    smallint,
    work_duration_unit     text CHECK (work_duration_unit IN ('days', 'months', 'years')),
    -- item 11
    bank_account_enc       bytea,
    bank_name              text,
    bank_branch            text,
    bank_village_town      text,
    ifsc                   text CHECK (ifsc ~ '^[A-Z]{4}0[A-Z0-9]{6}$'),
    -- item 12
    has_janashree_bima     boolean,
    has_aam_aadmi_bima     boolean,
    has_aarogyasri         boolean,
    -- item 13
    is_migrant             boolean NOT NULL DEFAULT false,
    origin_village_town    text,
    origin_district        text,
    origin_state           text,
    migration_notes_en     text,
    preferred_language     text,
    status                 text NOT NULL CHECK (status IN ('draft', 'active', 'lapsed', 'deceased')),
    created_at             timestamptz NOT NULL DEFAULT now(),
    updated_at             timestamptz NOT NULL DEFAULT now(),
    created_by             uuid,
    version                integer     NOT NULL DEFAULT 1,
    deleted_at             timestamptz,
    deleted_reason         text
);
CREATE INDEX worker_region_idx ON worker (region_id);
CREATE INDEX worker_name_bidx_idx ON worker (name_bidx);
CREATE INDEX worker_ration_card_bidx_idx ON worker (ration_card_bidx);
CREATE INDEX worker_current_site_idx ON worker (current_site_id);
CREATE INDEX worker_status_idx ON worker (status) WHERE deleted_at IS NULL;

CREATE TABLE dependant (
    id               uuid PRIMARY KEY,
    worker_id        uuid NOT NULL REFERENCES worker (id),
    full_name_enc    bytea NOT NULL,
    relation         text NOT NULL,
    age_at_capture   smallint CHECK (age_at_capture BETWEEN 0 AND 120),
    captured_on      date NOT NULL,
    dob_enc          bytea,
    gender           text,
    is_student       boolean,
    school_class     text,
    disability       boolean,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    created_by       uuid,
    version          integer     NOT NULL DEFAULT 1,
    deleted_at       timestamptz,
    deleted_reason   text
);
CREATE INDEX dependant_worker_idx ON dependant (worker_id);

CREATE TABLE nominee (
    id                    uuid PRIMARY KEY,
    worker_id             uuid NOT NULL REFERENCES worker (id),
    dependant_id          uuid REFERENCES dependant (id),
    full_name_enc         bytea NOT NULL,
    father_or_husband_enc bytea,
    age                   smallint CHECK (age BETWEEN 0 AND 120),
    relation              text NOT NULL,
    phone_enc             bytea,
    share_percent         numeric(5, 2) NOT NULL DEFAULT 100 CHECK (share_percent > 0),
    is_minor              boolean NOT NULL DEFAULT false,
    guardian_name_enc     bytea,
    bank_account_enc      bytea,
    ifsc                  text CHECK (ifsc ~ '^[A-Z]{4}0[A-Z0-9]{6}$'),
    created_at            timestamptz NOT NULL DEFAULT now(),
    updated_at            timestamptz NOT NULL DEFAULT now(),
    created_by            uuid,
    version               integer     NOT NULL DEFAULT 1,
    deleted_at            timestamptz,
    deleted_reason        text
);
CREATE INDEX nominee_worker_idx ON nominee (worker_id);
CREATE INDEX nominee_dependant_idx ON nominee (dependant_id);

-- Envelope encryption: one wrapped data key per (owner, purpose). Crypto-shredding destroys the row's key material.
CREATE TABLE data_key (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_type     text NOT NULL CHECK (owner_type IN ('worker', 'dependant', 'nominee', 'field_tech', 'system')),
    owner_id       uuid NOT NULL,
    purpose        text NOT NULL CHECK (purpose IN ('worker_data', 'aadhaar', 'social_category')),
    wrapped_key    bytea,                       -- NULL once destroyed
    kms_key_id     text NOT NULL,               -- 'local' or the KMS key ARN that wrapped it
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    destroyed_at   timestamptz,
    deleted_at     timestamptz,
    deleted_reason text,
    CHECK ((destroyed_at IS NULL) = (wrapped_key IS NOT NULL))
);
CREATE UNIQUE INDEX data_key_active_uq ON data_key (owner_type, owner_id, purpose) WHERE destroyed_at IS NULL;
CREATE INDEX data_key_owner_idx ON data_key (owner_type, owner_id);
