-- V75: voice (speech-to-text + text-to-speech), docs/APPS_PLAN.md §6.5.
--  * job kinds tts and asr_query (served by the ml-worker), tts_prerender (in-process), graph_projection (reserved for §6.6)
--  * consent purpose voice_assist: needed for worker-scoped clips (free text) and spoken questions; never for public clips
--  * tts_phrase: catalog of phrase templates per language. Parameters may only be NON-PII types, so the rendered audio is
--    cacheable and shareable: date, number, amount_inr, scheme_code, reason_code, state_chip.
--  * tts_clip: rendered audio. scope 'public' = phrase + non-PII params, shared by everyone; scope 'worker' = free text of
--    one worker (text only as text_enc under the worker's key), erased with the worker. cache_key is an HMAC (blind-index key),
--    so neither the key nor the object name ever carries clear text.
--  * voice_query: a worker's spoken question. Audio is deleted after transcription (and by an S3 lifecycle rule on vq/,
--    TODO-PRODUCTION); transcripts are encrypted under the worker's key.

-- ---------------------------------------------------------------- job kinds
ALTER TABLE job DROP CONSTRAINT IF EXISTS job_kind_check;
ALTER TABLE job ADD CONSTRAINT job_kind_check CHECK (kind IN (
    'ocr', 'asr', 'eligibility_recompute', 'notification', 'analytics_rollup',
    'tts', 'asr_query', 'tts_prerender', 'graph_projection'));

-- ---------------------------------------------------------------- consent purpose
ALTER TABLE consent DROP CONSTRAINT consent_purpose_ck;
ALTER TABLE consent ADD CONSTRAINT consent_purpose_ck CHECK (purpose IN ('enrollment', 'benefit_tracking', 'research', 'voice_assist'));

-- ---------------------------------------------------------------- tts_phrase
-- every value of params_schema must be one of the non-PII parameter types
CREATE FUNCTION tts_params_schema_ok(p jsonb) RETURNS boolean LANGUAGE sql IMMUTABLE AS
$$
SELECT jsonb_typeof(p) = 'object'
   AND NOT EXISTS (SELECT 1 FROM jsonb_each(p) e
                    WHERE e.key !~ '^[a-z][a-z0-9_]{0,30}$'
                       OR jsonb_typeof(e.value) <> 'string'
                       OR (e.value #>> '{}') NOT IN ('date', 'number', 'amount_inr', 'scheme_code', 'reason_code', 'state_chip'))
$$;

CREATE TABLE tts_phrase (
    phrase_id      text        NOT NULL CHECK (phrase_id ~ '^[a-z][a-z0-9_]*(\.[A-Za-z0-9_]+)+$' AND length(phrase_id) <= 80),
    lang           text        NOT NULL CHECK (lang ~ '^[a-z]{2,3}$'),
    text           text        NOT NULL CHECK (length(btrim(text)) BETWEEN 1 AND 500),
    params_schema  jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (tts_params_schema_ok(params_schema)),
    -- human = reviewed copy; scheme_name = copied from scheme.name_en / names_i18n; machine_placeholder = needs a native speaker
    source         text        NOT NULL DEFAULT 'human' CHECK (source IN ('human', 'scheme_name', 'machine_placeholder')),
    needs_review   boolean     NOT NULL DEFAULT false,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text,
    PRIMARY KEY (phrase_id, lang)
);
CREATE INDEX tts_phrase_lang_updated_idx ON tts_phrase (lang, updated_at);

-- ---------------------------------------------------------------- tts_clip
CREATE TABLE tts_clip (
    id             uuid PRIMARY KEY,
    scope          text        NOT NULL CHECK (scope IN ('public', 'worker')),
    worker_id      uuid        REFERENCES worker (id),
    cache_key      bytea       NOT NULL UNIQUE,              -- HMAC-SHA256 under the blind-index key, never clear text
    phrase_id      text,                                     -- public: the phrase; worker: null
    phrase_version integer,
    params         jsonb,                                    -- public only: the non-PII parameters
    text           text,                                     -- public only: the rendered (non-PII) text, for on-device TTS
    text_enc       bytea,                                    -- worker only: the free text, under the worker's key
    lang           text        NOT NULL CHECK (lang ~ '^[a-z]{2,3}$'),
    voice          text        NOT NULL DEFAULT 'default' CHECK (voice ~ '^[a-z0-9_-]{1,20}$'),
    engine_label   text        NOT NULL,                     -- configured engine generation (part of the cache key)
    engine         text,                                     -- what the ml-worker reported
    object_key     text        NOT NULL UNIQUE,              -- tts/public/<hex>.wav | tts/w/<worker_id>/<hex>.wav
    content_type   text        NOT NULL DEFAULT 'audio/wav',
    status         text        NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'ready', 'failed')),
    bytes          integer,
    sha256         text,
    duration_ms    integer,
    job_id         uuid,
    last_used_at   timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    created_by     uuid,
    version        integer     NOT NULL DEFAULT 1,
    deleted_at     timestamptz,
    deleted_reason text,
    CONSTRAINT tts_clip_scope_worker_ck CHECK ((scope = 'worker') = (worker_id IS NOT NULL)),
    CONSTRAINT tts_clip_public_ck CHECK (scope = 'worker' OR (phrase_id IS NOT NULL AND text IS NOT NULL AND text_enc IS NULL)),
    CONSTRAINT tts_clip_worker_ck CHECK (scope = 'public' OR (text_enc IS NOT NULL AND text IS NULL AND params IS NULL AND phrase_id IS NULL))
);
CREATE INDEX tts_clip_worker_idx ON tts_clip (worker_id) WHERE worker_id IS NOT NULL;
CREATE INDEX tts_clip_creator_idx ON tts_clip (created_by, created_at);

