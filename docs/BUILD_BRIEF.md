# Build brief (verbatim requirements + engineering conventions)

Source of truth order: (1) this brief's "Latest addendum" and "Original brief", (2) `docs/architecture.md`
(personas, data model, Form XXVII field map, eligibility, security, scale), (3) the English form
`docs/forms/TS_BOCW_Form_XXVII_EN.pdf` (paper original is Telugu: `docs/forms/TS_BOCW_Form_XXVII_TE_original.pdf`).
Where the brief and the architecture doc conflict, the brief wins. Do not stop to ask questions: choose the sensible
option and log it as one line in `docs/DECISIONS.md` (decision, reason).

## Original brief

You are building the backend for a welfare platform for an Indian NGO that enrolls construction and migrant workers in
government welfare-board schemes. There are no other engineers: you are the whole backend team. The UI is being designed
separately, so the OpenAPI spec you produce is the contract the apps will be built against.

### Stack (fixed)
- Kotlin + Spring Boot 3, Gradle Kotlin DSL, JDK 21. Multi-module:
  - `shared-model`: pure Kotlin (no Spring, Kotlin Multiplatform-ready). Data classes, enums and ALL validation rules
    (Aadhaar Verhoeff checksum, Indian phone format, age 18-60, IFSC format, nominee shares sum to 100, minor nominee needs
    guardian). Android apps will reuse it, so ZERO JVM-only dependencies (no java.*, no kotlin.jvm-only APIs in commonMain-style code;
    use kotlin-stdlib only. Avoid java.time: use kotlinx-datetime or a tiny own LocalDate implementation).
  - `api`: Spring Boot modular monolith. Packages: identity, enrollment, eligibility, capture, fieldops, claims, analytics, audit, crypto.
- `ml-worker/`: Python 3.12 + FastAPI service that processes OCR and speech jobs.
- PostgreSQL 16 + PostGIS, Flyway migrations, jOOQ or Spring Data JDBC (no JPA).
- Job queue: a Postgres table using `FOR UPDATE SKIP LOCKED` (no extra infrastructure for now).
- File storage: S3 API, MinIO locally.
- docker-compose.yml for local dev: postgres+postgis, minio, api, ml-worker.

### Security (non-negotiable)
- Envelope encryption: a `KeyService` interface with a local implementation (master key from env) and an AWS KMS implementation
  stub. Each worker gets their own data key. Encrypt every `_enc` column in the application before it is written. `_bidx`
  columns hold HMAC-SHA256 hashes of the normalised value, for exact-match lookup. Erasure = delete that worker's data key
  (crypto-shredding), with a test proving the data becomes unreadable.
- Aadhaar: store only `aadhaar_last4` plus an encrypted reference under a separate key. Aadhaar face authentication goes through
  the NGO's licensed partner (we act as their Sub-AUA). Build only an `AadhaarAuthProvider` interface with a mock implementation; make no real calls.
