# Migrant Worker Welfare Platform — Architecture & Build Plan

Dec 4, 2026 · @Madhav Baliga

## Summary

Build one backend with three front doors: a worker app (Android + lightweight web), a field tech app (offline-first Android), and an admin console with an AI analyst. The biggest win is the field tech app. It turns a paper form, a phone photo and a voice note into a verified, signed digital record in under five minutes, without changing the paper process the government requires.

Three decisions shape everything else:

1. **Paper stays the source of truth; the app makes a digital twin.** The field tech fills the physical form as today. The app scans it, extracts fields, and attaches voice notes and a signed capture event. Digitisation becomes a side-effect of the existing work, not a separate effort.
2. **Offline-first, sync later.** Field techs work on sites and in camps with patchy networks. Every capture is saved, encrypted, on the device and synced when there is signal. The server never assumes a live connection.
3. **Rules as data, not code.** Scheme eligibility (the 1-year waiting period, death benefit from day one, state-by-state variations) lives in a rules table that admins can update. New schemes should not need an app release.

For a first server project, the plan stays deliberately boring: one well-run Postgres database, a modular monolith, managed cloud services in an Indian region, and strict encryption. That stack can serve 1 crore+ registered workers. The scaling lesson (section 9) explains why, and what to change as you grow.

## Personas and apps

Each persona gets a separate app with a separate login and permission set. All three talk to the same API.

| Persona | Device reality | App | Core jobs |
| --- | --- | --- | --- |
| Worker | Cheap Android (2–3 GB RAM), shared or cracked phones, low literacy, many languages, frequent SIM changes | Android app (under 15 MB) + progressive web app over 2G/3G | See my schemes and when each unlocks; check claim status; update nominee; call or WhatsApp the NGO |
| Field tech | NGO-issued mid-range Android, all-day outdoor use, no signal at many sites | Offline-first Android app on managed devices | Mark attendance; enroll workers; scan forms; record voice notes; follow up on claims |
| Admin | Laptop in the office | Web console | Dashboards, maps, field team oversight, data quality review, AI questions over the data |

**Worker app design rules**

- Login with phone number + OTP, plus a 4-digit PIN for when the SIM changes. Never make Aadhaar the login.
- Voice-first and icon-first: every screen has a "listen" button that reads it out in the worker's language.
- One home screen: a list of schemes, each showing a state chip — *Active now*, *Unlocks on 14 Mar 2027*, *Claim in progress*, *Renewal due*.
- Death benefit shows as *Active now* from the day of enrollment, with the nominee's name, so families know who to call.
- The web version is the same screens as a lightweight PWA (under 200 KB first load), also reachable from a NGO helpline or a cyber café.
- A missed-call or IVR number for workers with no smartphone at all is cheap and worth adding in phase 2.

**Field tech app design rules**

- Everything works offline; a sync indicator shows what is waiting to upload.
- One task per screen, large tap targets, usable with gloves and in sunlight.
- The day starts with check-in and ends with check-out; every capture in between is tied to that shift.

**Admin console design rules**

- Role-based: a district coordinator sees their district; a state head sees the state; only a few super-admins see personal details unmasked.
- Every view of personal data is logged (who looked at whose record, when, why).

## Field capture pipeline

A field tech's enrollment becomes one signed **capture bundle**: form photos, voice notes, GPS, time, and the tech's signature. The bundle is sealed on the phone, synced later, and processed on the server. The tech never retypes the form.

### Attendance: biometric + location + time

- **Biometric:** use the phone's own fingerprint or face unlock (Android BiometricPrompt). It proves the tech is holding their own phone. It does not identify them to the government, and biometric data never leaves the device.
- **Device-bound signing key:** when a tech's phone is enrolled, the app creates a private key inside the phone's secure hardware (Android Keystore / StrongBox). That key can only be used after a biometric unlock. The server stores the matching public key.
- **Check-in event:** `{tech_id, device_id, GPS lat/long + accuracy, timestamp, assigned site, selfie hash}`, signed with that key. The server verifies the signature, the geofence, and the clock.
- **Anti-spoofing:** reject mock-location apps; check Google Play Integrity; compare GPS with cell/Wi-Fi location; flag impossible travel (two sites 80 km apart in 20 minutes).
- **Optional selfie at check-in:** a liveness check against the tech's profile photo stops proxy attendance.

The same key signs every capture bundle during the shift. Each digital record therefore carries a verifiable chain: this tech, on this enrolled phone, unlocked with their fingerprint, at this place and time, created this record.

> **Legal note:** this is a strong technical signature and audit trail. It is not automatically a legally valid electronic signature under the IT Act; that needs a Digital Signature Certificate or Aadhaar eSign. Use the device signature now. Add eSign only if a government office must accept the digital copy itself as signed.