-- ---------------------------------------------------------------- voice_query
CREATE TABLE voice_query (
    id                uuid PRIMARY KEY,
    worker_id         uuid        NOT NULL REFERENCES worker (id),
    audio_object_key  text        NOT NULL UNIQUE,           -- vq/<worker_id>/<id>; deleted after transcription
    content_type      text        NOT NULL,
    size_bytes        integer     NOT NULL CHECK (size_bytes > 0),
    sha256            text        NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    language_hint     text,
    status            text        NOT NULL DEFAULT 'awaiting_upload' CHECK (status IN ('awaiting_upload', 'transcribing', 'done', 'failed')),
    transcript_enc    bytea,                                 -- worker key
    transcript_en_enc bytea,                                 -- worker key
    detected_language text,
    confidence        real,
    intent            text CHECK (intent IN ('my_schemes', 'claim_status', 'renewal', 'call_ngo', 'unknown')),
    engine            text,
    job_id            uuid,
    audio_deleted_at  timestamptz,
    expires_at        timestamptz NOT NULL,                  -- the upload URL / unprocessed audio lifetime
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    created_by        uuid,
    version           integer     NOT NULL DEFAULT 1,
    deleted_at        timestamptz,
    deleted_reason    text
);
CREATE INDEX voice_query_worker_idx ON voice_query (worker_id, created_at DESC);

-- ---------------------------------------------------------------- grants + RLS
GRANT SELECT, INSERT, UPDATE ON tts_phrase, tts_clip, voice_query TO bocw_app;
GRANT DELETE ON tts_clip TO bocw_app;   -- erasure hard-deletes worker-scoped clips

-- the phrase catalog is public reference data (no personal data): readable by every context, written by super_admin/system
-- and by the scheme-name sync trigger (flag app.tts_phrase_sync, the record_override_erase pattern)
ALTER TABLE tts_phrase ENABLE ROW LEVEL SECURITY;
ALTER TABLE tts_phrase FORCE ROW LEVEL SECURITY;
CREATE POLICY tts_phrase_read ON tts_phrase FOR SELECT USING (true);
CREATE POLICY tts_phrase_write ON tts_phrase FOR INSERT
    WITH CHECK (app.is_privileged() OR current_setting('app.tts_phrase_sync', true) = 'on');
CREATE POLICY tts_phrase_update ON tts_phrase FOR UPDATE
    USING (app.is_privileged() OR current_setting('app.tts_phrase_sync', true) = 'on')
    WITH CHECK (app.is_privileged() OR current_setting('app.tts_phrase_sync', true) = 'on');

-- public clips: everyone; worker clips: like the worker row (region for staff, the worker themselves)
ALTER TABLE tts_clip ENABLE ROW LEVEL SECURITY;
ALTER TABLE tts_clip FORCE ROW LEVEL SECURITY;
CREATE POLICY tts_clip_access ON tts_clip
    USING (scope = 'public' OR EXISTS (SELECT 1 FROM worker w WHERE w.id = tts_clip.worker_id))
    WITH CHECK (scope = 'public' OR EXISTS (SELECT 1 FROM worker w WHERE w.id = tts_clip.worker_id));