- Postgres row-level security by region for admin roles. Roles: super_admin, state_admin, district_coordinator, field_tech, worker.
- Append-only `audit_log` with a hash chain (each row stores the previous row's hash). Log every read of personal data, every export and every AI query.
- Never put personal data in logs. Structured JSON logs with request IDs, plus a log scrubber and a test for it.
- TLS is handled at the edge; the API assumes HTTPS only.

### Features, in build order (commit after each, with passing tests)
1. Project skeleton, docker-compose, Flyway migrations for the full schema in the doc, `shared-model` with validation and unit tests, OpenAPI served at /docs, GitHub Actions CI (build + tests with Testcontainers).
2. Crypto module: KeyService, field encryption, blind index, crypto-shred.
3. Identity: worker login (phone OTP with `OtpSender` interface + mock, plus 4-digit PIN fallback; issue JWTs). Field tech device enrollment: device registers an ECDSA P-256 public key (Android Keystore); device revocation. Admin login: stub OIDC-ready JWT login.
4. Field ops: `POST /v1/shifts/check-in` and `/check-out`. Payload is canonical JSON signed by the device key: tech_id, device_id, lat, lng, accuracy, device timestamp, site_id. Verify signature. Check PostGIS geofence. Integrity flags: clock_skew over 5 min, impossible_travel (implied speed over 120 km/h since last event), mock_location if client reports it.
5. Capture: `POST /v1/bundles` idempotent on client-generated UUIDv7 (repeat returns 200 with existing record). Files go to presigned S3 upload URLs. Verify bundle signature against `payload_hash`, store it, enqueue OCR and ASR jobs. `GET /v1/bundles/{id}` returns status plus extracted fields with confidence.
6. ml-worker: pulls jobs and calls adapters behind interfaces: `OcrEngine`, `AsrEngine`, `Translator`, `FactExtractor`. Mock adapters returning realistic fake output, plus a Bhashini adapter skeleton configured from env. Config flag `ALLOW_NON_INDIA_ENDPOINTS=false` blocks any adapter whose endpoint is outside India. Results written back as `field_value` rows (`source` = ocr/voice) and `voice_note` (original transcript + English).
7. Workers, dependants, nominees, consent, enrollment: CRUD with validation from `shared-model`. A worker cannot become active without consent rows.
8. Eligibility engine: rules from `scheme_rule` (`waiting_days`, age limits, `applies_to`, jsonb conditions). Recompute from a queue whenever a worker, dependant, enrollment or rule changes, plus a nightly job. Death benefit `waiting_days = 0`; most schemes 365. Write `eligibility` rows with state, `unlocks_on`, plain-English reason. Seed example schemes with PLACEHOLDER amounts, clearly marked as needing NGO verification. Endpoint `GET /v1/me/schemes`.
9. Offline sync for field techs: `GET /v1/sync?since=<cursor>` returns changes in the tech's region. Writes carry a `version`. Stale version returns 409 and creates a conflict-review item; never silently overwrite.
10. Claims: create, status updates, follow-up timestamps.
11. Analytics + AI query: an `analytics` schema of de-identified views (enrollments by district/month, claims funnel, tech daily metrics, renewals due in 30/60/90 days). `POST /v1/admin/ask` accepts SQL (an LLM will generate it later): SELECT-only against the analytics schema, 5-second timeout, 1,000-row limit, region RLS. Any group with count < 10 is shown as "<10". Every query audit-logged.
12. Seed script: fake data (default 10,000 workers with dependants, nominees, techs, shifts, bundles; flag for 1,000,000). Then a quick load test (k6 or Gatling) against the 3 hottest endpoints; report p95 latency.

### Definition of done
- `docker compose up` brings everything up. `./gradlew test` and ml-worker tests pass in CI.
- OpenAPI spec exported to `docs/openapi.yaml`.
- README with setup, architecture summary, how to run the seed and load test.
- `docs/DECISIONS.md` and `docs/TODO-PRODUCTION.md`. The second must list everything not production-ready: real KMS, real OTP/SMS provider, Sub-AUA onboarding, real form OCR templates, verified scheme amounts, security audit, DPDP review, backups/PITR, monitoring.

Work milestone by milestone. After each one, print a 5-line summary: what was built, what was tested, anything stubbed.

## Latest addendum (Telangana BOCW Form XXVII pilot)

The pilot form is known: Telangana BOCW Form XXVII. `docs/architecture.md` "Data model" has the final worker, dependant,
nominee and enrollment tables plus a "Form XXVII field map" table.

1. Flyway migrations match those tables exactly. (No migration has ever been applied anywhere: the repo started empty. Keep the
   history append-only from the first commit; never edit a migration once committed. Later changes = new migration files.)
2. In shared-model add a `FormXXVII` data class mirroring the form item by item (items 1-13, header ID numbers, the declaration,
   fees, the acknowledgement number). Add a mapper from FormXXVII to worker/dependant/nominee/enrollment.
3. Validation rules:
   - Nominee must be the spouse when a spouse dependant exists. WARNING, not a hard error.
   - `membership_term` is '1y' or '5y', with fees 50+12 or 50+60. `valid_until` = enrolled_on + term; `renewal_due_on` = valid_until - 30 days.
   - Either DOB or a declared age is required.
   - `trade` normalised to: mason, carpenter, centring_worker, painter, electrician, plumber, construction_labourer, other.
4. `social_category_enc` uses its OWN encryption key and a separate permission (`view_social_category`). Never include it in list
   endpoints or logs. Analytics may only expose counts by category, groups under 10 suppressed.
5. ml-worker: form-template config at `ml-worker/templates/ts_form_xxvii.yaml`: two pages, named field zones with placeholder
   bounding boxes, checkbox fields for item 2 and item 12, a table zone for item 5. The OCR adapter interface accepts a
   `script_hint` (te, en) per field. Mock OCR output includes Telugu-script values with English transliterations.
6. `POST /v1/enrollments/{id}/receipt` sends the worker an SMS acknowledgement (application/acknowledgement number, date) via the `OtpSender`/SMS interface.
7. Update the OpenAPI spec, tests and seed data; log decisions in docs/DECISIONS.md.

## Engineering conventions (all agents must follow; they keep modules consistent)

- Repo root: `/home/user/Migrant-construction-workers-digitization`. Branch `claude/happy-ride-a6h19g`. Commit with trailers:
  `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>` and `Claude-Session: https://claude.ai/code/session_0148p4TtHoHyyuJLsnTy4TPM`.
  Do NOT push. Only stage your own paths (`git add <paths>`, never `git add -A`) because other agents may commit concurrently; retry on index.lock.
- Gradle: root `settings.gradle.kts` includes `shared-model`, `api`. Version catalog `gradle/libs.versions.toml`. Wrapper committed (`gradle wrapper` with the system Gradle 8.14).
- Kotlin packages: shared-model `org.bocw.shared.*`; api `org.bocw.platform.<module>` (identity, enrollment, eligibility, capture, fieldops, claims, analytics, audit, crypto, plus `common` for web/config/errors/logging, `jobs` for the queue).
- Data access: Spring Data JDBC starter + `JdbcClient`/`NamedParameterJdbcTemplate` with hand-written SQL repositories. No JPA. No jOOQ codegen.
- DB roles: Flyway runs as owner `bocw`; the app connects as `bocw_app` (NOSUPERUSER, NOBYPASSRLS). RLS policies read transaction-local settings
  set via `set_config('app.role', ..., true)`, `app.region_ids` (comma list of uuids, empty = none), `app.actor_id`, `app.user_id`. `super_admin` sees all.
  Every request-scoped DB transaction must set these (single `RlsContext`/transaction hook in `common`).
- IDs: UUIDv7 generated client-side or via `shared-model` `Uuid7`. Every table gets `created_at, updated_at, created_by, version, deleted_at, deleted_reason` unless an append-only/log table (document exceptions).
- Errors: RFC 7807 problem+json with `request_id`. Validation errors list field + code, never echo personal values.
- Auth: JWT bearer. Claims: `sub`, `role` (one of the five roles), `region_ids` (admins/techs), `perms` (list, e.g. `view_social_category`, `view_aadhaar_ref`, `view_pii`), `device_id` (techs).
  Worker JWT `sub` = worker id. `view_social_category` is granted only to super_admin and state_admin (and worker for their own record). Every read of it is audited.
- Audit: `AuditService.record(action, entity, entityId, reason?)` auto-fills actor/ip/request id and chains hashes. Reads of personal data call it.
- Time: inject `java.time.Clock` in api. Dates in JSON ISO-8601.
- Job queue table `job` (kind: ocr|asr|eligibility_recompute|notification|analytics_rollup, status, payload jsonb, run_after, attempts, locked_by, locked_until, last_error) claimed with `FOR UPDATE SKIP LOCKED`.
- Tests: JUnit5 + Testcontainers `postgis/postgis:16-3.4` (and `minio/minio` where needed; fall back to a fake S3 adapter in unit tests). A shared `PostgresTestBase` reuses one container per JVM. Docker daemon: if `docker ps` fails run `(dockerd >/tmp/dockerd.log 2>&1 &)` and wait.
- **ml-worker contract** (api side = `capture` module, worker side = ml-worker). The ml-worker never touches Postgres or keys. Auth header `X-Service-Token: $ML_SERVICE_TOKEN`.
  - `POST /internal/v1/jobs/claim` body `{"worker_id": str, "kinds": ["ocr","asr"], "max": int}` -> `[{"job_id": uuid, "kind": "ocr"|"asr", "bundle_id": uuid, "attempt": int, "payload": {...}}]`
    - ocr payload: `{"scan_id": uuid, "doc_type": "bocw_form_page1"|"bocw_form_page2"|..., "template": "ts_form_xxvii", "page": 1|2, "content_path": "/internal/v1/jobs/{job_id}/content", "script_hints": {"<field_key>": "te"|"en"}}`
    - asr payload: `{"voice_note_id": uuid, "content_path": "/internal/v1/jobs/{job_id}/content", "language_hint": str|null}`
  - `GET /internal/v1/jobs/{job_id}/content` with `X-Service-Token` and `X-Ml-Worker-Id` (the `worker_id` used to claim): the job's input DECRYPTED by the api (scans and audio are stored encrypted, docs/crypto.md "Objects"; the ml-worker never holds keys or storage URLs for them). 200 bytes with the stored content type and `Cache-Control: no-store`; 403 `job_not_leased` (missing/other worker id), 404 unknown job, 409 `job_not_running`, 410 `content_unavailable` (gone, erased, never encrypted, tampered). The ml-worker sends the token only to its api base URL and accepts only a relative `/internal/v1/jobs/<id>/content` path. Every read is audited (`job.content_read`).
  - `POST /internal/v1/jobs/{job_id}/result` body `{"status":"done"|"failed","error":str|null,"ocr":{"engine":str,"fields":[{"field_key":str,"value":str,"value_en":str|null,"script":"te"|"en"|"mixed"|null,"confidence":float,"bbox":[x0,y0,x1,y1]|null}]}|null,"asr":{"engine":str,"detected_language":str,"transcript_orig":str,"transcript_en":str,"confidence":float,"facts":[{"type":str,"value":obj,"confidence":float}]}|null}`
    The api encrypts and writes `field_value` rows (source `ocr`/`voice`), `document_scan.ocr_raw`, and `voice_note` rows.
  - Contract details fixed in milestone 5 (api side `capture` module): both endpoints answer 401 without a valid `X-Service-Token` (constant-time compare; user JWTs never qualify) and are hidden from the public OpenAPI. `claim` returns `[]` when nothing is due and 422 for kinds other than `ocr`/`asr`; every claimed job has a lease (120 s) and `attempt` counts claims (1 = first). (Since V82 the input is fetched from `content_path`, see above; until then `object_url`/`audio_url` were presigned GET URLs.) `language_hint` is always present (null when unknown). `result` answers **204** (also for a redelivered result or one for an already finished job: idempotent), 404 unknown job, 409 for a job that is already `dead`, 422 for an invalid body. `status:"failed"` re-queues the job with exponential backoff (30 s * 2^(attempt-1), max 5 attempts), after which the bundle goes to `needs_review`. Blank OCR values are ignored; `worker.social_category` and `worker.aadhaar_no` values are stored under their own keys and never shown to callers without `view_social_category` / `view_aadhaar_ref`. ASR `facts` of type `origin` also become a `voice` suggestion for `worker.origin_village_town`.
  - Voice kinds (APPS_PLAN §6.5, voice module): `claim` also accepts `tts` and `asr_query` (`bundle_id` is null for both).
    - tts payload: `{"tts_clip_id": uuid, "text": str, "lang": str, "voice": str, "content_type": "audio/wav", "put_url": presigned PUT (internal endpoint), "put_headers": {"content-type": "audio/wav"}}`. The ml-worker synthesises, PUTs the bytes with exactly `put_headers` (never the service token), then posts `{"status","error","ocr":null,"asr":null,"tts":{"engine":str,"mime":"audio/wav","bytes":int,"sha256":hex,"duration_ms":int}}`. The api HEADs the object (it must exist with that size, and that digest where the store reports one) before marking the clip ready, else the attempt fails and is retried. For a WORKER clip `put_url` targets the staging key `incoming/tts/w/...`: the api reads it, checks size and SHA-256 of the bytes, stores it encrypted under the worker's key and deletes the staging copy. The `job` row holds ids only: the clip text (and decrypted worker text) exists only in the claim response.
    - asr_query payload: `{"voice_query_id": uuid, "content_path": "/internal/v1/jobs/{job_id}/content", "language_hint": str|null}`; the result has the `asr` section of an asr job (`tts` absent). The api encrypts the transcripts under the worker's key, matches the intent and deletes the audio.
  - Golden samples shared by both test suites: `docs/contracts/ocr_result.sample.json`, `docs/contracts/asr_result.sample.json` (the mock ml-worker's exact output, checked by `ml-worker/tests/test_contract.py` and parsed strictly by the api `ContractTest`) and `docs/contracts/job_claim.sample.json`; for voice `docs/contracts/voice_job_claim.sample.json`, `tts_result.sample.json`, `asr_query_result.sample.json` (ml-worker `tests/test_contract.py`, api `VoiceContractTest` + `VoiceTest`). Change the contract = change these files, both test suites and this section together.
  - Field keys follow the architecture doc style: `worker.full_name`, `worker.phone`, `worker.social_category`, `worker.dob`, `worker.age_declared`, `worker.father_or_husband`, `dependant[0].name`, `dependant[0].relation`, `dependant[0].age`, `nominee[0].name`, `worker.permanent_address`, `worker.present_address`, `worker.employer_name`, `worker.trade`, `worker.bank_account`, `worker.bank_name`, `worker.bank_branch`, `worker.bank_village_town`, `worker.has_janashree_bima`, `worker.has_aam_aadmi_bima`, `worker.has_aarogyasri`, `worker.is_migrant`, `worker.origin_village_town`, `enrollment.declared_place`, `enrollment.declared_on`, etc. (full list in `ml-worker/templates/ts_form_xxvii.yaml`, which is the canonical key list).
- Everything not production-ready goes into `docs/TODO-PRODUCTION.md` as you go. Placeholders (scheme amounts, bounding boxes, KMS) are clearly marked `PLACEHOLDER`.
- Definition of "done" for a milestone: code compiles, tests for it pass (`./gradlew :module:test` or `pytest`), committed, one-line DECISIONS entries added, and you return a 5-line summary (built / tested / stubbed).