> **Use the NGO's licensed partner for Aadhaar biometric authentication in phase 1.** Run the platform as a Sub-AUA under that partner and use Aadhaar face authentication (ordinary phone camera, no fingerprint scanner) to verify workers at enrollment. Keep the device biometric for tech attendance and signing; it is faster and works offline. Plan for: UIDAI approval of the Sub-AUA appointment with a joint undertaking; recorded consent before every authentication; storing only the UID token or an Aadhaar Data Vault reference, never the raw number; and the partner's security audit checklist. Ask the partner for their onboarding pack in phase 0, since approval sets the earliest go-live date.

### Form capture: paper → structured record

1. Tech fills the government form on paper, as today.
2. App camera finds the page edges, flattens it, and checks sharpness and glare before accepting the photo.
3. Because the form layout is fixed, the server crops each field by its known position (template OCR). This is far more accurate than reading the page freely.
4. Each field is read by handwriting OCR (Indian scripts + English) and a vision AI model, and both readings are compared.
5. Every field gets a confidence score. High-confidence fields are filled automatically. Low-confidence fields are shown to the tech as "please confirm", side by side with the cropped image.
6. Validation runs: Aadhaar checksum, phone number format, age 18–60, IFSC lookup, date logic.
7. The original image is kept permanently as evidence, linked to the record.

### Voice notes in any language → English

1. Tech taps record and the worker speaks in their own language or dialect ("my wife is Sunita, two children, I came from Gaya in March").
2. Audio is saved and encrypted on the phone, then uploaded when there is signal.
3. Server pipeline: language detection → speech-to-text in that language → translation to English → an AI model pulls out structured facts (names, relations, dates, places, skills).
4. Extracted facts appear as *suggestions* on the record (for example, a draft dependant "Sunita, spouse"). The tech or a reviewer accepts them; nothing is auto-committed.
5. Store three layers: original audio, original-language transcript, and English text. English is the working language; the originals are the evidence if a translation is disputed.