ALTER TABLE voice_query ENABLE ROW LEVEL SECURITY;
ALTER TABLE voice_query FORCE ROW LEVEL SECURITY;
CREATE POLICY voice_query_via_worker ON voice_query
    USING (EXISTS (SELECT 1 FROM worker w WHERE w.id = voice_query.worker_id))
    WITH CHECK (EXISTS (SELECT 1 FROM worker w WHERE w.id = voice_query.worker_id));

-- ---------------------------------------------------------------- re-render on phrase / scheme change
-- any phrase write queues one (deduplicated) tts_prerender job; the handler renders missing public clips
CREATE FUNCTION tts_phrase_changed() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    INSERT INTO job (id, kind, status, payload, dedupe_key, run_after)
    VALUES (gen_random_uuid(), 'tts_prerender', 'queued', '{"reason":"phrase_change"}'::jsonb, 'tts_prerender', now() + interval '5 seconds')
    ON CONFLICT (kind, dedupe_key) WHERE dedupe_key IS NOT NULL AND status IN ('queued', 'running') DO NOTHING;
    RETURN NULL;
END
$$;
CREATE TRIGGER tts_phrase_prerender AFTER INSERT OR UPDATE ON tts_phrase FOR EACH STATEMENT EXECUTE FUNCTION tts_phrase_changed();

-- a scheme's spoken name follows scheme.name_en / names_i18n, whoever edits the scheme
CREATE FUNCTION scheme_sync_tts_phrases() RETURNS trigger LANGUAGE plpgsql AS
$$
DECLARE l text; t text;
BEGIN
    PERFORM set_config('app.tts_phrase_sync', 'on', true);
    INSERT INTO tts_phrase (phrase_id, lang, text, source, needs_review)
    VALUES ('scheme.' || NEW.code, 'en', NEW.name_en, 'scheme_name', false)
    ON CONFLICT (phrase_id, lang) DO UPDATE SET text = EXCLUDED.text, updated_at = now(), version = tts_phrase.version + 1, deleted_at = NULL
        WHERE tts_phrase.text IS DISTINCT FROM EXCLUDED.text OR tts_phrase.deleted_at IS NOT NULL;
    IF NEW.names_i18n IS NOT NULL AND jsonb_typeof(NEW.names_i18n) = 'object' THEN
        FOR l, t IN SELECT key, value FROM jsonb_each_text(NEW.names_i18n) LOOP
            CONTINUE WHEN l !~ '^[a-z]{2,3}$' OR t IS NULL OR btrim(t) = '';
            INSERT INTO tts_phrase (phrase_id, lang, text, source, needs_review)
            VALUES ('scheme.' || NEW.code, l, t, 'scheme_name', true)
            ON CONFLICT (phrase_id, lang) DO UPDATE SET text = EXCLUDED.text, updated_at = now(), version = tts_phrase.version + 1, deleted_at = NULL
                WHERE tts_phrase.text IS DISTINCT FROM EXCLUDED.text OR tts_phrase.deleted_at IS NOT NULL;
        END LOOP;
    END IF;
    PERFORM set_config('app.tts_phrase_sync', 'off', true);
    RETURN NULL;
END
$$;
CREATE TRIGGER scheme_tts_phrases AFTER INSERT OR UPDATE OF code, name_en, names_i18n ON scheme FOR EACH ROW EXECUTE FUNCTION scheme_sync_tts_phrases();

-- ---------------------------------------------------------------- seed
-- scheme names (en reviewed with the scheme; te/hi as entered in V40, still marked for review)
SELECT set_config('app.role', 'system', true);
INSERT INTO tts_phrase (phrase_id, lang, text, source, needs_review)
SELECT 'scheme.' || s.code, 'en', s.name_en, 'scheme_name', false FROM scheme s WHERE s.deleted_at IS NULL
ON CONFLICT DO NOTHING;
INSERT INTO tts_phrase (phrase_id, lang, text, source, needs_review)
SELECT 'scheme.' || s.code, e.key, e.value, 'scheme_name', true
  FROM scheme s, jsonb_each_text(coalesce(s.names_i18n, '{}'::jsonb)) e
 WHERE s.deleted_at IS NULL AND e.key ~ '^[a-z]{2,3}$' AND btrim(e.value) <> ''
