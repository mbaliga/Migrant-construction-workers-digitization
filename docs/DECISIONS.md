# Decisions

One line per decision, grouped by module. Newest decisions are appended to their group.

## Foundation and build

- foundation: Spring Boot 3.5.16 + Kotlin 2.2.21 + springdoc 2.8.17, Testcontainers from the Boot BOM; versions pinned in `gradle/libs.versions.toml` — newest 3.x line available on Maven Central (Boot 4.x exists but the brief says 3.x)
- foundation: Spring Data JDBC starter is used only for DataSource/JdbcClient/JdbcTemplate wiring; repositories are hand-written SQL, no JPA, no jOOQ codegen — per brief conventions
- foundation: Flyway runs with its own owner credentials (`spring.flyway.*`) while `spring.datasource` is the restricted `bocw_app` role; bocw_app password reaches V1 through the Flyway placeholder `app_db_password` — keeps the secret out of SQL files
- foundation: owner connections must not be superuser in production (superusers bypass RLS even with FORCE); local docker and Testcontainers use a superuser `bocw`, so RLS tests connect as bocw_app — only the app role is subject to policies
- foundation: later migrations start at V9 (V1..V8 are foundation); every new table must `GRANT` to bocw_app explicitly if it needs DELETE or restricted access (default privileges already give SELECT/INSERT/UPDATE) and must add RLS if it holds region-scoped data
- openapi: `./gradlew :api:exportOpenApi` runs `OpenApiExportTest` against Testcontainers and writes docs/openapi.yaml; the OpenAPI server URL is fixed to http://localhost:8080 so the export is deterministic
- build: shared-model has only kotlin-stdlib in main (JUnit/kotlin-test for tests only); api `bootJar` is renamed bocw-api.jar for the Dockerfile
- tests: `bocw.jobs.runner-enabled=false` for all Spring contexts in tests — cached contexts outlive their class and their pollers recovered/claimed jobs of other tests in the shared database (flaky Job tests)
- versions: `If-Match` (`"3"`, `W/"3"`, `3`) or body `version`, both given and different is 400 `version_mismatch`, none is 422 `version.required` — one `IfMatch.resolve` for worker, dependant, nominee, enrollment and claim
- versions: a stale write is recorded by `ConflictService.guard` in a NEW (system-context) transaction after the write rolled back, so the review row survives and a worker patching their own record can also create one; the 409 carries `current_version` and `conflict_id`
- versions: the nominee replace-all PUT is versioned by the nominee-set version (sum of `version` over all the worker's nominee rows incl. soft deleted — strictly increasing) returned by GET nominees; it is required on PUT (existing tests updated)
- push: `op_id` must be UUIDv7; `sync_op` row is inserted before the work and updated after, repeats answer `duplicate` with the original result (conflict, rejected too — corrected content needs a new op_id); max 200 ops per call; pending rows are taken over after 5 minutes

## Common, logging, jobs, S3

- common: ProblemDetail handling is our own `GlobalExceptionHandler` (Spring's built-in problem details disabled) so every error carries `code` and `request_id`; unhandled exceptions log only the class name because exception messages can echo personal values
- common: `SecurityConfig` exposes a `SecurityContributor` extension point for the identity module's JWT filter; until it exists everything except /docs, /v3/api-docs*, /actuator/health and /v1/auth/** answers 401 problem+json
- common: `RlsTransactions.run(ctx)` / `runAsCurrent` is the single hook that opens the transaction and sets app.role/region_ids/actor_id/user_id with `set_config(..., true)`; the context is transaction-local so pooled connections never leak it
- common: logs are JSON via logstash-logback-encoder with `request_id` from MDC; the log scrubber is not part of this foundation milestone
- logging: scrubbing lives in a logstash `JsonGeneratorDecorator` so it covers message, MDC, structured args and stack traces in one place; field names with sensitive tokens are masked whole
- logging: sensitive key matching is token-based (snake/camel/dash) with a small safe-list (`logger_name`, `hostname`, ...); it over-masks rather than under-masks
- logging: digit-run and Aadhaar patterns skip digits touching letters or hyphens so UUIDs and ids stay readable; blobs are runs of >= 64 base64/url-safe chars
- logging: `AccessLogFilter` logs method, path, status, duration only — no query string, headers or body
- common: RlsContext/RlsTransactions already existed from the foundation; M2 adds `RlsContextTest` (principal mapping, fail-closed `runAsCurrent`, real RLS steering) instead of re-implementing it
- jobs: `JobQueue` claims with one `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED) RETURNING`; `attempts` increments on claim, so `attempt` 1 is the first run — a single statement is atomic without an explicit transaction and concurrent claimers never block each other
- jobs: failure backoff is `base * 2^(attempt-1)` capped (defaults 30 s / 1 h), computed in SQL from the stored attempts, no jitter (deterministic and testable; add jitter if herds appear); out of attempts = status `dead` (the schema's `failed` status is unused)
- jobs: lease expiry is recovered inside every `claim` and by the runner's poll (expired `running` -> `queued`, or `dead` when out of attempts); dead ocr/asr jobs notify `DeadJobListener`s so the bundle goes to `needs_review`
- jobs: `JobRunner` only claims kinds that have a registered `JobHandler` (none yet), so ocr/asr rows are never touched by the in-process poller; handlers run on virtual threads bounded by `bocw.jobs.max-concurrency`; a handler exception stores only the exception type unless it is a `JobFailure` (message vetted)
- jobs: `enqueue` with a `dedupe_key` is `ON CONFLICT DO NOTHING` on the partial unique index and returns the live job's id; once the job is done a new one may be created, so callers that must be exactly-once also gate on their own state change (uploads/complete moves the file row first)
- S3: presigned PUT signs content-type, content-length, `x-amz-checksum-sha256` (S3 verifies the body) and `x-amz-meta-sha256` (readable fallback on HEAD); the PUT URL host is `bocw.storage.public-endpoint` (what phones reach) while GET URLs for the ml-worker and HEAD use the internal endpoint
- S3: `FakeS3Storage` lives in main (not test) so the seed script and other modules' tests can reuse it; it is never a bean outside tests; the MinIO Testcontainers test skips with a log line when the image cannot be pulled (it could not here, so real MinIO acceptance of the signed checksum header is unverified)
- S3: the api copies `ml-worker/templates/*.yaml` onto its classpath at build time (Gradle `processResources`, Dockerfile copies the folder) and reads only keys and script hints from it, so the template stays the single source of truth for `script_hints` and `doc_type -> page`
- internal: `/internal/**` is authenticated by `X-Service-Token` only (SHA-256 both sides then `MessageDigest.isEqual`); `ServiceTokenFilter` drops any user authentication for those paths so user JWTs of every role get 401, and the service token authorises nothing outside `/internal/`; the app refuses to start under profile `prod` with the dev default token
- internal: result ingestion runs as the `system` RLS context and audits as the SYSTEM actor (`bundle.ocr_result`, `bundle.asr_result`, `bundle.job_dead`); `claim` returns `[]` when idle and `result` answers 204

## shared-model

- shared-model: Gradle module stays on the Kotlin JVM plugin but is KMP-ready — main uses only common stdlib APIs (no java.*, System, String.format, threads), enforced by `NoJvmDependenciesGuardTest` and the `verifyNoExtraDependencies` task (runtime classpath may hold only kotlin-stdlib + its annotations jar, wired into `check` and `test`); to go KMP swap the plugin, add jvm()/androidTarget(), move src/main/kotlin to src/commonMain/kotlin and src/test/kotlin to src/commonTest/kotlin
- shared-model: own tiny `org.bocw.shared.date.LocalDate` (epoch-day math, ISO and dd/MM/yyyy parsing, java.time-style Feb-29 clamping) instead of kotlinx-datetime — zero extra dependencies; the api converts to java.time.LocalDate at the edge and registers a Jackson (de)serializer for ISO strings
- shared-model: Feb 29 + N years = Feb 28 in non-leap years (java.time plusYears convention); a Feb 29 birthday is reached on Mar 1 in non-leap years when computing age
- shared-model: `valid_until` = enrolled_on + term exactly (not minus one day), `renewal_due_on` = valid_until − 30 days, per the brief
- shared-model: `Uuid7Generator(clockMillis, random)` is injectable and monotonic within a millisecond via a 12-bit counter in rand_a (RFC 9562 method 1), backwards clock keeps the last timestamp; default clock is `kotlin.time.Clock.System` (opt-in ExperimentalTime in Kotlin 2.2), default random is `kotlin.random.Random` (non-cryptographic, ids are not secrets); instances are unsynchronised, share one per thread
- shared-model: kotlin-stdlib has no Unicode normaliser, so `TextNormalizer.compat` implements an NFKC subset (full-width forms, exotic spaces, ligatures, zero-width/soft-hyphen removal) with no accent composition; the api MUST hash blind-index inputs produced by these functions (never java.text.Normalizer) so Android and server agree byte for byte
- shared-model: name blind-index input = compat, lowercase, non-word chars to spaces (Telugu combining marks kept), collapse whitespace, strip leading honorifics (sri/smt/mr/mrs/ms/dr/late/kumari, Telugu sri) and trailing "garu"; an honorific that is the whole name is kept
- shared-model: validators return `ValidationResult<T>(value, issues)` with `ValidationIssue(field, code, severity, message)`; messages are fixed generic strings and never include the offending value; value holders (`AadhaarNumber`, `PhoneNumber`) override toString to a masked form
- shared-model: all Form XXVII data classes and drafts override toString to print no personal data (id only), so an accidental log line or assertion message cannot leak PII
- shared-model: Aadhaar rule = 12 digits, first digit 2-9, Verhoeff; Indic/full-width digits and space/hyphen separators accepted; phone accepts 10 digits, 0/91/+91/0091 prefixes (first digit 6-9) and normalises to +91XXXXXXXXXX which is also the phone_bidx input
- shared-model: worker age 18-59 on the reference date (declaration date when not in the future, else today), as in section 12 of the BOCW Act: 18 on the exact 18th birthday passes, the 60th birthday fails; DOB wins over declared age, a >1 year disagreement is a WARNING; neither supplied is an ERROR
- shared-model: nominee shares are `Percent2` (hundredths in an Int) so 33.33+33.33+33.34 sums exactly; the paper form names one nominee, who holds 100%
- shared-model: severity split — ERROR for hard rules from the brief (name, aadhaar/phone/ifsc format when present, age, term/fees, minor nominee guardian, impossible values, future dates); WARNING for missing-but-nullable data (phone, social category, addresses, nominee, signature, enclosures), the spouse-nominee rule, unrecognised trade/relation, ration-card and bank-account oddities, work duration under 90 days
- shared-model: fee/term rule accepts only (50,12)=1y and (50,60)=5y; the term may be omitted when the fee pair identifies it; any other combination is `fees.invalid_combination`
- shared-model: `Trade.normalise` is a keyword/synonym matcher with priority order (helper -> labourer, shuttering/centring -> centring_worker before carpenter, then electrician, plumber, painter, carpenter, mason, labourer); welder/driver/etc. map to `other` as recognised, unknown text maps to `other` with `recognised=false` (validator WARNING); Telugu-script keywords included for the common trades
- shared-model: `Relation` enum (spouse, son, daughter, mother, father, brother, sister, grandchild, other) with Telugu/Hindi transliteration synonyms; DB column stays free text, so an unrecognised relation is stored as its cleaned lowercase text ("other" when blank)
- shared-model: Form XXVII extras not on paper (gender, preferred language, present district, nominee phone/guardian/bank/IFSC, migrant district, fee_paid_on, voter id) are optional fields on the form classes; the mapper never invents data for them
- shared-model: mapper drops invalid Aadhaar/phone/IFSC from the drafts (DB CHECKs would reject them) and reports the reason in `FormXXVIIMapping.issues`; draft ids are UUIDv7 from an injectable generator; nominee `dependantId` links to the spouse dependant for spouse nominees, otherwise to a dependant with the same normalised name and relation
- shared-model: drafts store PII as plain strings named like the column without `_enc`, bidx columns appear as `<name>BidxInput` (text to HMAC); the acknowledgement date and receiving official have no enrollment column and are not mapped
- shared-model: `FormXXVIIMapper.toForm` rebuilds a canonical form from drafts for round-trip tests and for pre-filling the tech app
- shared-model: DTOs are limited to FieldErrorDto/ProblemDto/TokenResponse/OTP requests/SchemeEligibilityDto/ReceiptResponse/ValidationResponse, annotation-free; serialisation is the api's or apps' concern

## Crypto and audit

- crypto: blind-index HMAC key is a dedicated key from env/KeyService (`BOCW_BLIND_INDEX_KEY`), NOT a worker data key — a phone/ration-card lookup must work before the worker row (and its data key) exists, and one global key keeps `_bidx` UNIQUE/equality joins possible across workers
- crypto: each blind index type is domain-separated by a label inside the HMAC input (`phone`, `name`, `ration_card`, `aadhaar`) so equal strings in different columns never collide
- crypto: master key env var is `BOCW_MASTER_KEY` (brief); the foundation's `CRYPTO_MASTER_KEY`/`CRYPTO_BLIND_INDEX_KEY` remain accepted as fallbacks so docker-compose and `.env.example` keep working
- crypto: dependants and nominees are encrypted under the WORKER's data key (owner = worker id), so crypto-shredding one worker erases the whole family record
- crypto: ciphertext = version byte 0x01 + 16-byte key id + 12-byte random IV + ct||tag, AAD = table|column|row id; the key id inside the blob lets key rotation coexist with old rows
- crypto: decrypt takes the expected owner and purpose and rejects a blob whose key belongs to another owner/purpose (`KeyMismatchException`) before attempting GCM — per-worker isolation is enforced, not just implied
- crypto: wrapped data keys are bound (GCM AAD) to key id, owner and purpose, so swapping `wrapped_key` between rows in the DB fails to unwrap
- crypto: `generateDataKey` is get-or-create and runs creation in REQUIRES_NEW; refuses (KeyDestroyedException) for an owner that has any destroyed key, so erased workers are never silently re-keyed
- crypto: key cache is per node (TTL 5 min, 10k entries, LRU); `destroyKeys` evicts locally at once, other nodes stop within the TTL
- crypto: `AwsKmsKeyService` is a throwing stub selected by `bocw.crypto.provider=aws-kms`; only the interface contract and intended design are documented
- audit: row hash excludes the identity `id` (assigned at insert) and covers `at` truncated to microseconds plus actor, action, entity, reason, ip, request id and a canonical (key-sorted) JSON of `detail`; verification orders by id
- audit: `detail` is `Map<String,String>` only, so the canonical form is exact after a jsonb round trip
- audit: appends use REQUIRES_NEW plus `pg_advisory_xact_lock` — attempted accesses are logged even if the caller rolls back and the lock is held only for the insert; the cost is one global serial point, acceptable at audit volumes
- audit: `@Audited` is a Spring AOP aspect (adds spring-boot-starter-aop) that records BEFORE the method runs, since an attempted disclosure should be logged even if the method then fails
- audit: `GET /v1/admin/audit/verify` checks `AuthenticatedPrincipal.role == SUPER_ADMIN` in the controller (identity's JWT filter is not built yet) and audits its own invocation
- audit: tamper tests use `session_replication_role = replica` as superuser to get past the immutability triggers; in production no application role has that privilege
- audit: group commit (leader/follower batching, `bocw.audit.max-batch`, default 200) removes one-fsync-per-request on the global chain lock; durability before return and chain order are unchanged

## Schema

- schema: added `system` as a sixth RLS role (background jobs, login lookups before identity is known, ml-worker ingestion); it sees all rows like super_admin but is never issued in a JWT
- schema: RLS helpers live in schema `app` (role_name, region_ids, actor_id, user_id, is_privileged, region_visible); policies compare `region_id` with the already-expanded `app.region_ids` — the app must expand state-level region ids to descendants when it builds the context, to avoid a recursive query per row
- schema: child tables (dependant, nominee, enrollment, claim, eligibility, consent) inherit visibility through `EXISTS (SELECT 1 FROM worker ...)`; document_scan/voice_note/field_value through capture_bundle — one source of truth for region scoping, parent RLS applies inside the subquery
- schema: capture_bundle and shift carry a denormalised `region_id` (bundle: tech's region at capture; shift: site/tech region) because their worker/site link is optional; the worker role never sees capture evidence
- schema: RLS also enabled on consent, change_log (read by region, insert by anyone since triggers write it) and conflict_review although the brief lists fewer tables — they derive from worker data
- schema: Form XXVII columns follow architecture.md exactly; extras: worker.region_id, data_key table, capture_bundle.processing_status/manifest, document_scan page/template/ocr_status/ocr_raw_enc, voice_note asr_engine/asr_status/extracted_facts_enc, field_value value_en_enc/script/bbox/confirmed_at, shift check-in/out detail columns, scheme.amount_verified (false = PLACEHOLDER amount), eligibility.computed_at, job.bundle_id/dedupe_key/max_attempts, admin_user table
- schema: PII from OCR/ASR never lands in jsonb: `ocr_raw`/`extracted_facts` hold only field keys, confidences and boxes, the full payload goes to `*_enc` columns — brief says the api encrypts ocr_raw; jsonb would otherwise store plaintext
- schema: CHECK constraints on enumerations (status, trade list, membership_term '1y'/'5y', work_duration_unit, ifsc format, aadhaar_last4 digits); `relation` and `gender` stay free text because the doc lists examples only
- schema: tables without the full common-column set (documented): audit_log and change_log (append-only), job and otp_challenge (transient), eligibility (recomputed), tech_daily_metrics (rollup, created_at/updated_at only); `version` is an integer incremented by the application, `updated_at` by trigger
- schema: `data_key.wrapped_key` is nullable and a CHECK ties it to `destroyed_at`: crypto-shredding nulls the key material and stamps destroyed_at; partial unique index allows one live key per (owner_type, owner_id, purpose)
- schema: audit_log is partitioned monthly by `at` (PK (id, at)), partitions pre-created 2026-01..2028-12 plus a DEFAULT partition; `audit_log_ensure_partition(date)` creates more and revokes UPDATE/DELETE from bocw_app — a scheduled job must call it monthly (see TODO)
- schema: audit_log immutability is enforced three ways: REVOKE UPDATE/DELETE/TRUNCATE from bocw_app, BEFORE UPDATE/DELETE row trigger and BEFORE TRUNCATE statement trigger raising for everyone including the owner
- schema: audit hash chain is computed by AuditService (row_hash = sha256(prev_hash || canonical fields)) under an advisory lock, not in a DB trigger — keeps the canonical form in one place that the verifier also uses
- schema: change_log is fed by AFTER INSERT/UPDATE triggers on worker, dependant, nominee, enrollment, consent, claim (soft delete = update); `cursor` is an identity column and each row stores `txid`; sync readers must only serve rows with txid < pg_snapshot_xmin(pg_current_snapshot()) so slow commits are not skipped
- schema: `analytics` schema is a stub plus NOLOGIN role `bocw_analyst` (granted to bocw_app for SET LOCAL ROLE); views must be security_invoker and expose no personal data — finished in the analytics milestone
- schema: `otp_challenge` stores the phone blind index and a hash of the code, never the phone number; `worker_pin` stores only a slow salted hash; admin_user.region_ids is a uuid[] because admin region sets are small

## Identity

- identity: access tokens are ES256 JWTs (Nimbus, algorithm pinned, `none`/HS256 rejected) from `BOCW_JWT_PRIVATE_KEY_PEM` (PKCS#8); blank = ephemeral key with a WARN, refused under profile `prod`; the public key is derived from the private scalar so only one secret is configured — brief asks for asymmetric signing; the foundation's HS256 `JWT_SECRET` is removed
- identity: access TTL 15 min; refresh tokens are opaque 256-bit values stored as SHA-256, single use with rotation per family; replaying a rotated token revokes the whole family — short-lived bearer plus revocable sessions without a token blacklist
- identity: refresh re-reads role/regions/perms/device state from the DB, so disabled admins, exited techs and revoked devices cannot refresh; refresh TTL 30 d worker / 7 d tech / 12 h admin
- identity: a device-bound access token is checked against `device.revoked_at` on every request (one PK lookup) so revocation bites immediately, not at token expiry
- identity: roles map to permissions only in `RolePermissions`; `view_social_category` is stripped for every role except super_admin, state_admin and worker even if `admin_user.perms` lists it
- identity: `/v1/admin/**` URL rule is decided from the principal's role (not granted authorities), permissions are enforced with `@PreAuthorize("hasAuthority('PERM_x')")`; authorities are `ROLE_<role>` and `PERM_<perm>` — one rule that works for real JWTs and mocked principals
- identity: new `RlsAwareTransactionManager` applies the principal's RLS settings at the start of every transaction (`@Transactional`, TransactionTemplate), `RlsTransactions.run(ctx)` still overrides explicitly (login/system work); no principal means no settings, so RLS fails closed
- identity: `CurrentActor` (common) is the one accessor for the authenticated principal (`orNull/require/require(roles)/requirePerm`), used by controllers, RLS and audit
- identity: JSON of identity endpoints is snake_case via per-DTO `@JsonNaming`, not a global naming strategy, so existing endpoints keep their shape
- identity: worker region_ids in the JWT are empty (RLS uses `app.user_id` for workers); tech/admin region ids are expanded to descendants with a recursive CTE, as the RLS helper comments require
- identity: OTP is HMAC-keyed with the blind-index key + challenge id (a bare SHA-256 of 6 digits is brute-forceable); compared with `MessageDigest.isEqual`; attempt counter is incremented atomically BEFORE comparing and verification is not wrapped in a transaction so failures persist
- identity: OTP rate limits (5/phone/h, 30/IP/h) are counted from `otp_challenge` rows, so they work across nodes without Redis; unknown phones create a challenge row too, so limits and responses are identical (no enumeration)
- identity: every OTP/PIN verification failure is a single generic 401 (`invalid_otp` / `invalid_credentials`); a locked PIN is indistinguishable from a wrong one, otherwise lock state would reveal that a phone is registered
- identity: PIN = 4 digits, bcrypt (Spring Security crypto, strength 12, configurable), weak PINs (repeats/sequences) rejected; 5 failures lock for 1 min, doubling per extra failure up to 60 min; reset only through an OTP with purpose `pin_reset` (a login OTP cannot reset), which also revokes the worker's sessions — Argon2 needs BouncyCastle, bcrypt is in spring-security-crypto already
- identity: `SmsSender.send(phone, message)` is the general port and `OtpSender : SmsSender` the OTP flavour; `MockOtpSender` implements it, so the receipt SMS of the enrollment module can inject `SmsSender`/`OtpSender` unchanged; mock is the default bean when no real sender exists, fails startup under `prod`, logs only a masked phone, and logs the body only under profile `mock`
- identity: workers must already exist (created by techs); OTP login looks the worker up via `phone_bidx` under the `system` RLS context and rejects deceased/deleted workers
- identity: device enrolment code = 10 chars from a 31-char alphabet without look-alikes (`XXXXX-XXXXX`), keyed-hash at rest, 24 h, single use, 5 wrong guesses burn it, a new code revokes older unused ones; a bad public key returns 400 without consuming the code
- identity: public key validation parses X.509 SPKI, requires EC on secp256r1 and checks the point is on the curve; the same active key cannot be enrolled twice (409)
- identity: tech login is challenge/response: `POST /v1/auth/tech/challenge` then `/login` with a signature over `bocw-tech-login/v1\n<challenge_id>\n<nonce>\n<device_id>\n<employee_code>`; challenges are single use (2 min), unknown employee codes get an unstored challenge; a revoked device gets 403 `device_revoked` only after proving key possession
- identity: `DeviceSignatureVerifier`, `DevicePublicKeys`, `CanonicalJson` and `TechLoginChallenge` live in `org.bocw.platform.fieldops.identity` for reuse by check-in/out and bundle signing; canonical JSON = recursively sorted keys, compact, numbers kept verbatim (BigDecimal, no float round trip)
- identity: device revoke is `POST` and `DELETE /v1/admin/devices/{id}/revoke`, idempotent; district coordinators act only on techs assigned inside their regions and get 404 (not 403) for others
- identity: admin password login exists only when `bocw.identity.dev-admin-login.enabled=true` (set by `application-dev.yml`), which also seeds demo regions and 4 demo admins; otherwise the endpoint is 404 and no seeder runs
- identity: OIDC is structure only: `OidcTokenVerifier` interface, default `StubOidcTokenVerifier` (501 `oidc_not_configured`), `POST /v1/auth/admin/oidc` exchanges a verified id_token for our JWT using `admin_user` (match by `oidc_subject`, else email on first login)
- identity: `AadhaarAuthProvider` (requestFaceAuth/verify -> success, token, last4) + `MockAadhaarAuthProvider` with unit tests only; `POST /v1/workers/{id}/aadhaar/verify` is NOT exposed — it needs the consent check, encrypted ref storage and audit of the enrollment module, so it belongs there
- identity: login, PIN set/reset, device enrolment/revocation and enrolment-code issue are written to the audit log; failed attempts are not (they would let anyone flood the global audit chain)
- identity: V9 adds `refresh_token`, `tech_enrollment_code`, `device_login_challenge` (ephemeral/credential tables: exception to the common columns)
- identity: verified JWTs are cached 5 minutes (max 20k, never past exp+skew, failures not cached) to avoid an ES256 verify per request; consequence: access-token revocation is not immediate

## Enrollment

- enrollment: migration is V30 (next free number) — it adds consent `given_by`/`dependant_id`, the activation trigger and `enrollment_receipt`
- enrollment: guardian consent for a dependant under 18 is stored with `given_by = guardian_for_minor` + `dependant_id` — it is explicit and never counts towards the worker's own activation consents
- enrollment: activation (status `active`) needs the worker's own `enrollment` + `benefit_tracking` consents, enforced in the API (422 `consent_required`) and by a DB trigger (23514) — no code path can bypass it; a constraint trigger guards withdrawals
- enrollment: withdrawing `benefit_tracking` moves an active worker back to `draft` and queues an eligibility recompute — no tracking without consent; a new consent re-activates
- enrollment: the `enrollment` consent cannot be withdrawn (409 `withdrawal_not_supported`) — it is the legal basis of the record; the worker asks for erasure instead; `research` withdrawal has no further effect
- enrollment: admin reads of PII are masked unless `reason` is given, which is audited (`view_pii`) — least privilege by default; lists show masked names and are themselves audited
- enrollment: dedupe — exact phone is 409 `duplicate_phone` (with `existing_worker_id` only for rows the caller can see), ration card and name+dob are non-blocking warnings — phone is the login identity, the others are often shared or mistyped
- enrollment: soft delete (with reason) frees `phone_bidx` so the number can be re-registered; erase nulls the blind indexes and clear identifiers and destroys the worker's keys (crypto-shred)
- enrollment: the eligibility outbox event goes through `JobQueue` with dedupe key `eligibility:<worker_id>` in the same transaction — an event that is already queued coalesces; the consumer must recompute from DB state
- enrollment: worker status transitions are draft→active|deceased, active→lapsed|deceased, lapsed→active|deceased; lapsing an approved enrollment also lapses the worker
- enrollment: approval needs an office registration number and sets enrolled_on, valid_until and renewal_due_on from the term (1y/5y) — dates are computed on the server in IST
- enrollment: submit requires nominee shares to total exactly 100 — a partial split must not reach the board
- enrollment: Form XXVII JSON uses a dedicated snake_case mapper with `Coded` enums by code and ISO dates — stable wire format independent of the Spring mapper
- enrollment: a worker may self-edit only a whitelist of fields (contact, address, language, photo) — identity and status fields stay with staff
- enrollment: receipt SMS is replay-safe for 10 minutes (same reference not resent), limited to 5 per enrollment per day (429 `receipt_rate_limited`), templates in en/te/hi with fallback to en; wording is PLACEHOLDER pending sign-off; the phone is never logged or audited

## Capture

- capture: `payload_hash` covers the whole request body minus `payload_hash`/`signature` (not only the manifest array), so capture time, GPS, shift and worker are signed too; the signature is over the raw 32 digest bytes; documented in docs/signing.md
- capture: bad hash or signature is 422 (brief) while a reused id with another hash is 409; an identical retry is 200 and returns fresh presigned URLs for the files still missing, so a lost response never strands a bundle
- capture: unknown JSON properties are rejected (422) and a bundle with no scan, voice note or field is refused (`empty_bundle`); limits (20 scans, 10 voice notes, 200 fields, 15 MB / 25 MB per file) are configurable under `bocw.capture`
- capture: voice notes accept an optional `content_type` (default `audio/mp4`) because the S3 signature must bind one; scans accept jpeg/png/webp only (the ml-worker decodes with Pillow)
- capture: `doc_type`s other than `bocw_form_page1/2` are stored but get `ocr_status = skipped` and no job
- capture: new migration V20 (numbered out of the way of concurrent milestones) adds upload tracking columns, `signed_payload_enc` and the `bundle` owner/purpose for `data_key`
- capture: field values are encrypted under the worker's key when the bundle has a worker, else under a per-bundle key (owner `bundle`, purpose `bundle`); `PUT /v1/bundles/{id}/worker` re-encrypts everything (field values, voice transcripts/facts, ocr_raw_enc, signed payload) under the worker's keys in one transaction and then crypto-shreds the bundle key
- capture: `worker.social_category` (item 2) uses purpose `social_category` and `worker.aadhaar_no` purpose `aadhaar`, under the worker or bundle owner; their values are returned as `value: null, restricted: true` without `view_social_category` / `view_aadhaar_ref`, never copied into `ocr_raw_enc`/`ocr_raw`, and every disclosure is audited as `bundle.read.restricted_field`
- capture: `GET /v1/bundles/{id}` shows one value per field_key (corrected > typed > ocr); voice facts are `suggestions`, never field values; `needs_confirmation` = OCR confidence below `bocw.capture.confidence-threshold` (0.85) with nobody having confirmed or corrected it
- capture: review status is recomputed from stored state after every change (idempotent): `auto_ok` only when all uploads are in, all jobs finished, nothing failed, at least one field exists and none is below the threshold; `accepted` is set only by a human (`PATCH .../fields` with `accept`) and never overwritten by a late machine result
- capture: public status = `accepted` > `awaiting_upload` (any file not uploaded) > `processing` > `needs_review` > `extracted` (auto_ok) > `received`
- capture: `PATCH .../fields` takes the bundle `version` (409 `version_conflict` with `current_version`); a refused `accept` rolls the whole patch back; it returns a value-free summary
- capture: lists (and GET by id for techs) are limited to the caller's own bundles; admins read through RLS only; workers have no access; the list is not audited (no personal values), every GET by id is
- capture: a token bound to a revoked device is already rejected at the JWT filter (401), so `device_revoked` can only occur for a device revoked between token check and upload
- capture: results of a re-delivered job rewrite the same `field_value` rows (OCR rows a human already confirmed are kept); a result for a job that was re-queued after lease expiry is accepted and closes it
- capture: unreadable (crypto-shredded) values come back as `value: null, erased: true` instead of failing the whole read

## Eligibility

- eligibility: pure `EligibilityEngine` (no DB, no clock, `asOf` passed in) + `EligibilityRecomputeService` for IO; engine unit-tested on every boundary — keeps the rules testable and the as-of admin query identical to the stored rows
- eligibility: waiting period counts days from `enrolled_on` (`unlocks_on = enrolled_on + waiting_days`, day 365 active) — matches "365 days" in the rules table; 365 is only labelled "1 year" in the reason text
- eligibility: membership is decided by `enrolled_on <= date <= valid_until` on approved/lapsed enrollments, not by the stored status — "as of the accident date" must still see a registration that has lapsed since
- eligibility: a renewal starting within 30 days after the previous `valid_until` continues the membership (waiting and membership years keep counting), longer gaps restart — assumption, NGO to confirm the board's grace rule
- eligibility: "worker or spouse" benefits (maternity) are two rules of one scheme; the scheme outcome is the best over all rules and people — keeps one `applies_to` per rule as in the data model
- eligibility: `conditions` is a small closed schema (requires, gender, relation, is_student, school_class, disability, max_claims_per_worker, min_membership_years), validated on write (422 on unknown keys) and ignored-as-not-eligible when invalid in the database — a typo must never grant a benefit
- eligibility: `claimed` = number of `paid` claims >= `max_claims_per_worker` (maternity 2, death benefits 1); lapse/pending checks come first
- eligibility: age rule is `birth + n years <= date` (29 Feb counts from 28 Feb); only a birth year known = 31 Dec of that year; age from the form rolls forward from `captured_on` — never promise a benefit early
- eligibility: new columns `eligibility.reason_code, renewal_due_on, valid_until, recheck_on, rule_id` — reason_code lets apps localise the English reason; recheck_on makes the nightly job a plain indexed scan for every kind of date-driven change (unlock, lapse, age limit, rule window)
- eligibility: `claim_in_progress` and `renewal_due` chips are derived at read time (open claim exists; renewal_due_on <= today <= valid_until) from stored columns — stays correct between nightly runs without engine runs per request
- eligibility: `GET /v1/me/schemes` audits only when it decrypts a nominee name and never on a 304; staff reads (`/v1/workers/{id}/schemes`, as-of) are always audited — a per-load audit row would serialise every home-screen load behind the audit hash chain
- eligibility: nominee names in the staff endpoint are masked for admins unless `reason` + `view_pii` (same rule as the nominee list); field techs and the worker see them in full
- eligibility: ETag = hash of the stored rows, nominee versions, language and today's date (computed before decrypting anything); `Cache-Control: private, no-cache`; Vary Accept-Language + Authorization
- eligibility: `scheme.needs_verification` / `scheme_rule.needs_verification` added in V40 (existing `scheme.amount_verified` kept: `amount_is_placeholder = NOT amount_verified`); all seeds are PLACEHOLDER with amount 11111, names carry "(PLACEHOLDER)"
- eligibility: seeded rule windows start 2020-01-01 so historical as-of questions work in tests and the pilot; real notification dates replace them once verified
- eligibility: `worker.deceased_on` added with a trigger that stamps the India date when status becomes `deceased` (WorkerService untouched); needed to judge whether the registration was valid on the day of death
- eligibility: per-worker recompute under `pg_advisory_xact_lock`, facts read after the lock, upsert only writes changed rows — concurrent/duplicate jobs are harmless and `version` counts real changes
- eligibility: rule admin (`POST/PUT/DELETE /v1/admin/scheme-rules`, super_admin/state_admin; GET for all admins) enqueues a fan-out job in the same transaction; fan-out pages through workers by id (batch 500) and chains a continuation job, each page insert is `ON CONFLICT DO NOTHING` so a retried page adds nothing
- eligibility: rules are soft-deleted (reason required) and never hard-deleted — audit and history
- eligibility: nightly job = session-level `pg_try_advisory_lock` on a dedicated connection (other instances skip), only runs where `bocw.jobs.runner-enabled` is true; every step selects by state, not by "since last run", so it is re-runnable
- eligibility: nightly lapse marks approved enrollments with `valid_until < today` as `lapsed`, moves an `active` worker to `lapsed` when no valid approved enrollment remains (same transition as the enrollment module), recomputes in the same transaction and audits as `system`
- eligibility: notification de-duplication through `eligibility_notice (worker, kind, ref_id, ref_date)`; "scheme unlocked" only for unlock dates within the last 3 days (catch-up after a missed night, no flood for back-filled data); "renewal due" once per registration when `renewal_due_on <= today <= valid_until`
- eligibility: notification SMS carry only the scheme name or a date (en/te/hi, fallback en), wording PLACEHOLDER; one handler serves kind `notification` — another module adding a handler for the same kind must dispatch by payload `type`
- eligibility: unknown notification type fails without retry (JobFailure retryable=false) — cannot loop

## Field operations and sync

- fieldops: canonical JSON lives in shared-model (`org.bocw.shared.canonical.CanonicalJson`, pure stdlib) so Android reuses it; numbers are normalised plain decimals instead of RFC 8785 ES6 doubles — no floating point on either side, documented in docs/signing.md with vectors
- fieldops: the request body is read as raw text and parsed with the shared parser (duplicate keys rejected), then only the `payload` subtree is canonicalised and verified — the server never trusts a re-serialisation by Jackson
- fieldops: unknown payload fields are rejected (422) — an unsigned-by-intent extra field could otherwise ride along; optional `event` field binds a signature to one endpoint
- fieldops: flagged events (clock_skew, impossible_travel, mock_location, out_of_geofence) are accepted and flagged, only identity/signature/state failures reject — a tech with a bad GPS or clock must still be able to record attendance; admins review flags
- fieldops: an identical signed event re-sent to the same endpoint is an idempotent success (200, `replayed=true`), anything else reusing a (device_id, nonce) or (device_id, device_timestamp) is 409 `replay_detected` — offline apps retry after lost responses
- fieldops: bad signature is 401 `invalid_signature`; wrong tech / revoked / foreign device / unassigned site are 403 — the caller is authenticated but not allowed
- fieldops: new migration V10 adds append-only `shift_event` (replay uniqueness, previous-event lookup, RLS by region) and a partial unique index allowing one open shift per tech (closes the double check-in race)
- fieldops: geofence = ST_Covers OR ST_DWithin(min(accuracy,100 m)) on geography; null (not flagged) when the site has no polygon — an unfenced site cannot be judged
- fieldops: impossible_travel subtracts both accuracy radii from the distance and floors elapsed time at 60 s, first event never flagged — avoids false positives from GPS jitter and ~0 s deltas
- fieldops: previous event for travel is the latest accepted event with device time <= this one — out-of-order offline uploads are compared chronologically, not by arrival
- fieldops: the site must be in the tech's assigned_region_id (403 `site_not_assigned`), check-out must use the shift's site and a device time not before check-in (422)
- fieldops: `shift.check_in_at/check_out_at` hold server receipt time, `*_device_at` the signed device clock (never trust the phone clock alone, per architecture)
- fieldops: GET /v1/shifts/current answers 404 `no_open_shift` when not checked in; GET /v1/admin/shifts is limit/offset paged (max 200), filtered on server check-in time, region scoping only via RLS, every call audited as `shift.list`
- fieldops: successful events and every rejected attempt are audit logged (ids and reason codes only, no coordinates)
- sync: cursor = `(txid, change_log.cursor)` ordered, served only below `pg_snapshot_xmin(pg_current_snapshot())` — a cursor-only (identity) scheme skips rows of transactions that commit late, and even txid-only ordering fails when a txid is taken first and the row written last; documented in docs/sync.md and proven by tests with real open transactions
- sync: log rows are compacted at read time (a row is skipped when a later visible row exists for the entity) and payloads come from the current row — one row per entity per sync, tombstones for soft delete/erasure, no payload stored in change_log
- sync: V55 adds triggers for site, scheme, scheme_rule (+ backfill) and lets all non-worker roles read region-less change_log rows — reference data and site assignments are part of the snapshot; consent changes stay in the log but are not served
- sync: tech payload carries names and phones (needed on site) but no dob, addresses, ration card, bank data, social category or Aadhaar beyond last4 — PII minimisation, fuller records are fetched online on demand; each page writes a `sync.pull` audit entry with counts only
- sync: initial sync (no `since`) is the same feed from the start with compaction, flagged `initial: true` — one code path, a snapshot without a second query path
- sync: pull and push are field_tech only; admins use the REST endpoints and the conflict queue
- conflicts: V55 narrows `conflict_review.status` to `open|resolved` (+ `resolution`), adds worker_id/submitted_by/patch_fields/op_id; the proposed patch is encrypted under the worker key, lists show field names only, the value needs `reason` + `view_pii`
- conflicts: `apply_client`/`merge` apply through the entity services at the CURRENT version inside one transaction with the status change (a 422/409 leaves the item open); state/district admins apply as a region-scoped writer because the worker/dependant/nominee services accept techs and super_admin only — the admin stays the actor of `conflict.resolve`

## Claims

- claims: transitions draft->filed (tech/admin, sets filed_on), filed->draft (recall), filed->under_review, filed|under_review->rejected (reason), under_review->paid (admin; needs amount_inr and board_ref_no), rejected->under_review (admin reopen with reason); paid is final (422 claim_closed) — board-side edges are admin-only
- claims: creation needs eligibility `active` for the worker (422 `scheme_not_active`), admins may override with a reason (audited twice, `override_reason` stored); nominee-only schemes (death benefits) need a nominee claimant of a `deceased` worker; one open claim per worker and scheme enforced by a partial unique index (409 `claim_exists`)
- claims: workers may create a draft for themselves and edit their own draft but never change the status; techs can file and recall; amounts are bounded to 1..100,000,000 and board_ref_no restricted to a safe character set
- claims: every claim change enqueues `eligibility_recompute` (chip claim_in_progress is derived at read time, `claimed` after a paid death benefit on the next recompute)
- claims: follow-ups are append-only `claim_followup` rows with an encrypted note under the worker key; `version` is optional there (checked when given) because a follow-up overwrites nothing, `last_followup_at` only moves forward and bumps the claim version
- claims: "stale" = open (filed, under_review) and filed more than N days ago (default 30), oldest first, with days_open and days_since_followup — follow-ups do not hide a claim from the list, they only tell who chased it

## Analytics

- analytics: migrations are V60 (role, region_id + RLS on tech_daily_metrics, social_category_counts table) and V61 (views, comments, grants) — next free numbers, history stays append-only
- analytics: views are owner-rights `security_barrier` views that filter with `app.region_visible(...)` themselves instead of `security_invoker` — the query role must not have any privilege on `public` tables, and the filter must also hold when the migration owner bypasses RLS (superuser in tests/compose)
- analytics: `bocw_analytics_ro` is NOLOGIN, reached by `SET LOCAL ROLE` from bocw_app inside a READ ONLY transaction (search_path = analytics, statement_timeout 5s) — one pool, no new credentials; the guard blocks RESET/SET ROLE, a dedicated login pool is in TODO-PRODUCTION
- analytics: `USAGE` on schema public is revoked from PUBLIC (re-granted to bocw_app and bocw_analyst) — the restricted role then cannot even name public relations
- analytics: JSqlParser 5.3 (AST) + a hand-written lexer and deny/allow-lists — the lexer sees raw text the parser normalises away (comments, `;`, unicode, prefixes); anything not positively understood is rejected
- analytics: the semantic layer is the database COMMENTs with a leading `[dimension|count|measure|metric|identifying]` tag, read from pg_catalog — one source of truth for the LLM catalog, suppression and filter rules; untagged columns fail safe as `measure`
- analytics: small-cell rule is per row: any count below 10 (0 included) becomes "<10" and all measure columns of that row become "suppressed" — a median of a handful of workers identifies them just like a count
- analytics: arithmetic on count columns turns them into measures (7*2=14 would defeat the threshold) and measures need a count column in the result — otherwise small groups cannot be recognised
- analytics: WHERE/HAVING/JOIN ON on count or measure columns (also through aliases/CTEs) is rejected — predicates on counts allow binary-searching small groups; ORDER BY on counts stays allowed
- analytics: differencing across queries is not prevented (documented in docs/analytics.md, caveat on negative filters, every query audited) — needs query budgets or noise, out of scope here
- analytics: tech_daily_metrics columns are tagged `metric` (staff data, not suppressed) — performance of a tech is not worker privacy and per-tech-day numbers are legitimately small
- analytics: allow-listed functions only (aggregates, windows, numeric, text, date, generate_series, cast types); `pg_*`, `lo_*`, `dblink*`, `set_config`, `current_setting`, `current_user`, `version`, `reg*`/`oid` casts, `WITH RECURSIVE`, `SELECT INTO`, FOR UPDATE/SHARE are denied outright
- analytics: quoted identifiers allowed only as plain lower-case names; E''/U&''/B''/X'' strings, `$` quoting, non-ASCII outside string literals, comments and `;` rejected — closes Unicode look-alike, escape and stacking tricks
- analytics: ask returns 422 for rejected SQL (`sql_rejected` + `rule`), timeouts (`query_timeout`) and database errors (`query_error`), 403 `permission_required` for a restricted relation — the caller (an LLM) can read the rule and fix the query; Postgres error text is passed on only for syntax/name errors (class 42/22)
- analytics: one `ai_query` audit row per attempt written in `finally` with outcome, SQL hash + scrubbed SQL (2,000 chars), row count, duration and reason; the natural-language question is stored as a hash and length only — questions can contain names
- analytics: ask is open to all three admin roles (SecurityConfig `/v1/admin/**`), not gated on `run_analytics`, because coordinators must see their district through the views; export needs `export_data` and the denied attempt is audited
- analytics: `social_category_counts` needs `view_social_category` (super_admin, state_admin) to be queried or even listed in the catalog — aggregate, but the addendum makes the category its own permission; no dedicated endpoint exists
- analytics: social category rollup decrypts in memory and writes only (region, district, month first registered, category, count) with one shared computed_at; fully rebuilt per run, bocw_app has no UPDATE on it — no per-worker row, no time side channel; shredded and erased workers are excluded
- analytics: rollups run as RLS role `system` with the fixed service actor id 00000000-0000-7000-8000-00000000a9a1 and audit action `analytics.rollup` — jobs never borrow a caller's identity
- analytics: nightly rollup is a queued `analytics_rollup` job (de-duplicated per India day, cron 02:30 IST), recomputes today plus the previous 2 days of tech_daily_metrics (late syncs) with an idempotent upsert
- analytics: claims_funnel step timing is approximate (submitted/approved times use enrollment.updated_at) because no status history exists; flagged in the view comment and in the response caveats
- analytics: claims_funnel stages count workers of a cohort (district, month first registered): met = worker rows, form_filled = any enrollment, submitted = status submitted/approved/lapsed, approved = approved/lapsed, claimed = any non-draft claim, paid = any paid claim
- analytics: renewals_due buckets are disjoint (0-30, 31-60, 61-90 days) for workers with an approved registration — sum them for cumulative figures
- analytics: tech `median_capture_min` = minutes from bundle capture to the enrollment being saved; `bundles_rejected` = failed signature or failed processing (the bundle model has no `rejected` status); `km_travelled` = straight-line distance between consecutive shift events
- analytics: export is a plain CSV (RFC 4180, formula-injection guard) built from the analytics view through the ask pipeline, row cap 20,000, district filter restricted to a safe character set

## ml-worker

- ml-worker: package `ml_worker`, FastAPI + sync httpx + a poller thread (not asyncio) — engines (Pillow, vendor SDKs) are blocking; one job at a time per process, scale by replicas
- ml-worker: OCR blank values (empty cells, unused dependant rows, office-use ids) are omitted from the result, and image zones (photo, signature) are skipped — nothing to write to field_value; crops are a later feature
- ml-worker: checkbox fields return one field per group; booleans (item 12, is_migrant) emit "true"/"false", membership_term "1y"/"5y", multi-select (enclosures) a comma-joined list — maps 1:1 onto api columns
- ml-worker: language detection is part of AsrEngine.transcribe (language_hint=None means detect); no separate detector interface — vendors detect and transcribe in one call
- ml-worker: India guard is lexical only (allow-list: .in, AWS ap-south-1/2, Azure India regions, plus EXTRA_ALLOWED_ENDPOINT_HOSTS); IP literals need an explicit override; checked in each Bhashini adapter constructor so startup aborts (CLI exit 2)
- ml-worker: failed-job `error` carries only vetted messages (JobError/ApiError) or the exception type name — arbitrary exception text can echo personal values
- ml-worker: presigned object URLs are fetched without X-Service-Token; httpx logger is muted to WARNING because it logs full URLs
- ml-worker: template keys with brackets (dependant[i].x, nominee[0].x) are expanded from table/zone specs; dependant table has 6 rows; extra keys beyond the brief: worker.ration_card_no, worker.aadhaar_no, worker.migration_details, worker.work_duration_*, enrollment.fee_paid_on/membership_term/documents_attached/signature_type/application_no/registration_no
- ml-worker: /v1/process-once requires X-Service-Token and is disabled while ML_SERVICE_TOKEN is empty — it triggers real work and calls the api

## Seed, load test and API docs (milestone 12)

- seed: plain-main JavaExec (`./gradlew :api:seed`) that reuses the real crypto classes (envelope keys, FieldCipher, BlindIndex) and loads via Postgres COPY in parallel chunks, so seeded rows are decryptable by the running API
- seed: change_log triggers and the activation-consent trigger are disabled during load and change_log is rebuilt set-based afterwards; triggers are re-enabled before exit and a verify step checks consents, eligibility rows and nominee shares
- seed: ids and plaintext are deterministic for a given `--seed`; keys and IVs are random, so ciphertext differs between runs
- seed: synthetic Aadhaar numbers use prefix 9999 with a valid Verhoeff digit and phones use the reserved 60xxxxxxxx range, so no seeded value can be a real identifier
- seed: only the 20 demo workers get a PIN (bcrypt cost makes 10k PINs slow); seeded bundles carry placeholder signatures and no S3 objects
- seed: eligibility rows come from the real pure EligibilityEngine, so seeded state matches what the API would compute
- loadtest: hot endpoints are GET /v1/me/schemes (every worker app open), GET /v1/sync (every tech poll, scales with changes) and POST /v1/bundles (the heaviest write: signature check, 3 inserts, audit); check-in is about 4k/day and not hot
- loadtest: a multi-process Python httpx driver is the executed harness because the sandbox blocked running k6; the k6 scripts mirror it and are untested
- loadtest: fixtures (tokens, pre-signed single-use bundles) are regenerated per run; S3 is a moto stand-in because MinIO images could not be pulled in the sandbox
- docs: `OpenApiExportTest` fails when docs/openapi.yaml differs from the served spec (regenerate with `./gradlew :api:exportOpenApi`); the test-only probe controller is excluded from the spec
- docs: an OpenApiCustomizer adds the shared problem+json `Problem` schema, 401/403/default error responses to every operation and dedupes tags, instead of annotating each controller

## Review fixes (security)

- security: under profile `prod`, CryptoConfig refuses a blank or dev-default master/blind-index key and ProdSecretsGuard refuses blank or dev DB/S3 credentials (`bocw_app_dev`, `bocw_dev`, `minioadmin`); base application.yml no longer carries these defaults, application-dev.yml does, and non-prod falls back to the dev key when blank so tests keep working
- security: client IP uses `forward-headers-strategy: native` with Tomcat RemoteIpValve and `internal-proxies` (env `TRUSTED_PROXIES`, default private ranges) — right-most untrusted hop, spoofed XFF from outside the proxy list is ignored
- analytics: select list, GROUP BY and ORDER BY may not use count/measure columns inside CASE, a division/modulo whose divisor is not `nullif(x, 0)` or a non-zero literal, or any function outside aggregates/rounding/null handling (rule `branch_on_count`) — an error then cannot act as a count oracle; comparisons stay allowed because they cannot raise errors and their output is masked
- analytics: runtime data exceptions (SQLSTATE class 22) return an opaque message and no SQLSTATE; syntax/name errors (class 42) keep Postgres text because they do not depend on data
- identity: PIN login reserves the attempt in one UPDATE (increments, applies the lock at the threshold, returns the hash only if not locked) so parallel guesses cannot all be evaluated; a correct PIN resets the counter only when no concurrent attempt ran; 30 cumulative failures lock until an OTP-verified PIN reset
- erasure: erase deletes the worker's scan, audio and photo S3 objects after the DB step (best effort, idempotent), audits counts and returns `objects_deleted`/`objects_failed`; the manifest column is not read because it is not an array of keys
- capture: voice transcripts are returned with digit runs of 8 or more masked for callers lacking either restricted-field permission — techs still need to review the transcript, so it is redacted rather than withheld
- jobs: MlJobService.claim runs recoverExpired and notifies onDead itself, so a job that dies by lease expiry on its last attempt sends the bundle to needs_review whichever node recovers it
- audit: added `claim.read`, `claim.list`, `consent.list`, `enrollment.read`, `enrollment.list` (worker id or counts only), matching dependant.list/nominee.list

## Field team and emulation (APPS_PLAN §6.1–6.2)

- migrations: V70 (field team RLS, invites) and V71 (emulation_session), the numbers the plan reserved; V72+ left to the admin worker override
- rls: `field_tech` is visible to super_admin/system, to state admins and coordinators inside their regions, and to a tech for their OWN row only (not colleagues; rep5 proposed plain `region_visible`, which would have shown techs each other's encrypted phones)
- rls: `device`, `tech_enrollment_code` and `tech_invite` inherit visibility from `field_tech`; codes and invites are never visible to the field_tech role
- rls: `admin_user` shows an admin only their own row; login, refresh, the JWT device/emulation checks, OIDC/dev login and the dev seeder run under `RlsContext.system()`
- rls: device/tech lookups in ShiftService and BundleService moved inside the tech's RLS transaction (they ran in autocommit, which now sees nothing)
- rls: `analytics.tech_daily_metrics` joins `field_tech`, so an admin sees a tech's history only while the tech is assigned in their regions; accepted (staff metrics, region change is rare)
- techs: new status `invited`; login still needs `active`; the first successful device enrolment flips invited -> active and marks the invite accepted
- techs: phone encrypted under the tech's own key (`KeyOwner.fieldTech`, new purpose `staff_data`) and blind-indexed; unique among non-exited techs so an exited tech's number can be re-used
- techs: the phone appears only in the audited detail view, never in lists, audit detail, job payloads or logs; employee code is generated as `T-` + 6 digits when omitted
- techs: PATCH uses `version` in the body (409 `version_conflict` + `current_version`); techs are not synced, so no conflict_review row is created
- techs: `status` via PATCH only between active and on_leave; exit is its own idempotent endpoint (devices, refresh tokens, codes, pending invites revoked; open emulation sessions closed)
- invites: one endpoint `POST /v1/admin/techs/{id}/invite {channel}`; `sms` sends link and code as two separate SMS from a `notification` job; `in_person` returns the code once and never sends it
- invites: the job payload holds the invite id only; the code is stored encrypted under the tech key (`tech_invite.code_enc`) until sent, then wiped; a dead job marks the invite failed and revokes the code
- invites: deep link `https://ankita.support/join?e=<employee_code>` (base `bocw.identity.invite-link-base`); the link SMS goes first, then the code SMS
- jobs: `notification` jobs now have ONE in-process handler (`jobs.NotificationJobHandler`) dispatching on `payload.type` to `NotificationSender` beans; the eligibility notices moved behind it (JobRunner maps a kind to a single handler, so two handlers would have silently shadowed each other)
- purge: nightly at 03:15 IST under a transaction advisory lock; deletes OTP challenges, login challenges, refresh tokens, enrolment codes and unaccepted invites 24 h (`purge-grace-hours`) after expiry/use/revocation; refresh tokens are kept until their own expiry so rotated-token reuse is still detected
- emulation: perm `emulate_tech` for super_admin, state_admin and district_coordinator; the tech must be active and inside the admin's regions (404 otherwise, the same as RLS-hidden rows)
- emulation: the session lives exactly as long as its single token (10 min, configurable lower); the plan's 30-minute session is not used because the token cannot be refreshed: the app starts a new session (with a reason) to continue
- emulation: token perms are the tech's perms ∩ the admin's perms and region_ids the tech's regions ∩ the admin's, so emulation never widens what the admin could see; PII level is the tech's (full), justified by the mandatory reason and per-request audit
- emulation: starting a new session ends the admin's open one (`superseded`); only the starting admin or a super admin may end a session; state admins and coordinators see the history of sessions about techs in their regions
- emulation: the JWT filter checks `emulation_session` (open, unexpired, admin active, tech not exited) on every request, bypassing the verify cache, so ending a session or exiting the tech kills the token immediately
- emulation: read-only is enforced three times: EmulationGuardFilter (GET/HEAD allow-list, 403 `emulation_read_only`, audited `emulation.denied_write`), `CurrentActor.require()` refusing emulation principals on non-GET requests, and no `device_id` (no bundle or shift signature possible)
- audit: under emulation the actor is the real admin (`actor_type=admin`, admin id and role) with `detail.as_tech` and `detail.emulation_session`; carried by `AuditActor.detail` so the hash chain covers it
- audit: `ConflictAdmin.asWriter` no longer swaps the principal's role to field_tech; a scoped `WriteDelegation` capability lets admin roles pass the field-tech write checks, so RLS keeps the admin's scope and audit rows name the admin with `detail.via=conflict_resolution`
- apps: Android apps are a separate Gradle build under `apps/` (`./gradlew -p apps ...`), so AGP never touches the Spring build at the root; Android modules are included only when an SDK is found (ANDROID_HOME / local.properties) or with `-Papps.android=true`, so `:api-client:test` runs on a JDK-only machine
- apps: Kotlin 2.2.21 instead of the briefed 2.1.0, because shared-model already uses Kotlin 2.2 language/stdlib features (non-local return in expression bodies, `kotlin.time.Clock`); AGP 8.9.1, Compose BOM 2025.05.01, compile/target SDK 36, min 26 as briefed
- apps: shared-model is compiled into the apps build from `../shared-model/src/main/kotlin` (source-set reference, JVM 17 toolchain), not `includeBuild`, so the root build's Spring/Java 21 settings do not leak into the Android build
- apps: the API client is hand-written (kotlinx.serialization with snake_case naming, OkHttp) rather than generated from openapi.yaml: generators produce Android-unfriendly code for the oneOf/problem+json shapes and cannot express the signing, ETag and refresh rules; MockWebServer tests pin the wire format
- apps: phone-side encrypted storage is AES-256-GCM files with a non-exportable Android Keystore key in `noBackupFilesDir` (tokens, ETag cache, op queue, region mirror) instead of Room + SQLCipher; enough for one tech's region at pilot size and no native library (see TODO-PRODUCTION)
- apps: endpoints proposed in the rep5 design note (`/v1/me/profile`, `/v1/me/tech-summary`, `/v1/admin/techs|workers|dashboard/{card}`, `/v1/admin/emulation`, `/v1/me/schemes/{code}/listen`) are called with lenient DTOs; `/v1/me/profile` 404 falls back to `/v1/auth/me` + capabilities derived from JWT perms, optional cards say "not available yet"
- apps: voice commands are matched on the device against fixed per-language intent phrases (SpeechRecognizer with `EXTRA_PREFER_OFFLINE`); no audio leaves the phone for commands
- apps: the look is Ankita's own (site/BRAND.md), written once in core-android `Theme.kt` and shared by both apps: peacock buttons, marigold first screen and beta notice, brick only for Listen and warnings, no dark version whatever the phone is set to. Anek is bundled as two variable fonts (Telugu and Devanagari, each with Latin; about 650 KB in the APK together; licence in `apps/core-android/ANEK-OFL.txt`). The pictures are made from the site's drawings by `site/tools/android_pictures.py`. Nothing comes from another design system or shared library
- apps: field app strings are English-only for the pilot (techs and admins are NGO staff), with lint MissingTranslation disabled in that module; the worker app ships en/te/hi with te/hi marked as machine placeholders awaiting review
- apps: a signed check-in/out that cannot be sent is stored as the exact signed body and re-sent byte for byte, so the server answers `replayed` instead of rejecting a reused nonce
- apps: view-as-tech keeps the admin's session in memory only (never persisted); process death ends the emulation and the admin signs in again
- apps: admin OIDC uses AppAuth (Authorization Code + PKCE through the system browser, never a WebView); the username/password form exists only in debug builds for the dev profile
- apps: without an Android SDK in the sandbox, the Android modules were type-checked with a scratch harness (Robolectric's android-all jar from Maven Central + AndroidX AAR classes + generated R/BuildConfig stubs) and AGP configuration was checked with `-Papps.android=true help/tasks`; lint, resource merging and R8 run first in GitHub Actions
- ci: `android.yml` builds on push/PR touching apps, shared-model or the OpenAPI file, with no secrets (release bundle unsigned); debug APKs are uploaded only on manual runs; `android-release.yml` is manual-only, signs with an upload key from secrets, versionCode = 1000 + run number, uploads via r0adkll/upload-google-play pinned to a commit SHA, and production requires approval in the `play-production` environment

## Admin overrides, offline creates, /v1/me, OIDC, dashboards (APPS_PLAN §6.3–6.4)
- migration V72 (next free number) adds `record_source` (default `tech_typed`, CHECK-constrained) to worker, dependant, nominee and enrollment; the backfill marks rows whose worker has a capture bundle as `tech_capture`, with user triggers disabled so it creates no versions, change-feed rows or audit noise
- `record_source` describes who wrote the CURRENT state: every update re-stamps it (tech -> tech_typed, worker -> self_service, admin endpoint -> admin_override); history lives in `record_override` and the audit log
- `record_override` is append-only (no UPDATE/DELETE/TRUNCATE grant, immutability trigger even for the owner); the only change ever made is erasure redacting the reason through the SECURITY DEFINER function `record_override_erase`, called from the worker erase path
- override rows and audit details hold field NAMES only (filtered to `[a-z][a-z0-9_]{0,63}`), never values; the reason (10-500 characters) is sent in the JSON body and stripped before the body reaches the shared service
- admin add/override endpoints call the same WorkerService/FamilyService/EnrollmentService methods inside an `AdminOverride` context, so parsing, shared-model validation, dedupe, consent rules, RLS and events cannot drift from the tech path
- the role lists `WRITERS` were replaced by `WorkerWrites.canWriteWorker(actor)`: field_tech and super_admin always; state_admin / district_coordinator only through conflict-resolution delegation or the admin override context with `override_worker`; workers only where the endpoint allows self-service; never an emulation token
- super_admin keeps write access to the plain field endpoints (backward compatible, existing tests and tools rely on it); enrollment PATCH by state admins / coordinators on the plain endpoint stays (existing review workflow) and is stamped `admin_override`
- overrides require `If-Match` (428 `if_match_required` without it) and a stale version takes the normal 409 `version_conflict` + `conflict_review` path: an office edit never silently beats a field edit
- the conflict guard runs outside the write transaction so the conflict row survives the rolled-back write; the override row shares the write transaction (both or neither)
- `X-Record-Override` response header carries the override row id so the console can link to the history without changing response bodies shared with the tech endpoints
- override history (`GET /v1/admin/workers/{id}/overrides`) is readable by any admin who can see the worker; writing needs `override_worker`
- offline creates: client UUIDv7 becomes the record id; a create for an id that already exists answers `duplicate` + `entity_exists` with its version (lost response), a consent already on file answers `duplicate` + `already_recorded`; the op id stays the primary idempotency key
- a pushed worker create with `capture_bundle_id` in `data` is stamped `tech_capture`, otherwise `tech_typed`
- sync pull adds `record_source` and site geofences as GeoJSON (6 decimals) so the tablet can hint "outside the site" before a check-in; the server stays the authority
- `/v1/me/profile`: `display_name` is the admin's display name or the tech's employee code and is never set for workers (no personal data in a value apps may log or show on shared screens)
- `/v1/me/profile` exposes `capabilities` derived from role + perms (+ device, + emulation) so the apps never branch on raw roles; under emulation only view capabilities remain plus `read_only`
- `/v1/me/tech-summary` counts only, week = Monday to today in Asia/Kolkata, reads under the tech's own RLS and is audited
- worker list keyset cursor = base64url(`v1|sort|key|id`), sort `created_at` (newest first) or `renewal_due_on` (soonest first, only workers with an approved enrollment); `offset` kept for old clients; bad cursor = 400 `invalid_cursor`
- OIDC: Nimbus JOSE with a cached, rate-limited, retrying remote JWKS; RS256/ES256/PS256 only (HMAC and `none` refused); checks iss, aud, azp, exp/nbf/iat with 60 s skew on the injected clock, and the nonce (required by default, constant-time compare)
- OIDC: roles, regions and permissions never come from IdP claims (always `admin_user`); linking by email only when `email_verified` is true; failures log only the failing check name, never the token or claims
- OIDC: with no issuer configured the stub stays in place (501 `oidc_not_configured`); the JWKS URL must be https (localhost allowed for tests)
- dashboards are fixed SQL over the analytics views run through SqlGuard, the read-only executor, RLS and `<10` suppression; the field-team date bound is inlined as a DATE literal computed server-side (the executor takes no parameters); tiles needing a permission the caller lacks are listed in `omitted_tiles` rather than failing the whole dashboard; one `dashboard.read` audit row per call

## Voice: TTS and spoken questions (APPS_PLAN §6.5)
- migration V75 (plan number; V73/V74 left free for concurrent work) extends `job.kind` with `tts`, `asr_query`, `tts_prerender` and the reserved `graph_projection` (§6.6) in one constraint so a later migration does not have to drop it again; the Kotlin `JobKind` gains only the kinds that have code
- the ml-worker contract gets two kinds through the SAME internal endpoints; capture's `MlJobService` keeps the transport (lease, 204/404/409, backoff) and delegates payload/result of other kinds to `MlJobExtension` beans (voice implements it), so capture does not depend on voice
- result body: `tts` is an optional fifth key present only on tts results; ocr/asr/asr_query/failed bodies keep their four keys, so the existing golden files did not change
- tts output goes up by a presigned PUT on the internal endpoint bound to content-type only (the worker cannot know length/digest in advance); the api HEADs the object and checks size (and digest when the store returns one) before marking the clip ready, otherwise the attempt fails and retries
- audio format is fixed to `audio/wav` (mock and Bhashini both produce WAV); the mock is an integer-only square tone so the golden size + sha256 are identical on every platform
- the `job` row of a tts/asr_query job holds ids only; clip text (public text, or the worker's free text decrypted under their key) is assembled at claim time and exists only in the claim response
- cache key = BlindIndex HMAC (domain `tts_clip`) over `v1|public|phrase_id|phrase_version|canonical params|lang|voice|engine_label` (or `v1|worker|worker_id|lang|voice|engine_label|text`); including the phrase version (deviation from rep5, which had no version) means an edited phrase gets a new clip instead of stale audio; `bocw.voice.engine-label` replaces the per-engine version the api cannot know
- object names: `tts/public/<hex>.wav`, `tts/w/<worker_id>/<hex>.wav`, `vq/<worker_id>/<query_id>` (ids and HMACs only)
- public clips store their rendered text in clear (`tts_clip.text`): it is catalog text with non-PII parameters, and phones need it for on-device TTS first; worker clips store only `text_enc` (worker key); CHECK constraints enforce the split
- phrase parameters are validated twice: the DB (`tts_params_schema_ok`) limits schema types to date, number, amount_inr, scheme_code, reason_code, state_chip; the api requires every declared parameter, rejects unknown ones, normalises values (ISO date, integer) so equal requests share a clip
- scheme_code / reason_code / state_chip parameters are spoken as their own catalog phrase in the same language (fallback en); te/hi dates are read as dd-MM-yyyy digits (PLACEHOLDER until native month names are reviewed)
- the listen playlist is built from `SchemesService.chipsWithoutNominees` (new: same rows and chip logic as `/v1/me/schemes`, no nominee decryption, no audit); segments: scheme name, state, unlock date, reason, renewal-by date, amount + "not yet confirmed" for placeholder amounts; its ETag hashes lang, chip and segment texts/clip states (not the presigned URLs)
- listen never fails on the synthesis budget (SOFT: the segment comes without a clip and the app speaks the text); POST /v1/voice/tts is STRICT (429 `voice_rate_limited`); budget = clips a caller created in 24 h (misses only)
- worker clips (free text) are for the worker only (staff get 404 from GET /v1/voice/tts/{id}), need `voice_assist`, are served `no-store` with a 300 s URL and are hard-deleted on erasure (DELETE granted on tts_clip only)
- `voice_assist` is a new optional consent purpose (not required for activation; withdrawal has no other effect); public clips and listen do not need it because nothing personal leaves the server
- spoken questions reuse the bundle upload rules (presigned PUT bound to type, size and SHA-256; complete verifies; `hash_unverifiable` is refused); a per-worker advisory lock serialises the daily count so concurrent creates cannot exceed 20
- intents are matched by a small keyword table on the English translation plus a few te/hi words (call_ngo > renewal > claim_status > my_schemes, else unknown); the answer is the `intent.<intent>` phrase in the detected language and `action` tells the app where to navigate
- question audio is deleted right after the transcript is stored (and when the job dies); transcripts are encrypted under the worker's key, never logged; audit `voice.query`, `voice.query.transcribed`, `voice.query.read` carry ids and language only
- the mock ASR "hears" a question when the audio starts with `mock-query:<intent>` (test hook for the asr_query golden file); real engines ignore it
- pre-render: an in-process `tts_prerender` job renders every fixed phrase × `bocw.voice.languages` (en, te, hi); queued on ApplicationReadyEvent and by a statement trigger on any `tts_phrase` write; scheme name changes reach the catalog through a row trigger on `scheme` (flag `app.tts_phrase_sync`, the record_override_erase pattern), so live synthesis is only needed for dated/amount phrases
- the phrase catalog is readable by every role (public reference data) and writable only by super_admin/system or the scheme sync trigger; tts_clip RLS: public rows for all, worker rows through the worker row; voice_query through the worker row
- seeded phrases: en copy is the reviewed source; te/hi are written as `machine_placeholder` with `needs_review = true` (scheme names keep the V40 te/hi text, also flagged)
- erasure: a `WorkerErasureHook` interface in enrollment lets modules clear their rows inside the erase transaction and return object keys; voice deletes worker clips, clears transcripts, soft-deletes questions and returns clip + audio keys for deletion

## Ontology and semantic graph (APPS_PLAN §6.6)
- Ontology file `docs/ontology/bocw.ttl` (OWL 2 + SKOS, version IRI `.../bocw/1.0.0`) is hand-maintained Turtle and the single source of truth; processResources copies it to the classpath (`ontology/bocw.ttl`) like the ml-worker templates, and a test checks the copy equals the docs file
- RDF4J (`rdf4j-rio-turtle` 5.1.6) parses it, not Apache Jena: Turtle parsing is all we need and RDF4J's Rio pulls far fewer dependencies than jena-arq; SHACL shapes skipped for now (the shared-model validation stays the enforcement point)
- Namespace `https://ontology.bocw.example/bocw#` (example domain like the demo accounts) until the NGO owns a domain; changing it is a version bump of the file only
- Bindings live in the TTL as annotations: `bocw:column "table.column"` (or a bare table on classes), `bocw:boundTo "view.column"` (analytics), `bocw:code` (stored SKOS code), `bocw:ttsPhrase` (voice phrase id); shared bookkeeping properties (`recordId`, `createdAt`, ...) bind many columns, but a column may bind only one data property (parser rejects otherwise) so its privacy is unambiguous
- Privacy classes: `_enc`, `_bidx`, names, numbers, free text, exact ages and death date are `pii`; social category and every Aadhaar column (incl. `aadhaar_last4`) are `restricted`; codes, enums, booleans, ids and record dates are `pseudonymous`; board/fees/version/region ids `public`. `dependant.disability` is `pii` (health data) although unencrypted
- Test against the live schema: every column of worker/dependant/nominee/enrollment must be bound; every `_enc`/`_bidx` column is pii/restricted and a column with its own key (`EncryptedColumns.purposeFor` != worker_data) is restricted; no binding may point at a missing column or analytics view column
- te/hi labels are PLACEHOLDER translations; reason-code labels copy the V75 phrase texts so the explanation text and the "listen" audio say the same thing
- Migration V80 (not V76): the plan reserved V80 for this; other agents own the numbers in between
- `ontology.term` / `ontology.binding` are written by the app (`bocw_app` has write grants) at startup under an advisory lock and only when `ontology.load_state.checksum` differs: deviation from rep5's "read-only for bocw_app", because the loader runs in the app and no migration can read the classpath file; the tables hold reference data only
- Graph in plain Postgres tables `graph.node` / `graph.edge` (not Apache AGE: RDS has no AGE and Cypher would bypass RLS and the SQL guard); node id = entity id; predicates are full ontology IRIs
- Graph content is an allow-list in code (`GraphProjector.PROJECTED_COLUMNS`), each entry bound to a public/pseudonymous ontology property (tested); values stored as strings in `props` jsonb; no names, phones, addresses or encrypted values ever enter the graph
- Graph RLS: `graph.visible(region_id)` = `app.region_visible` plus global reference nodes (schemes, region_id null) for staff roles; the worker role sees nothing
- Ownership: the worker's own nodes/edges (worker, family, enrollments, consents, claims, capture bundles, eligibility edges) carry `worker_id` and are rebuilt as a whole on every change (delete + insert under a per-worker advisory lock); shared reference nodes (scheme, region and parents, site, field tech, device, shift) are upserted and never deleted by a worker change
- Feed: the `graph_projection` job reads `change_log` by its own (txid, cursor) position with the sync's snapshot-xmin rule (no rows of in-flight transactions are skipped), maps each row to its worker and rebuilds from current DB state, never the log payload; a scheduler queues one deduplicated job every 30 s, the job drains up to 20 batches of 500 rows
- A soft-deleted or erased worker has no graph: the projection deletes the subgraph when it sees `deleted_at`, and erasure deletes it inside the erase transaction through a `WorkerErasureHook` (hard delete, not soft)
- Neighbourhood endpoint is admin-only (super/state admin, district coordinator), depth 1..2, ids/kinds/predicates only, max 500 edges, audited `graph.neighbourhood`; an edge to a node the caller cannot see is dropped
- `analytics.graph_edges_agg` is built over the graph tables (not the base tables) so it shows exactly what the graph holds; `has_workers_in` and `eligible_in` have no month (current state), `claimed_in` uses the filing month and `captured_in` the capture month (India time); counts go through the normal `[count]` suppression
- Catalog `concepts[]`: all SKOS concepts and schemes plus data properties bound to an analytics column; `bound_to` includes the concept scheme's bindings and only lists relations the caller may query; read from the loaded `ontology` tables, falling back to the in-memory model before the first load
- Explanations reuse the engine: `EligibilityEngine` now records an `EngineStep` trace (step, ontology local name, reason code, value class) for each rule result and returns the winning rule's trace with the outcome in `SchemeOutcome.steps` (not stored); the endpoints evaluate live for today rather than reading the stored row, so the trace always matches the decision
- Explanation steps never carry values (dates, ages, names); `unlocks_on` is left to `/v1/me/schemes`; for staff a step whose concept is a pii/restricted property (dependant disability) is masked as `withheld`; the worker sees their own classes
- Dependant/nominee conditions are reported per condition key with one shared class (anyone on record meets all of them / nobody does / no family on record = unknown), as the engine filters candidates on all conditions together
- Worker explanation reads are not audited (like `/v1/me/schemes`); staff reads are (`worker.scheme.explanation`, scheme code and state only)

## Object encryption, queued object deletion, cross-node key eviction (review rep5 §7 #1-#3)

- Objects are encrypted by the api with a random per-object AES-256-GCM key; that key is FieldCipher-encrypted into `<table>.content_dek_enc` under the worker's `worker_data` key (or the bundle key before a worker is known), so attach re-wraps 32 bytes instead of rewriting objects and a worker shred covers every object copy
- Uploads go to a plaintext staging key `incoming/<base>` (presigned PUT keeps the signed size/SHA-256); the api seals on completion and deletes the staging copy after commit, rather than having phones encrypt (no key distribution to devices) or overwriting in place (versioning would keep the plaintext version)
- Each seal writes a fresh `<base>~<seal id>` key stored in the row: concurrent completions can never overwrite each other's ciphertext; losers' objects are deleted; the attach-during-seal race answers `retry` and keeps the staging copy
- The ml-worker gets decrypted input from `GET /internal/v1/jobs/{id}/content` (service token + `X-Ml-Worker-Id` must hold the running job's lease, no-store, audited) instead of presigned URLs to decrypted copies: no plaintext copy is ever written back to storage and the ml-worker never holds keys; payloads carry a relative `content_path` and the ml-worker refuses absolute URLs so the token only goes to the api
- Worker TTS clips: the ml-worker still PUTs via a presigned URL, but to the staging key; the api seals on the result; phones play worker clips from `/v1/voice/tts/{id}/audio` (decrypted for that worker only); public clips stay plaintext and shared
- Spoken-question audio loses its `content_dek_enc` when transcribed (or when its job dies), so it is unreadable even if the deletion fails; a failed deletion is queued instead of left best effort
- Rows from before V82 without `content_dek_enc` are refused (410), never served as plaintext; a one-off re-encryption is listed in TODO-PRODUCTION
- Erasure order: audit -> destroy keys (worker + every bundle linked to the worker) -> one transaction clears rows and enqueues `object_delete` jobs (transactional outbox, 12 attempts, exponential backoff) -> revoke sessions; `EraseResponse` reports `objects_queued` instead of `objects_deleted/objects_failed` (deletion is asynchronous now)
- Deletion jobs include each key's base key (pre-V82 plaintext location) and staging key; payloads hold storage keys only (ids/HMACs); a dead job is audited `objects.delete_failed` and keeps its keys for a manual re-run
- Bundles never linked to a worker get their own erase endpoint (`POST /v1/admin/bundles/{id}/erase`, super_admin, reason): bundle keys first, then soft delete, open jobs marked dead, objects queued; linked bundles answer 409 (erase the worker)
- Key cache eviction uses Postgres LISTEN/NOTIFY (`bocw_key_destroyed`, payload = owner id, sent on commit even when 0 keys were left) on one dedicated unpooled connection per node; while it is disconnected the node bypasses its cache entirely and starts empty on reconnect, so correctness never depends on delivery; evicted owners are tombstoned for the TTL so a racing read cannot re-cache their key
- Migration V82 (V81 left free for concurrent work): columns only on existing tables (table-level grants and RLS already cover them), `job_kind_check` redefined with `object_delete`; `tts_clip_worker_encrypted_ck` is NOT VALID so pre-V82 dev clips do not block the migration


## Review fixes: OIDC replay, voice consent and staging, app/server contract mismatches

- OIDC nonce is now server-issued: `POST /v1/auth/admin/oidc/start` returns `nonce` + `login_binding` (32 random bytes each, base64url); only their SHA-256 is stored (`oidc_login_nonce`, 10 min TTL) and `/oidc` consumes the pair with one `DELETE ... RETURNING` after the token verifies; a wrong binding does not consume the nonce
- The binding is a second random secret the app keeps (never sent to the IdP), so an id_token read from a log plus its `nonce` claim is not enough to log in; the IdP-facing `state` stays AppAuth's own
- Exchanged id_tokens are registered (`oidc_token_seen`) by sha256(`iss` + `jti`) or, when the IdP sends no `jti`, sha256 of the whole token, until `exp` + skew; a repeat is 401 even with a fresh nonce. Both tables hold hashes and times only, no RLS (not region-scoped), purged nightly by CredentialPurgeJob
- `/oidc/start` answers 501 while the stub verifier is active and 429 beyond 10 000 pending nonces (cheap guard for an unauthenticated insert); real per-IP limits belong at the edge (TODO-PRODUCTION)
- `bocw.identity.oidc.require-nonce=false` still accepts a token without nonce, but a nonce or binding that is sent must be a valid server pair, and the token replay register always applies
- Field app: the nonce and binding are kept in `rememberSaveable` so an activity recreated behind the Custom Tab can still finish the sign-in
- Worker TTS jobs carry `staging_key` (the `incoming/tts/w/<worker>/<hmac>.wav` key: worker id + keyed hash, never text) so the plaintext a late ml-worker PUT left can be deleted after the clip row was erased; it is deleted on result (row gone or worker erased), on a claim that finds the row gone or undecryptable, and when the job dies
- `VoiceStagingSweep` (hourly, advisory lock, 500 rows per table per run): deletes the staging copy of every `voice_query` past `expires_at` (any status, also erased or withdrawn rows; the presigned PUT lives 10 min, the row 1 day) and of worker clips `failed` for more than 2 h (longer than any ml-worker lease); rows are marked `staging_cleared_at` (V83), reset when a failed clip is queued again
- `voice_assist` withdrawal: a new `ConsentWithdrawalHook` in enrollment (no voice dependency there) runs when the LAST active consent of a purpose is withdrawn; VoiceErasure implements it with the same deletion as erasure (`deleted_reason = consent_withdrawn`), the worker's keys stay; object keys go to the retried `object_delete` job in the withdrawal transaction
- `complete()` re-checks `voice_assist` under the row lock: without it the row is marked failed, the staging upload deleted and 403 `voice_assist_consent_required` returned; the ASR claim re-checks it too (job not handed out, audio deleted). `get()`/`audio()`/`clip()` are not gated separately: after withdrawal the rows are gone or soft-deleted, so they answer 404
- Migration V83 (`oidc_replay_voice_staging`): two new tables with `GRANT SELECT, INSERT, DELETE` to bocw_app, two nullable columns on existing tables (their grants and RLS already apply)
- App/server contract samples live in `docs/contracts/app/*.sample.json`: the api test `AppContractSamplesTest` asserts they equal what the server DTOs serialise to (application.yml Jackson settings), the api-client `ServerContractTest` decodes the same files, so a mismatch fails one build or the other
- Client models now mirror the server: `EmulationStartResponse{session{id, expires_at, tech_employee_code,...}, access_token, expires_in}`, `DashboardResponse{name, tiles[], omitted_tiles, caveats}`, `ListenResponse{segments[{clip}]}`, `TechSummary` with the server's field names
- The server sends `renewals_due30d` (Jackson's snake case does not split digits); the wire name is kept (changing it would break existing clients) and the description now says `renewals_due30d`; the client pins it with `@SerialName`
- A1 cards are the server's dashboards `overview`, `field-team`, `renewals`; each renders one small table per tile (title from the server)
- Listen fallback plays only absolute (presigned) clip URLs; a worker clip's api path would need the bearer token and is not part of scheme playlists
- Offline enrollment: on `OfflineException` the sealed bundle (signature, typed fields, GPS) is stored in SecureFiles (`pending-bundles.json`) and re-sent by the sync agent before the edit queue; the server is idempotent on the bundle id; a bundle refused for good (4xx other than 401/429) is kept and skipped rather than dropped
- Offline creates are sent as bundles, not `/v1/sync/push` creates; `PushOperation` now has `op`, `worker_id`, `data` (and `PushOperation.create(...)`) so queued creates can use push when a screen needs them
- Region pickers (A7 invite, A10 add worker) read the new `GET /v1/me/regions` (admins only; every region for a super admin, whose profile `regions` is empty by design) and fall back to the last profile's regions without signal; ids are never typed
- Release workflow: the field app's OIDC issuer/client id come from repository VARIABLES `OIDC_ISSUER` / `OIDC_CLIENT_ID` (compiled into the app, not secret); the job fails for `app=field` without an issuer and checks both against a URL/id character set because they end up in a Java string literal
- ShiftFlowTest 'malformed bodies and validation' asserts the error body has no "91" while the body carries a random request_id UUID: it fails about 1 in 30 runs (seen once here, then passed); assert on the errors array only


## One sign-in, roles an admin manages, and three checks before a deletion

- A mobile number is the sign-in for everybody. Staff ask for the code with the worker's own call, so the API still never says whose a number is; only a right code gets a different answer. A PIN is the second half for staff because an SMS alone would open other people's records. The PIN belongs to the number (`staff_login`, keyed hash), not to a row in `field_tech` or `admin_user`, so one person with both has one PIN
- The first PIN can be made only while an admin has opened the set-up (seven days). Without that, whoever holds a recycled number would become staff
- Field phones keep their own key: the first sign-in with number and PIN enrols it, and `/v1/auth/tech/*` is used from then on. Signed check-ins and captures do not change
- Roles are a base (what row security knows: which records) plus ticked permissions (what the services check). New permissions `work_cases`, `hide_worker`, `confirm_erase`, `manage_users`; the last one cannot be put in a role, so nobody can hand themselves more
- Hiding keeps everything, releases the mobile, and ends the worker's sessions. Restoring recomputes the phone index; if somebody else has the number by then, it becomes a shared number
- The three checks are in the service, in a CHECK on `erase_request`, and in a trigger on `data_key` that refuses to destroy a worker's keys without a finished request. The request is committed as done before the keys go, so a crash in between can be repeated
- "Three people" is checked by mobile number, and a field tech who gave the worker a sign-in code in the last 30 days cannot be the one who confirms. An admin sees when the worker signed in with a staff code at all
- A worker who cannot answer (died, cannot be reached) is replaced by four steps in order: hidden, the family's yes with papers a field tech has seen, one admin, another admin. The order is in the service, in CHECKs on `erase_request` and in a trigger (V87), because staff alone must not be able to skip the family. The papers are ticked, not photographed: a copy of a death certificate would be one more thing to protect and delete
- The person checks read the worker's mobile from the encrypted number: a hidden record has given up its index, and a field tech could otherwise have confirmed for themselves
- A captured form without a worker still has nobody to ask, so deleting one stays off


## Forms that end as records, work that is never lost, and an honest notice

- A typed form becomes a worker's record when it arrives (`FormIntake`): worker, family, consents, enrolment and `active` in one transaction, so the worker can sign in minutes after saying yes. A form that cannot (`duplicate_phone`, `consent_missing`, `validation_failed`) keeps the reason in `capture_bundle.record_problem` and waits under "Forms to finish" in the Field app and on the office page. Nothing merges two people by itself: adding a form to an existing record is somebody's choice, made with the initials and the age of that record in sight, and asked a second time when the name differs or the ages are more than three years apart. A form filled in before the worker took their consent back does not open their record again (`consent_withdrawn`)
- A mobile can belong to two people. Staff say so, both records are marked `phone_shared`, and both sign in with the SMS code and then their card number's last digits or their PIN. The PIN is accepted there because a new worker has no card number for weeks; it is as long as the four digits asked for otherwise, and needs the SMS code first
- Card number and PIN work with the number typed into an enrolment too, not only with the NGO's list (`enrollment.registration_key`, V89)
- Consent is only ever changed in a form by the field tech who is with the worker, never from the office, and a yes given while a form is corrected carries that time. Reading a form that belongs to a worker takes the office a reason, like the record itself; changing or opening a waiting one takes `work_cases`
- `accept: true` on a form without a worker is refused (409 `no_record_yet`); it used to look finished and leave the worker without a record
- Office staff write a form's record under a named delegation (`WriteDelegation.formIntake`) for their own districts; field techs finish their own forms
- The worker's consent is part of the signed form: which notice, in which language, played or read out, and tapped by the worker. The notice is built from the website's privacy texts (`apps/tools/consent_notice.py --check` runs with every push), in all eight languages. Its version says `draft` until every language is checked. The app asks for no details before the yes, and "no" writes nothing down
- Check-ins, check-outs and forms go into one list on the phone (`Outbox`), signed and stored before they are sent. The server refusing one for good sets that one aside with its reason; the others go on. A check-out never overtakes its check-in
- The open shift is remembered on the phone from the last answer of the server plus what is not sent yet, so a day without signal can be started and ended. Hours are counted from the times on the phone when both ends have one, because an event signed without signal arrives hours later
- Signing out keeps unsent work on the phone, locked, for the same tech; another tech on the same phone does not see it. A phone makes a new key at each sign-in by number, next to the one in use, and changes over only when the sign-in has worked. The server takes what any key of the same tech signed that nobody has revoked, so what was signed before still counts. A stored file that cannot be read is put aside, never deleted, and the Me page says so
- Sign-in attempts are limited for each network address as well as for each number; when the whole service sees too many failures, each address gets a sixth of its tries. The first version refused everybody then, which would have let a stranger close the door for all workers. The numbers are high enough for a camp behind one mobile connection. They are in `AppProperties.Identity`, and `docs/SIGN_IN.md` lists them
- Deleting for good also empties what was never under the worker's key: card, application and acknowledgement numbers, places, ages, family relations, claim references. A form that never became a record has no worker who could give the first yes: finish it as a record first, then the three checks apply. Whether staff may delete such a form alone is the NGO's to decide
- The privacy page names what is locked and what is not, and says that a deleted record stays in backups for up to 14 days (7 on the server, 7 more in the provider's snapshots). `ankita restore` deletes the records again that were deleted since that backup
- The ids of deleted records are also kept in a file outside the database, every ten minutes, because a restore is most often needed when the database is gone. What came back is hidden before the front door opens and deleted again without new checks, because all of them were there the first time (`erase_again`, which only the owner of the database fills). When the list may have a gap, the command says from when. Old archives go on time even when a new one cannot be made, but the newest one always stays: losing every backup in the week the database is failing would be worse than keeping one longer
- One class compares worker PINs (`WorkerPins`), so every screen counts wrong tries the same way. Tries after an SMS code also count for the mobile over a day
- A reason for hiding a record stays with the record and is cleared when it is deleted for good; the audit log keeps that it happened, by whom and when. The admin's reason for the deletion itself stays in the log, and the page says not to write names
- What a form does is written to the audit log when all of it holds, so the log never names a record that was undone (`AuditService.whenItHolds`)
- Staff write down what became of a form at the board: sent, then approved with the number and the date on the card, or refused, in the Field app and on the open record in the office. A worker's benefits and the renewal date hang on it, and until somebody writes it down the apps say that the form is filled in, not that the board is checking it (`card_status: filled`)
- The number on the card has one address for everybody, also for workers from the NGO's list (`PUT /v1/workers/{id}/card-number`). The next import keeps what staff wrote, and finds people enrolled here by that number
- What a card says has one address too (`PUT /v1/workers/{id}/card`: number, date, 1 or 5 years). It answers the form that is with the board, puts the current card right, or, with `renewed`, starts a new membership and makes the old one history. Somebody who is only on the NGO's list gets their first membership this way, so their benefits open as well. Whether a renewal keeps its number at the board is not known: staff write what is on the card.
- A new form counts as a renewal from the day the card is due (`renewal_due_on`). Before that, or while a form is on its way, nothing new is made, and the answer says so (`new_form: false`) instead of only "done".
- Where nobody wrote down when a card ends, the apps say that they do not know, never that there is no need to renew.
- In a record, what staff did with a form is newer than the NGO's list and is shown, except that an approved card on the list stays "approved" while a new form is on its way. `lapsed` means that the date on the card is over; `renewal` is only what the list says.
- A card number is compared the same way everywhere (`Registration.signInKey`), also when it does not fit the board's pattern. A hidden record gives its number up when staff write it down for somebody else, and whoever brings the record back is told.
- A tech's phone holds the workers of one tech and their districts: another tech, or another district, starts with an empty copy


## The worker app in eight languages, and help that answers

- The Android worker app has the website's and the iPhone app's eight languages. Kannada, Odia, Tamil, Urdu and Bhojpuri are not written twice: `apps/tools/worker_texts.py` takes them from the iPhone app, the sign-in pages and the website, so a native speaker checks a line once. The few lines only Android has are in `worker_texts.json`. Every push fails when they drift apart
- Every language but English is a draft, and pages about money, rights and help say so ("we are still checking the words"), as on the iPhone
- A Hindi voice reads Bhojpuri, and Urdu where the phone has no Urdu voice, as on the website. The question page can be answered by touching a picture, because many phones cannot hear these languages
- The help page has the board's numbers and 112, 181 and 1930. The NGO's own number and complaint officer are empty until the NGO gives them, and the app says "soon". `apps/tools/contacts.py` refuses a made-up number in every build and an empty one in a release beyond the internal track
- Money after a worker's death (`DEATH_*`, `FUNERAL_*`) is shown as "If you die, your family can ask for this", with the nominee and without a claim button, in both worker apps, as on the web. The server took such a claim only from the nominee of a worker who has died already
- The sign-in SMS says Ankita and is in the language of the app or page that asked. Each text fits one SMS. A real SMS sender needs the wording registered with the telecom companies, one entry for each language


## Working a case: claims, family, nominee and a death

- What a worker starts on their phone waits on one list for the staff of their area, longest wait first (`GET /v1/claims?open=true`), on the office page and in the Field app. Names on the list are initials; opening the worker shows them, with a reason
- One address answers "what about this worker?" (`GET /v1/workers/{id}/case`): person, family, nominee, a death, benefits and claims. Each thing written there works the benefits out again at once, so staff see what it opened
- Field techs write down that a claim has gone to the board, that it has not after all, or take a claim that was only started away again, with a reason. What the board answered is for the office
- A death needs a look at the certificate and can be taken back while no claim for the family has been sent. The nominee whom the worker chose is not changed after the death. Claims the family started go away together with a death that was written down by mistake
- "Not for you" is only said when it is known. A missing detail gives `details_missing` or `age_unknown`, and a worker who took back the yes to reminders gets `paused`; every page shows these three as "we do not know yet", with what to do. While it is paused no benefit is worked out and no SMS goes out
- Before a yes in a worker app the notice is shown and can be heard, in the worker's language, and its version is stored with the yes. It is the same text as before a form (`apps/tools/consent_notice.py`), without the line that a no means that nothing is written down
- The board registers workers who have completed 18 years and not completed 60 (BOCW Act 1996, section 12), so the ages are 18 to 59 everywhere. Staff can still write a higher age for somebody who has a record already
- Only a refusal ends a session on the phone (401 or 403). A fault of the server is treated like a lost connection
- A restore ends every session and every unused one-time code, and lists what somebody has to check by hand
- A form whose name is on the NGO's list already is not made into a second record by itself: staff see village, district and the last digits of card and mobile, and say whether it is one of them. An age up to a few years off still counts as the same person
- A new mobile, or none any more, is written down by staff after a look at a card or an ID. It ends the worker's sign-ins, and so does a new PIN on every other phone, and a one-time code from staff
- A browser stores no sign-in key, also for field techs, because computers are shared
- A card that must be renewed soon is still good, so claims can be started in that month. Nobody is told to renew once a new form is on its way, on any page or by SMS
- A listed card without a date gives `card_date_missing`, which the pages show as "we do not know yet"
- Each nominee claims their own share. The board's rule for several nominees is not known to us, so staff write down what the board pays
- One "stop" ends every open yes for that purpose, however often it was given. A paid claim can be opened again with a reason, when it was written down by mistake
- What the board wrote when it said no is shown to the worker as staff typed it, in the language they typed
- A restore never replaces the data before the whole backup has been read, and keeps what was there for 7 days
- Enrolling does not wait for a check-in or a work site. The office writes work sites down by name (`/v1/sites`); without an outline on the map the phone's place is stored and not compared
- A form that nobody has sent to the board is on a list for the field tech and the office, renewals too, whatever the card says. After a week the worker is reminded of the date after all
- What the server has shortened is never put into a box to type in: a new bank account is typed whole and twice, a corrected name whole
- When two people changed the same thing, the first change stands, the second person is asked to look again, and the office page shows what was not taken
- A worker comes in by a form only, because only the form asks for their yes
- A lost answer signs nobody out: the refresh token before works again while its successor was never used, and a code from staff works again for ten minutes from the same screen. A copied token is still found out as soon as both sides have asked
- A worker's own collision waits on no list: they are told and save again. What waits for the office shows the worker, who sent it, what the record says now and what would change, and cannot be put on top of something newer
- All eight languages of the Android worker app come from the shared texts, English, Telugu and Hindi too, so that no language says something else
- A form that was filled in and is not going can be taken away with a reason. The board has not refused it, and no page says so
- The figures count everybody, without names, and the privacy page says so. The permission to use details for a better service covers everything beyond counting; nothing uses it yet
- Claims of a hidden record are not on the work lists
- Any record in the area with the same name and nearly the same age brings up "is it the same person?", not only the NGO's list, because a renewal comes in as a new form too
- The Field app asks for the location where a form is signed, not only at a check-in, and keeps what was typed when it is refused
- With a date that is over and a new form on its way, benefits wait for the board. Nobody is told to renew twice, and "good until" is shown only while it is true
- A record belongs to one district. When the worker lives in another one now, an office role that sees both moves it (by adding a form from there, or on the open record), and it is logged. A field tech cannot take a record from a district they do not see: they hear only that there may be one, ask the worker, and leave the form for the office
- The question "is it the same person?" shows six people at most, says when there are more, and narrows them by the end of the card number
- The Field app signs with a key that needs the phone's own lock. Android 11 and newer: a PIN, a pattern or a fingerprint. Android 8 to 10: a fingerprint only
- While the server restarts, the apps show what they have saved, and nobody is signed out
- The apps and the pages after sign-in offer the benefits that the website lists, no more and no fewer (a test compares the two). Each says who it is for or when, because "you can ask" is only half of it. Money for school is not on the board's list as we know it, so it is switched off until the NGO has asked
- Help after an accident, an illness or a death is open from the day of the card. No SMS says "now you can ask" about it
- The form asks the worker whether they registered with Ankita before, while they are still there. With a "no", a name that another district has too does not hold the form up; a mobile that another district has still does
- When the office gives a field tech other districts, their open check-in ends. A lost phone is signed out and loses its key with one button; a new PIN alone does not take the key away, because forms that were not sent yet are signed with it
- A refused form takes away no card that the NGO's list still has
- Birth and marriage money follows the sentence on the screen: a woman worker, a wife (birth only), and up to two daughters of 18 or more; marriage is not for somebody with a husband or wife on record. A test goes through those cases
- Whoever says that they registered before, or is not sure, gets no new record in silence: when nobody with the name, the age or the mobile fits, staff look again by another spelling, an old mobile or the card number, and only then make a new one (`said_before`, `look_for`)
- A worker who comes in by a form has the name of the district written down, because the office's tables go by it
- A form without a mobile, for somebody whose record has one, asks whether they still have it. If not, it is taken out, whoever has it is signed out, and staff give a code. Whichever way a mobile is changed, the old phone is signed out
- A worker's details are put right on the open record of the office page, with the whole record in sight, not from a list of initials in the Field app
- An invite code whose answer was lost works again for ten minutes, until somebody has signed in with it, and only the newest key counts
- One number can work in the field and at the office: a lost phone or a new PIN counts for both
- Staff can write down that a worker wants no reminders and no benefits worked out. The yes comes only from the worker again
- A card can be put right while its renewal is with the board; the renewal is not touched
- After a change without signal the Field app keeps its list in sight and fetches everything again at the next sync
- Whoever comes in with the NGO's list has their benefits worked out during the import, and the nightly run finds everybody who has no answer for a benefit yet. An update that changes a benefit ends with `UPDATE eligibility SET recheck_on = current_date`
- A newer copy of the list that changes a mobile signs the old phone out too
- Whoever may work on forms and claims may put a worker's name, age, mobile and card right: the page has one tick for all of it, and every change is logged
- Somebody from the list is found again by name with mobile, receipt or camp, by every one the list ever had. Two people who have only the name and the camp in common stay two, and the report names the line
- Somebody whose card ends when they are 60 or more gets no "renew it", but a word about the pension. Whether the board renews at that age is a question for the board
- The list "Cards to renew soon" leaves out whoever gets no SMS about it: a worker who has died, and one whose form is on its way