**Speech and translation engines:** start with [Bhashini](https://apolitical.co/en/navigator/case-studies/india-using-ai-to-make-government-services-available-in-22-languages), the government's free language platform covering 22 scheduled languages, alongside an open model such as AI4Bharat's IndicConformer that you can host yourself. Coverage of migrant dialects (Bhojpuri, Santali, Sadri, Gondi) is uneven, so measure accuracy on real recordings from your own workers before committing.

### What the tech sees at the end

A single review screen: form image on top, extracted fields below with confidence colours, voice-note suggestions to accept, and a **Sign and submit** button that asks for a fingerprint. Target: under 5 minutes per enrollment after the paper form is done.

## Data model

The schema has five groups: people (workers, dependants, nominees), enrollment and benefits, field capture evidence, field team (employees, attendance, performance), and governance (consent, audit). It is written for PostgreSQL.

Conventions used throughout:

- IDs are UUIDv7: unique across offline devices, and sortable by time.
- Columns ending in `_enc` are encrypted by the application before they reach the database (see section 7). Columns ending in `_bidx` are keyed hashes of the same value, so you can search for an exact match ("find this phone number") without decrypting.
- Every table has `created_at`, `updated_at`, `created_by`, and `version` (for offline sync conflict detection). They are omitted below for brevity.
- Records are never hard-deleted; they get `deleted_at` and a reason. Erasure requests are handled by crypto-shredding (destroy that person's key).

### People

```sql
CREATE TABLE worker (
  id                     uuid PRIMARY KEY,
  -- Form XXVII item 1
  full_name_enc          bytea NOT NULL,
  name_bidx              bytea,               -- normalised-name hash for dedupe
  phone_enc              bytea,
  phone_bidx             bytea UNIQUE,
  photo_object_key       text,                -- passport photo, encrypted object
  -- header: ID cards (copies attached on paper)
  aadhaar_last4          char(4),             -- never the full number in clear
  aadhaar_ref_enc        bytea,               -- full number, separate key, restricted
  ration_card_no_enc     bytea,
  ration_card_bidx       bytea,
  voter_id_enc           bytea,               -- listed as an enclosure
  eshram_uan_enc         bytea,               -- not on the form; optional
  -- item 2: required by the form; restricted, aggregate-only in analytics
  social_category_enc    bytea,               -- SC / ST / BC / Minorities / Others
  -- item 3
  dob_enc                bytea,
  age_declared           smallint,            -- form allows age instead of DOB
  birth_year             smallint,            -- derived, for analytics
  gender                 text,                -- not on the form; tech records it
  -- item 4
  father_or_husband_enc  bytea,
  -- items 7 and 8
  permanent_address_enc  bytea,
  present_address_enc    bytea,
  present_district       text,                -- clear text, for maps
  current_site_id        uuid REFERENCES site(id),
  -- items 9 and 10
  employer_name          text,                -- organisation, not a person
  employer_address       text,
  trade                  text,                -- mason, carpenter, centring, painter,
                                              -- electrician, plumber, labourer, other
  work_duration_value    smallint,            -- declaration: worked for ( ) ...
  work_duration_unit     text,                -- days / months / years
  -- item 11: the form has no IFSC; derive it from bank + branch later
  bank_account_enc       bytea,
  bank_name              text,
  bank_branch            text,
  bank_village_town      text,
  ifsc                   text,
  -- item 12: insurance already held
  has_janashree_bima     boolean,
  has_aam_aadmi_bima     boolean,             -- includes Indira Bima Yojana
  has_aarogyasri         boolean,
  -- item 13: migrant details
  is_migrant             boolean NOT NULL DEFAULT false,
  origin_village_town    text,
  origin_district        text,
  origin_state           text,
  migration_notes_en     text,                -- 'details of place migrated from'
  preferred_language     text,                -- ISO 639, e.g. 'te','hi','bho','or'
  status                 text NOT NULL        -- draft, active, lapsed, deceased
);

CREATE TABLE dependant (                       -- item 5: name, relationship, age
  id               uuid PRIMARY KEY,
  worker_id        uuid NOT NULL REFERENCES worker(id),
  full_name_enc    bytea NOT NULL,
  relation         text NOT NULL,             -- spouse, son, daughter, mother, father
  age_at_capture   smallint,                  -- the form records age, not DOB
  captured_on      date NOT NULL,             -- so age can be rolled forward
  dob_enc          bytea,                     -- if known later (scholarships)
  gender           text,
  is_student       boolean,
  school_class     text,
  disability       boolean
);

CREATE TABLE nominee (                         -- item 6
  id                 uuid PRIMARY KEY,
  worker_id          uuid NOT NULL REFERENCES worker(id),
  dependant_id       uuid REFERENCES dependant(id),
  full_name_enc      bytea NOT NULL,
  father_or_husband_enc bytea,
  age                smallint,
  relation           text NOT NULL,
  phone_enc          bytea,                   -- not on the form; ask for it
  share_percent      numeric(5,2) NOT NULL DEFAULT 100 CHECK (share_percent > 0),
  is_minor           boolean NOT NULL DEFAULT false,
  guardian_name_enc  bytea,
  bank_account_enc   bytea,
  ifsc               text
);
-- Form rule: only the spouse may be nominee; someone else only if there is no spouse.
-- Validation warns when a spouse dependant exists but the nominee is not the spouse.
-- Shares per worker sum to 100.
```

### Enrollment, schemes and claims

```sql
CREATE TABLE enrollment (
  id                  uuid PRIMARY KEY,
  worker_id           uuid NOT NULL REFERENCES worker(id),
  board               text NOT NULL,      -- 'TS-BOCWWB' (Form XXVII), later others
  form_code           text NOT NULL,      -- 'TS-FORM-XXVII'
  application_no      text,               -- filled by the office
  registration_no     text,               -- filled by the office
  acknowledgement_no  text,               -- from the tear-off receipt
  membership_term     text NOT NULL,      -- '1y' or '5y'
  registration_fee_inr smallint,          -- 50 on the current form
  membership_fee_inr  smallint,           -- 12 (1 year) or 60 (5 years)
  fee_paid_on         date,
  declared_on         date,               -- worker's declaration date
  declared_place      text,
  signature_type      text,               -- signature / thumb impression
  documents_attached  text[],             -- photos, ration, voter_id, aadhaar, other_id
  enrolled_on         date,               -- date the board approves
  valid_until         date,               -- enrolled_on + term
  renewal_due_on      date,               -- valid_until - 30 days
  capture_bundle_id   uuid REFERENCES capture_bundle(id),
  status              text NOT NULL       -- captured, submitted, approved, rejected, lapsed
);

CREATE TABLE scheme (
  id            uuid PRIMARY KEY,
  code          text UNIQUE NOT NULL,     -- 'DEATH_NATURAL', 'EDU_SCHOLARSHIP'
  name_en       text NOT NULL,
  names_i18n    jsonb,                    -- {'hi': '...', 'te': '...'}
  board         text NOT NULL,
  state         text,
  benefit_type  text,                     -- cash, insurance, in-kind
  amount_inr    integer
);

CREATE TABLE scheme_rule (
  id                uuid PRIMARY KEY,
  scheme_id         uuid NOT NULL REFERENCES scheme(id),
  waiting_days      integer NOT NULL DEFAULT 365,   -- 0 for death benefit
  min_age           smallint,
  max_age           smallint,
  applies_to        text NOT NULL,       -- worker, dependant, nominee
  conditions        jsonb,                -- extra rules, see section 5
  effective_from    date NOT NULL,
  effective_to      date
);

CREATE TABLE eligibility (                -- computed, refreshed nightly + on change
  worker_id    uuid REFERENCES worker(id),
  scheme_id    uuid REFERENCES scheme(id),
  state        text NOT NULL,             -- active, unlocks_on, not_eligible, claimed
  unlocks_on   date,
  reason       text,
  PRIMARY KEY (worker_id, scheme_id)
);

CREATE TABLE claim (
  id            uuid PRIMARY KEY,
  worker_id     uuid NOT NULL REFERENCES worker(id),
  scheme_id     uuid NOT NULL REFERENCES scheme(id),
  claimant_type text NOT NULL,            -- worker, nominee, dependant
  claimant_id   uuid,
  filed_on      date,
  status        text NOT NULL,            -- draft, filed, under_review, paid, rejected
  amount_inr    integer,
  board_ref_no  text,
  last_followup_at timestamptz
);
```

### Field capture evidence

```sql
CREATE TABLE capture_bundle (
  id             uuid PRIMARY KEY,
  tech_id        uuid NOT NULL REFERENCES field_tech(id),
  device_id      uuid NOT NULL REFERENCES device(id),
  shift_id       uuid REFERENCES shift(id),
  worker_id      uuid REFERENCES worker(id),
  captured_at    timestamptz NOT NULL,    -- device clock
  received_at    timestamptz,             -- server clock
  lat            double precision,
  lng            double precision,
  gps_accuracy_m real,
  payload_hash   bytea NOT NULL,          -- SHA-256 of all contents
  signature      bytea NOT NULL,          -- signed by device key
  sig_verified   boolean,
  review_status  text NOT NULL            -- pending, auto_ok, needs_review, accepted
);

CREATE TABLE document_scan (
  id              uuid PRIMARY KEY,
  bundle_id       uuid NOT NULL REFERENCES capture_bundle(id),
  doc_type        text NOT NULL,          -- bocw_form_page1, aadhaar_card, passbook
  object_key      text NOT NULL,          -- encrypted image in storage
  ocr_engine      text,
  ocr_raw         jsonb                   -- per-field value + confidence + crop box
);

CREATE TABLE voice_note (
  id                  uuid PRIMARY KEY,
  bundle_id           uuid NOT NULL REFERENCES capture_bundle(id),
  audio_object_key    text NOT NULL,
  duration_s          real,
  detected_language   text,
  transcript_orig_enc bytea,
  transcript_en_enc   bytea,
  asr_confidence      real,
  extracted_facts     jsonb               -- suggestions, accepted or not
);

CREATE TABLE field_value (                -- one row per form field, with provenance
  id           uuid PRIMARY KEY,
  bundle_id    uuid NOT NULL REFERENCES capture_bundle(id),
  field_key    text NOT NULL,             -- 'worker.full_name', 'nominee[0].relation'
  value_enc    bytea,
  source       text NOT NULL,             -- ocr, voice, typed, corrected
  confidence   real,
  confirmed_by uuid                       -- tech or reviewer
);
```

### Field team

```sql
CREATE TABLE field_tech (
  id                 uuid PRIMARY KEY,
  employee_code      text UNIQUE NOT NULL,
  full_name          text NOT NULL,
  phone_enc          bytea,
  email              text,
  role               text NOT NULL,       -- field_tech, supervisor, coordinator
  reports_to         uuid REFERENCES field_tech(id),
  home_district      text,
  assigned_region_id uuid REFERENCES region(id),
  languages          text[],              -- languages they can interview in
  joined_on          date,
  employment_type    text,                -- staff, contract, volunteer
  emergency_contact_enc bytea,
  blood_group        text,
  training_completed jsonb,               -- [{module, date, score}]
  status             text NOT NULL        -- active, on_leave, exited
);

CREATE TABLE device (
  id              uuid PRIMARY KEY,
  tech_id         uuid REFERENCES field_tech(id),
  model           text,
  android_version text,
  public_key      bytea NOT NULL,         -- verifies capture signatures
  enrolled_at     timestamptz,
  revoked_at      timestamptz             -- lost or stolen phone
);

CREATE TABLE shift (                      -- attendance
  id              uuid PRIMARY KEY,
  tech_id         uuid NOT NULL REFERENCES field_tech(id),
  site_id         uuid REFERENCES site(id),
  check_in_at     timestamptz NOT NULL,
  check_in_lat    double precision,
  check_in_lng    double precision,
  check_in_sig    bytea NOT NULL,
  check_out_at    timestamptz,
  check_out_sig   bytea,
  in_geofence     boolean,
  integrity_flags text[]                  -- mock_location, clock_skew, impossible_travel
);

CREATE TABLE tech_daily_metrics (         -- rolled up nightly
  tech_id              uuid REFERENCES field_tech(id),
  day                  date,
  hours_on_site        real,
  enrollments          integer,
  median_capture_min   real,
  fields_corrected_pct real,              -- data quality
  bundles_rejected     integer,
  claims_followed_up   integer,
  km_travelled         real,
  PRIMARY KEY (tech_id, day)
);

CREATE TABLE performance_review (
  id           uuid PRIMARY KEY,
  tech_id      uuid NOT NULL REFERENCES field_tech(id),
  period_start date,
  period_end   date,
  reviewer_id  uuid REFERENCES field_tech(id),
  scores       jsonb,                     -- {quality, volume, worker_feedback}
  notes        text
);
```

### Places, consent and audit

```sql
CREATE TABLE region (id uuid PRIMARY KEY, state text, district text, parent_id uuid);
CREATE TABLE site (
  id uuid PRIMARY KEY, region_id uuid REFERENCES region(id),
  name text, site_type text,              -- construction site, labour camp, naka
  geofence geography(Polygon)             -- PostGIS
);

CREATE TABLE consent (
  id            uuid PRIMARY KEY,
  worker_id     uuid NOT NULL REFERENCES worker(id),
  purpose       text NOT NULL,            -- enrollment, benefit_tracking, research
  notice_version text NOT NULL,
  language      text NOT NULL,
  given_at      timestamptz NOT NULL,
  method        text NOT NULL,            -- thumbprint_on_form, voice_recorded, app_tap
  evidence_key  text,                     -- recording or scan of the signed consent
  withdrawn_at  timestamptz
);

CREATE TABLE audit_log (                  -- append-only
  id          bigserial PRIMARY KEY,
  at          timestamptz NOT NULL DEFAULT now(),
  actor_type  text, actor_id uuid,
  action      text,                       -- view, create, update, export, ai_query
  entity      text, entity_id uuid,
  reason      text,
  ip          inet,
  prev_hash   bytea, row_hash bytea       -- hash chain: tampering is detectable
);
```

### Form XXVII field map (Telangana BOCW)

The pilot form is the Telangana Building and Other Construction Workers Welfare Board's **Form XXVII**: two pages plus a tear-off receipt, printed in Telugu. OCR therefore has to read Telugu labels and handwriting in Telugu or English. Each page gets its own OCR template.

| Form item | Stored in | Captured by | Notes |
| --- | --- | --- | --- |
| Application / Registration No. | `enrollment.application_no`, `registration_no` | Office, later | Blank at capture; filled when the board responds |
| Ration / Aadhaar Card No. | `worker.ration_card_no_enc`, `aadhaar_ref_enc` | OCR + card photo | Mask Aadhaar to last 4 everywhere on screen |
| Photo | `worker.photo_object_key` | Camera | Also crop the pasted photo from the scan |
| 1. Name, phone | `worker.full_name_enc`, `phone_enc` | OCR, confirm | Transliterate Telugu to English; keep the original script |
| 2. Caste / community | `worker.social_category_enc` | OCR checkbox | Required by the form. Restricted field, never shown in lists, aggregate-only in analytics |
| 3. Age / DOB | `dob_enc` or `age_declared` | OCR | Either is accepted |
| 4. Father / husband | `father_or_husband_enc` | OCR |  |
| 5. Dependants | `dependant` rows | OCR table + voice | Age, not DOB; voice notes fill gaps |
| 6. Nominee | `nominee` row | OCR | Spouse-only rule checked |
| 7–8. Addresses | `permanent_address_enc`, `present_address_enc` | OCR | Present district stored in clear for maps |
| 9. Employer | `employer_name`, `employer_address` | OCR | Links to the site record |
| 10. Nature of work | `trade` | OCR + picker | Normalised to a fixed list |
| 11. Bank | `bank_*` fields | OCR + passbook photo | No IFSC on the form; derive from branch |
| 12. Insurance held | `has_*` booleans | OCR checkboxes | Used to avoid duplicate enrolment advice |
| 13. Migrant details | `is_migrant`, `origin_*` | OCR + voice | Voice notes usually say this best |
| Work duration declaration | `work_duration_value`, `_unit` | OCR | Stands in for the 90-day work certificate |
| Place, date, signature | `enrollment.declared_*`, `signature_type` | OCR + crop | Signature or thumb image kept as evidence |
| Fees (₹50 + ₹12 or ₹60) | `enrollment.*_fee_inr`, `membership_term` | Tech selects | Term sets `valid_until` and the renewal alert |
| Acknowledgement slip | `enrollment.acknowledgement_no` | Photo of slip | App also sends the worker an SMS receipt |

Two things the form does not collect but the platform needs: the worker's gender and the nominee's phone number. The field tech app asks for both as extra fields; they are not written onto the paper form.

## Benefits eligibility engine

Eligibility is computed from rules stored in `scheme_rule`, not hard-coded. The worker app shows the result of that computation, so a worker always sees the same answer the admins see.

How a rule reads:

| Scheme | Waiting period | Applies to | Extra conditions |
| --- | --- | --- | --- |
| Death benefit (natural or accidental) | 0 days | Nominee | Enrollment approved, not lapsed |
| Education scholarship | 365 days | Dependant | Child is a student; class within range |
| Maternity benefit | 365 days | Worker or spouse | Limited to first two deliveries (varies by state) |
| Pension | Minimum years of membership | Worker | Age 60+ |

The exact numbers vary by state welfare board. Enter them per board in the rules table, and have someone at the NGO verify each one against that board's current notification.

**How it runs**

1. Any change to a worker, dependant, enrollment or rule puts that worker on a recompute queue.
2. A small job evaluates every rule for that worker and writes rows to `eligibility` with a state, an unlock date, and a plain-language reason ("Unlocks 14 Mar 2027 — 1 year after enrollment").
3. A nightly job recomputes everyone whose unlock date is today. It also sends a push or SMS in their language: "Your children's scholarship is now available."
4. Rules have `effective_from` / `effective_to` dates, so you can answer "what was this worker eligible for on the day of the accident?" That matters for claims.

**Renewal is the hidden risk.** Registration lapses if not renewed, and lapsed workers lose benefits, including the death benefit. The engine should treat "renewal due in 30 days" as its most important alert, for the worker and for the field tech who enrolled them.

## Admin dashboards and AI assistant

Admins get four standing views and one AI assistant. All of them read from an analytics copy of the data that holds no names, phone numbers or Aadhaar details.

**Standing views**

- **Coverage map:** registered workers by district and site, against estimated workers present. Shows where enrollment is thin.
- **Funnel:** met → form filled → submitted to board → approved → benefit claimed → paid, with drop-off at each step and median days between steps.
- **Field team:** attendance, hours on site, enrollments per day, correction rate (a data quality proxy), and flagged check-ins.
- **Risk and renewals:** workers whose registration lapses in the next 30/60/90 days; claims stuck for more than 30 days; dependants about to age out of a scheme.

**AI assistant ("ask the data")**

Admins type or speak a question: "Which districts in Telangana had the most lapsed registrations last quarter, and which techs cover them?" The assistant answers with a number, a chart, and the query it ran.

How to make it safe and trustworthy:

1. **It only sees the analytics layer.** Use a curated set of views (a semantic layer) with documented columns: `enrollments_by_district_month`, `claims_funnel`, `tech_daily_metrics`. No raw personal data, ever.
2. **It writes SQL; the database runs it read-only**, with a row limit and a timeout, under the admin's own permissions. A district coordinator's question can only see their district.
3. **It always shows its working:** the SQL, the rows behind the chart, and a one-line caveat when the data is incomplete ("3 techs have not synced since Monday").
4. **Small numbers are suppressed.** Any group with fewer than 10 workers shows "<10", so nobody can single out an individual.
5. **Every question is logged** in `audit_log` with action `ai_query`.
6. **Actions need a human.** The assistant can *draft* an SMS campaign or a task list for techs, but a person approves before anything is sent.

A well-documented semantic layer is what makes the AI accurate. Treat the view and column descriptions as product work, not an afterthought.

## Security, privacy and compliance

The NGO will be a **data fiduciary** under India's DPDP Act, holding sensitive data on very vulnerable people, including children. Design for that from day one. Retrofitting privacy into a live system with lakhs of records is far harder.

### Encryption

| Layer | What to do |
| --- | --- |
| In transit | TLS 1.3 everywhere. Certificate pinning in the Android apps. No plain HTTP even inside the cloud network. |
| On the phone | All queued captures in an encrypted database (SQLCipher) and encrypted files, keyed from Android Keystore. Wipe remotely when a device is revoked. |
| Database at rest | Cloud disk encryption (on by default) plus field-level encryption for personal fields (`_enc` columns). A database dump on its own reveals nothing. |
| Files at rest | Form images and audio in object storage, each encrypted with its own data key. |
| Keys | Envelope encryption with the cloud key management service (KMS), keys held in an Indian region. One data key per worker makes erasure possible: delete the key and the data is unreadable everywhere, backups included. |
| Aadhaar | Separate key, separate permission, separate audit. Show only the last 4 digits in every interface. |

### Access

- Single sign-on with two-factor authentication for all admins and engineers.
- Role- and region-based access enforced in the database itself (Postgres row-level security), not just in the app.
- No engineer has standing access to production personal data. Access is time-boxed, requested and logged.
- Hash-chained audit log for every view, export and AI query.

### DPDP Act checklist

The [DPDP Rules were notified in November 2025](https://static.pib.gov.in/WriteReadData/specificdocs/documents/2025/nov/doc20251117695301.pdf) with an 18-month phase-in, and [most obligations apply from 13 May 2027](https://www.barandbench.com/amp/story/law-firms/view-point/meity-notifies-final-digital-personal-data-protection-rules-2025). Build to the full standard now; your launch will land close to that date.

- [ ] Consent notice in the worker's language, read aloud, with consent captured as a thumbprint on the form and a recording.
- [ ] Separate consent for each purpose: enrollment, benefit tracking, anonymous research.
- [ ] Dependants under 18: the parent or guardian (usually the worker) consents on their behalf; record that explicitly.
- [ ] Worker can see, correct and withdraw from the worker app or by calling the NGO.
- [ ] Grievance officer named, with a phone number in every app.
- [ ] Breach response plan: detect, contain, notify the Data Protection Board and affected people; run a drill twice a year.
- [ ] Retention policy per data type. Raw audio may not need to be kept forever once the transcript is confirmed.
- [ ] Contracts with every processor (cloud, OCR, speech, AI) stating data stays in India and is not used for training.

### Telemetry without surveillance

Collect what improves the service; avoid what tracks people.

- **App health:** crashes, slow screens, sync failures, battery use. Never include personal data in logs. Scrub them automatically.
- **Field operations:** shift GPS only during working hours, only for staff, and say so in their employment terms. No tracking outside shifts.
- **Workers:** no location tracking at all. Only the site recorded at enrollment.
- **Product analytics:** counts of feature use, aggregated, without device fingerprinting.

Your "no selling data" promise should be written into a public data policy and into the NGO's governance documents, not just stated.

## Reference architecture and tech stack

All four apps call one stateless API. Uploads land in storage and a queue in under a second; OCR, speech, eligibility and notifications run afterwards on workers that scale on their own.

&#91;embedded content: system architecture · 4 apps, 1 API, async workers\]

Admins reach analytics only through the API, and the analytics copy never holds names or contact details.

| Layer | Recommended pick | Why |
| --- | --- | --- |
| Cloud | AWS (Mumbai + Hyderabad) or Google Cloud (Mumbai + Delhi) | Data stays in India; two regions for disaster recovery |
| Android apps | Kotlin + Jetpack Compose, Room + SQLCipher, WorkManager for sync | Native performance on cheap phones; encrypted offline store; reliable background upload |
| Worker web | Lightweight PWA (SvelteKit or Preact) | Small first load; works on old browsers |
| Admin console | React + D3 + MapLibre | Full control over custom charts (funnels, coverage maps, eligibility timelines); free maps. Build a small shared chart library early so each dashboard isn't hand-coded |
| Backend | Kotlin + Ktor (or Python + FastAPI if the team is Python-first) | Shares data models and skills with the Android apps |
| Database | Managed PostgreSQL 16+ with PostGIS and row-level security | One proven database handles records, geography and permissions |
| Queue | Managed queue (SQS or Pub/Sub); a Postgres-based queue is fine at first | Decouples uploads from slow processing |
| Files | S3 or Cloud Storage, India region, per-object encryption | Cheap, durable, lifecycle rules for old audio |
| Keys | Cloud KMS, India region | Envelope encryption and crypto-shredding |
| Analytics | Start: read replica + curated views + Metabase. Later: ClickHouse or BigQuery | Avoid a data warehouse until queries hurt |
| Admin login | Keycloak or the cloud's identity service, with 2FA | SSO and roles in one place |
| Field devices | Android Enterprise / MDM | Lock down, push updates, wipe lost phones |
| Observability | OpenTelemetry + Grafana stack; Sentry for app crashes | Metrics, logs and traces from day one |
| Delivery | Terraform + GitHub Actions; separate staging and production | Repeatable environments, reviewed changes |

## Lesson: building for 1 crore+ users

The main lesson: 1 crore *registered* users is a data problem far more than a traffic problem. A well-built boring system handles the traffic. What hurts is a schema, sync design or backup plan that fails at 100 million rows.

### 1. Do the arithmetic before choosing tools

These are illustrative assumptions; replace them with your own numbers as you learn.

| Quantity | Assumption | Result |
| --- | --- | --- |
| Registered workers | 1 crore | 10,000,000 |
| Daily active workers | 3% open the app | \~3 lakh per day |
| Requests | 20 per active user | \~60 lakh/day ≈ 70 per second on average |
| Peak | 10× average (mornings, after an SMS blast) | \~700 per second |
| Field techs | 2,000 techs × 30 enrollments/day | 60,000 bundles/day |
| Storage per worker | 3 form pages + photo + 2 min audio | \~2 MB |
| Total file storage | 1 crore × 2 MB | \~20 TB, growing |
| Largest table | eligibility: workers × \~30 schemes | \~30 crore rows |

700 requests per second is well within one solid Postgres database and a handful of app servers. The real pressure points are the 30 crore-row tables, 20 TB of files, and the OCR and speech workload.

### 2. Start with a modular monolith

One codebase, one deployable, with clear internal modules: `identity`, `enrollment`, `eligibility`, `capture`, `field_ops`, `analytics`. Microservices add network failures, deployment complexity and distributed debugging that a small team cannot afford. Split a module out only when it has a real reason. The OCR/speech workers are the first candidate, since they need GPUs or external APIs and scale differently.

### 3. Keep app servers stateless

No session or file lives on a server. State lives in exactly three places: Postgres (records), object storage (files), and a queue (work waiting to be done). Then you can add or remove servers freely, and a crashed server loses nothing.

### 4. Push slow work to queues

The phone uploads a bundle and gets "received" back in under a second. OCR, speech-to-text, translation, eligibility recompute and notifications all happen afterwards, from a queue, by workers you can scale separately. If the speech provider is down for an hour, the queue just grows and drains later; nobody's upload fails.

### 5. Make offline sync idempotent

This is the hardest correctness problem in your system. A phone on a bad network will send the same bundle twice, or three times, or send it a week late.

- Every bundle carries a client-generated UUID. The server treats a repeat as "already have it" and returns success.
- Every record carries a `version`. If two techs edit the same worker offline, the server detects the conflict and sends it to a review queue instead of silently overwriting.
- Never trust the phone's clock alone; store both device time and server receipt time.

### 6. Make reads cheap

Most worker traffic is "show me my schemes". Precompute it (the `eligibility` table) so that screen is a single indexed lookup. Add a cache and a read replica when monitoring says so, not before.

### 7. Partition the giant tables

Partition `audit_log` and telemetry by month and move old partitions to cheap storage. Partition `eligibility` by state. Watch index sizes; a 30 crore-row table with five careless indexes becomes slow to write.

### 8. Expect spikes you caused yourself

An SMS to 50 lakh workers saying "check your benefits" creates a traffic spike you designed. Send campaigns in waves, rate-limit per user, and keep the worker app's home screen servable from cache even if the database is struggling.

### 9. Observe everything, from day one

- **Metrics:** request rate, error rate, latency (p50/p95/p99), queue depth, sync backlog per device.
- **Logs:** structured, with request IDs, scrubbed of personal data.
- **Traces:** follow one bundle from upload to final record.
- **Targets (SLOs):** for example, 99.5% of worker app requests under 1 second; 95% of bundles processed within 15 minutes. Alert on those, not on CPU graphs.

### 10. Backups are only real once restored

Continuous database backup with point-in-time recovery, a copy in a second Indian region, and a restore drill every quarter. Decide your tolerances in writing: how much data you could lose (for example, 5 minutes) and how long you could be down (for example, 4 hours).

### 11. Load-test at 10× before you need it

Generate a fake dataset of 1 crore workers in a staging environment and run synthetic traffic at 10× your expected peak. Things that break in staging are cheap; the same breakage in production costs trust you cannot easily rebuild with this user group.

### What usually breaks first, in order

1. A missing index on a growing table.
2. Too many database connections (fix: a connection pooler such as PgBouncer).
3. Offline sync duplicates and conflicts.
4. A slow external dependency (OCR, SMS gateway) with no timeout or queue in front of it.
5. Storage costs creeping up unnoticed.

## Roadmap, team and open questions

Build the field tech app and the worker app in parallel from month 2, both piloted in the same district. Workers enrolled in the pilot see their schemes as soon as their record syncs. The two apps share one Kotlin data module, so validation rules stay identical on both.

&#91;embedded content: 12-month roadmap · 4 phases, 3 gates\]

Each gate is a go/no-go check. The 5-minute target is a proposal to confirm against how long enrollment takes today.

### Smallest team that can do this well

| Role | Load | Focus |
| --- | --- | --- |
| Tech lead / backend | Full-time | API, database, sync, security |
| Android developer | Full-time | Two developers: one on the field tech app, one on the worker app, sharing a Kotlin data module |
| Full-stack developer | Full-time from phase 1 | Admin console, PWA, dashboards |
| Product + design lead | Full-time (you) | Field research, flows, language and voice UX |
| ML / language engineer | Part-time, phase 0–1 | OCR templates, speech accuracy tests |
| DevOps / security | Part-time or contractor | Cloud setup, monitoring, audits |
| NGO field operations lead | Part-time | Pilot techs, training, feedback loop |
| Privacy counsel | A few days per phase | Notices, consent, processor contracts |

The biggest running costs will be speech and OCR processing per enrollment, file storage, and SMS. Bhashini is free to use, and AWS, Google and Microsoft all run nonprofit credit programmes worth applying to early.

### Using Claude for the build

- **Claude Code with Sonnet** for day-to-day repo work: scaffolding the API modules, migrations, Android screens, tests.
- **Opus (or Fable)** for the decisions that are expensive to undo: threat model, sync and conflict design, schema reviews, the DPDP compliance pass.
- **This chat app** for iterating on screen designs and dashboard layouts as live previews.

### Open questions to settle first

- [ ] Form settled for the pilot: Telangana BOCW Form XXVII. Will other states' boards be added later?
- [ ] Which legal entity is the data fiduciary, and who signs the processor contracts?
- [ ] Who owns the field techs' phones: the NGO (recommended) or the techs?
- [ ] Which 5 languages or dialects cover most of your workers? This sets the speech test set.
- [ ] Does any board accept digital submissions or an API today, or is paper the only route?
- [ ] Is e-Shram registration also in scope, alongside the state board?