ON CONFLICT DO NOTHING;

-- fixed phrases: English is the reviewed source; te/hi are MACHINE PLACEHOLDERS that a native speaker must review
CREATE TEMP TABLE _seed (phrase_id text, params jsonb, en text, te text, hi text) ON COMMIT DROP;
INSERT INTO _seed VALUES
-- state chips (the same codes as /v1/me/schemes state_chip)
('state.active', '{}', 'You can claim this benefit now.', 'మీరు ఇప్పుడు ఈ ప్రయోజనాన్ని క్లెయిమ్ చేయవచ్చు.', 'आप अभी यह लाभ ले सकते हैं।'),
('state.unlocks_on', '{}', 'This benefit is not open yet.', 'ఈ ప్రయోజనం ఇంకా తెరవబడలేదు.', 'यह लाभ अभी खुला नहीं है।'),
('state.claim_in_progress', '{}', 'Your claim is in progress.', 'మీ క్లెయిమ్ ప్రక్రియలో ఉంది.', 'आपका दावा प्रक्रिया में है।'),
('state.renewal_due', '{}', 'Your registration must be renewed soon.', 'మీ నమోదును త్వరలో పునరుద్ధరించాలి.', 'आपका पंजीकरण जल्द नवीनीकृत करना होगा।'),
('state.not_eligible', '{}', 'You cannot claim this benefit right now.', 'మీరు ప్రస్తుతం ఈ ప్రయోజనాన్ని క్లెయిమ్ చేయలేరు.', 'आप अभी यह लाभ नहीं ले सकते।'),
('state.claimed', '{}', 'You have already claimed this benefit.', 'మీరు ఇప్పటికే ఈ ప్రయోజనాన్ని పొందారు.', 'आप यह लाभ पहले ही ले चुके हैं।'),
-- reason codes (the eligibility engine's reason_code)
('reason.active', '{}', 'You are eligible.', 'మీరు అర్హులు.', 'आप पात्र हैं।'),
('reason.active_unlocked', '{}', 'The waiting period is over.', 'వేచి ఉండే సమయం పూర్తయింది.', 'प्रतीक्षा अवधि पूरी हो गई है।'),
('reason.unlock_wait', '{}', 'It opens after the waiting period from your enrollment.', 'మీ నమోదు తర్వాత వేచి ఉండే సమయం పూర్తయ్యాక ఇది తెరవబడుతుంది.', 'यह आपके पंजीकरण के बाद प्रतीक्षा अवधि पूरी होने पर खुलेगा।'),
('reason.unlock_member', '{}', 'It opens after enough years of membership.', 'తగినన్ని సంవత్సరాల సభ్యత్వం తర్వాత ఇది తెరవబడుతుంది.', 'यह पर्याप्त वर्षों की सदस्यता के बाद खुलेगा।'),
('reason.unlock_age', '{}', 'It opens when you reach the required age.', 'మీరు అవసరమైన వయస్సుకు చేరుకున్నప్పుడు ఇది తెరవబడుతుంది.', 'यह आवश्यक आयु पूरी होने पर खुलेगा।'),
('reason.pending_approval', '{}', 'It opens after the board approves your registration.', 'బోర్డు మీ నమోదును ఆమోదించిన తర్వాత ఇది తెరవబడుతుంది.', 'बोर्ड द्वारा आपका पंजीकरण स्वीकृत होने के बाद यह खुलेगा।'),
('reason.no_registration', '{}', 'Please complete your registration first.', 'దయచేసి ముందుగా మీ నమోదును పూర్తి చేయండి.', 'कृपया पहले अपना पंजीकरण पूरा करें।'),
('reason.lapsed', '{}', 'Your registration has lapsed. Please renew it.', 'మీ నమోదు గడువు ముగిసింది. దయచేసి పునరుద్ధరించండి.', 'आपका पंजीकरण समाप्त हो गया है। कृपया नवीनीकरण करें।'),
('reason.deceased', '{}', 'This benefit does not apply.', 'ఈ ప్రయోజనం వర్తించదు.', 'यह लाभ लागू नहीं होता।'),
('reason.age_exceeded', '{}', 'The age limit has been crossed.', 'వయో పరిమితి దాటింది.', 'आयु सीमा पार हो गई है।'),
('reason.age_unknown', '{}', 'Your age is not on record. Please add your date of birth.', 'మీ వయస్సు నమోదులో లేదు. దయచేసి మీ పుట్టిన తేదీని జోడించండి.', 'आपकी आयु दर्ज नहीं है। कृपया अपनी जन्म तिथि जोड़ें।'),
('reason.no_nominee', '{}', 'Please add a nominee.', 'దయచేసి నామినీని జోడించండి.', 'कृपया एक नामांकित व्यक्ति जोड़ें।'),
('reason.no_dependant', '{}', 'No family member on record meets the conditions.', 'నమోదులో ఉన్న కుటుంబ సభ్యులెవరూ షరతులను పాటించడం లేదు.', 'दर्ज परिवार का कोई सदस्य शर्तें पूरी नहीं करता।'),
('reason.condition_not_met', '{}', 'The conditions for this benefit are not met.', 'ఈ ప్రయోజనానికి షరతులు నెరవేరలేదు.', 'इस लाभ की शर्तें पूरी नहीं हैं।'),
('reason.no_rule', '{}', 'This benefit is not available yet.', 'ఈ ప్రయోజనం ఇంకా అందుబాటులో లేదు.', 'यह लाभ अभी उपलब्ध नहीं है।'),
('reason.claimed', '{}', 'The claim limit has been reached.', 'క్లెయిమ్ పరిమితి చేరుకుంది.', 'दावे की सीमा पूरी हो गई है।'),
-- listen playlist pieces with non-PII parameters
('listen.unlocks_on', '{"date":"date"}', 'It opens on {date}.', 'ఇది {date} న తెరవబడుతుంది.', 'यह {date} को खुलेगा।'),
('listen.renew_by', '{"date":"date"}', 'Renew your registration by {date}.', '{date} లోపు మీ నమోదును పునరుద్ధరించండి.', '{date} तक अपना पंजीकरण नवीनीकृत करें।'),
('listen.amount', '{"amount":"amount_inr"}', 'The amount is {amount} rupees.', 'మొత్తం {amount} రూపాయలు.', 'राशि {amount} रुपये है।'),
('listen.amount_unverified', '{}', 'This amount is not yet confirmed by the board.', 'ఈ మొత్తాన్ని బోర్డు ఇంకా నిర్ధారించలేదు.', 'यह राशि अभी बोर्ड द्वारा पुष्ट नहीं है।'),
-- answers to spoken questions (voice query intents)
('intent.my_schemes', '{}', 'Here are your schemes.', 'ఇవి మీ పథకాలు.', 'ये आपकी योजनाएँ हैं।'),
('intent.claim_status', '{}', 'Here is the status of your claims.', 'ఇది మీ క్లెయిమ్‌ల స్థితి.', 'यह आपके दावों की स्थिति है।'),
('intent.renewal', '{}', 'Here is when to renew your registration.', 'మీ నమోదును ఎప్పుడు పునరుద్ధరించాలో ఇక్కడ ఉంది.', 'यहाँ बताया गया है कि पंजीकरण कब नवीनीकृत करना है।'),
('intent.call_ngo', '{}', 'Calling the helpline.', 'హెల్ప్‌లైన్‌కు కాల్ చేస్తున్నాము.', 'हेल्पलाइन पर कॉल कर रहे हैं।'),
('intent.unknown', '{}', 'Sorry, I did not understand. Please try again.', 'క్షమించండి, నాకు అర్థం కాలేదు. దయచేసి మళ్ళీ ప్రయత్నించండి.', 'माफ़ कीजिए, मैं समझ नहीं पाया। कृपया फिर से कोशिश करें।'),
-- UI
('ui.listen', '{}', 'Listen', 'వినండి', 'सुनें'),
('ui.my_schemes', '{}', 'My schemes', 'నా పథకాలు', 'मेरी योजनाएँ'),
('ui.ask', '{}', 'Ask a question', 'ప్రశ్న అడగండి', 'सवाल पूछें');

INSERT INTO tts_phrase (phrase_id, lang, text, params_schema, source, needs_review)
SELECT phrase_id, 'en', en, params, 'human', false FROM _seed
UNION ALL SELECT phrase_id, 'te', te, params, 'machine_placeholder', true FROM _seed
UNION ALL SELECT phrase_id, 'hi', hi, params, 'machine_placeholder', true FROM _seed
ON CONFLICT DO NOTHING;
