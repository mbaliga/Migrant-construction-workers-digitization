
## ml-worker
- [ ] PLACEHOLDER bounding boxes in `ml-worker/templates/ts_form_xxvii.yaml` must be calibrated against real scans of the printed Form XXVII (both pages); add a calibration/overlay tool and per-page deskew/anchor detection
- [ ] Bhashini adapters are SKELETONS: verify the pipeline request/response shapes, auth headers, service ids, language-code mapping, language identification (ASR with no hint raises NotImplementedError), OCR confidence and Telugu transliteration against the live service
- [ ] Real OcrEngine (handwriting Telugu/English) + vision-model second reading and confidence reconciliation; real FactExtractor (LLM) — only a regex mock exists
- [ ] Endpoint guard is lexical: a `.in` domain does not prove India hosting; verify data residency per vendor, and pin egress at the network layer as well
- [ ] Photo and signature zones are not cropped/stored by the worker; add crop upload (needs an api upload contract)
- [ ] Job timeout cannot kill a hung engine thread; move engines to subprocess/async with real cancellation and add a worker concurrency setting
- [ ] Add metrics export (Prometheus) beyond /metrics-lite, and request-id propagation from the api job payload into logs
- [ ] Dockerfile is not built in CI; add an image build + healthcheck smoke test and docker-compose wiring check

## Platform (foundation)
- [ ] Real KMS: only the local master-key KeyService and an AWS KMS stub exist; the master key comes from env. Use KMS/HSM-backed wrapping, key rotation and separate keys for aadhaar and social_category with restricted IAM
- [ ] Real OTP/SMS provider (DLT-registered sender, templates, delivery receipts, rate limits, abuse controls); only the `OtpSender` mock exists
- [ ] Sub-AUA onboarding with the licensed AUA/ASA partner for Aadhaar face authentication; only the `AadhaarAuthProvider` mock exists, no real calls are made
- [ ] Real form OCR templates calibrated on real Telangana Form XXVII scans (placeholder zones today); see ml-worker section
- [ ] Verified scheme amounts and rules: all seeded schemes carry PLACEHOLDER amounts (`scheme.amount_verified = false`) pending NGO/board verification
- [ ] Security audit and penetration test (auth, RLS bypass attempts, signature verification, presigned URL handling, SQL console for the AI query endpoint)
- [ ] DPDP Act review: consent notice text/versions per language, purpose limitation, retention schedule, erasure SLA, breach notification process, data-processor agreements, DPO
- [ ] Backups and PITR: managed Postgres with point-in-time recovery, restore drills, object storage versioning/replication, audit_log archival
- [ ] Monitoring and alerting: metrics, tracing, SLOs, error budget alerts, log shipping with scrubber verification, uptime checks, job-queue depth and age alerts
- [ ] Secrets: all defaults in `.env.example`, `application.yml` (JWT secret, master key, DB passwords, MinIO keys, `bocw_app` password in the migration placeholder) are dev-only; load from a secret manager and rotate
- [ ] DB roles in managed Postgres: Flyway owner must be a non-superuser with CREATEROLE only during the first migration; verify bocw_app is NOSUPERUSER/NOBYPASSRLS in every environment; connect through a pooler that preserves transaction-local settings (transaction pooling is fine, session pooling with leaked SET is not used)
- [ ] Schedule monthly `audit_log_ensure_partition(next_month)`; partitions exist only through 2028-12, rows beyond land in the default partition
- [ ] Audit hash-chain verification job and external anchoring (periodic head hash to WORM storage) so truncation of the tail is detectable
- [ ] change_log pruning/compaction and a cursor-expiry policy for devices that stay offline for long
- [ ] TLS is assumed to terminate at the edge; add HSTS, trusted-proxy configuration, and rate limiting at the gateway (the web sign-in is served from the same origin as its API, so it needs no CORS allow-list)
- [ ] `analytics.team_output_by_day` and `analytics.origin_states` read the base tables on every call; move them into the nightly rollup before the worker table grows past about a million rows
- [ ] API container: Dockerfile build was not verified in this environment (TLS interception blocked the Gradle download inside docker build); run `docker compose build` in CI and add an image scan
- [ ] CI runs on GitHub-hosted runners with Docker for Testcontainers; add dependency/vulnerability scanning and SBOM

## shared-model
- [ ] Convert shared-model to Kotlin Multiplatform (jvm + androidTarget) when the Android apps start; add a real iosArm64 check only if iOS is planned. Revisit `kotlin.time.Clock` opt-in once it is stable in the Kotlin version used
- [ ] `TextNormalizer.compat` is an NFKC subset, not full Unicode NFKC; if non-Latin/Telugu edge cases appear in dedupe, add per-platform normalisation behind expect/actual and re-hash all `_bidx` columns (one migration job) — hash inputs must stay identical on every platform
- [ ] Trade/relation/social-category synonym lists are seeded from common usage; have the NGO field team review them with real Telugu handwriting transliterations
- [ ] Ration-card format check is deliberately lenient; tighten per Telangana card series once the board confirms formats
- [ ] Verify with the board whether `valid_until` is the last valid day (enrolled_on + term − 1 day) and whether the 90-day work-duration rule should hard-fail
- [ ] Derive IFSC from bank + branch (the form has no IFSC); needs a bank-branch directory

## Crypto, audit, logging (milestone 2)
- [ ] `AwsKmsKeyService` is a PLACEHOLDER stub: implement with the AWS KMS SDK (GenerateDataKey/Decrypt with encryption context), move the blind-index key into KMS/Secrets Manager, and define key rotation (re-wrap data keys, rotate blind-index key with dual-write reindexing)
- [x] Per-node key cache: destroyKeys now NOTIFYs `bocw_key_destroyed` and every node's `KeyEvictionListener` evicts at once; a node whose LISTEN connection is down bypasses its cache (V82 work, docs/crypto.md). Remaining: the listener needs a direct Postgres connection (not PgBouncer in transaction mode), and `AwsKmsKeyService` must send the same NOTIFY when implemented
- [ ] Erasure workflow: `destroyKeys` is the primitive; still needed are the DPDP request flow, erasure of S3 objects (photos, scans, audio) and of non-encrypted derivatives, backup expiry so shredded keys do not live on in PITR backups beyond policy
- [ ] Blind indexes of low-entropy values (phone, ration card) are brute-forceable by anyone holding the blind-index key; protect that key like the master key and rate-limit lookup endpoints
- [ ] Audit chain is verified only on demand: schedule `verifyChain()` and anchor the head hash externally (WORM/object-lock); the full walk is O(rows), add incremental verification from a checkpoint for large logs
- [ ] Audit appends take one global advisory lock; revisit with per-partition chains or batched appends if audit write volume grows (the 1M-worker seed is the test)
- [ ] `audit_log` reads of the latest hash scan the partitioned table by id; add a chain-head table if latency shows up in the load test
- [ ] `LogScrubber` is regex based: add a log-shipping-side scrub/verify, review third-party loggers, and extend patterns (Telugu/Hindi digits in free text, PAN, passport, vehicle numbers) after a DPDP review

## Identity (milestone 3)
- [ ] Real SMS provider: replace `MockOtpSender` with a DLT-registered Indian gateway (template IDs, sender ID), send asynchronously via the job queue so response time does not reveal whether a phone is registered, and add delivery receipts/fallback
- [ ] Real OIDC: implement `OidcTokenVerifier` against the IdP JWKS (issuer, audience, nonce, exp), enforce MFA at the IdP, and remove `bocw.identity.dev-admin-login` and the demo admins (dev profile only; never enable in production)
- [ ] JWT key management: load `BOCW_JWT_PRIVATE_KEY_PEM` from a secret manager/KMS, add `kid` rotation with a published JWKS so keys can roll without logging everyone out; ephemeral keys must never reach shared environments
- [ ] Device-bound token check hits the DB on every request: add a short-TTL cache or a revocation broadcast if the load test shows it; also consider Android Key Attestation at enrolment (verify the key is hardware-backed and the app is genuine)
- [ ] Throttling by IP for PIN login and device enrolment is not implemented (PIN has per-worker lockout, enrolment codes burn after 5 guesses); add an edge/WAF rate limit and alert on lockout spikes
- [ ] Lock-out is a denial-of-service vector for a known phone (5 bad PINs lock the worker for minutes); OTP login still works while locked, but review the policy with the NGO
- [ ] OTP/PIN endpoints and `/v1/devices/enroll` need CAPTCHA/attestation or similar bot protection once exposed publicly
- [ ] `POST /v1/workers/{id}/aadhaar/verify` and the real `AadhaarAuthProvider` (Sub-AUA onboarding, licensed partner SDK, consent check, encrypted token + last4 storage) are not built; only the interface and mock exist
- [x] Expired `otp_challenge`, `device_login_challenge`, used `tech_enrollment_code` and expired `refresh_token` rows are purged nightly by `CredentialPurgeJob` (V70); monitor its audit row `credentials.purged`
- [ ] Tokens are bearer tokens in headers: define app-side storage (Android Keystore-wrapped), and consider DPoP/device-signature binding of the refresh token for field techs
- [ ] `MockOtpSender` keeps the last 1000 messages (including OTPs) in memory; it refuses to start under profile `prod`, make sure deployments set that profile
- [ ] fieldops: Play Integrity / key attestation of the device key and server-side mock-location detection are not implemented; `mock_location` is client-reported only (spoofable by a rooted device)
- [ ] fieldops: no cell/Wi-Fi location cross-check; geofence polygons need real surveyed site data. The office writes sites down by name (`/v1/sites`); without an outline the phone's place is stored and not compared
- [ ] fieldops: selfie hash from the architecture check-in event is not part of the signed payload yet
- [ ] fieldops: nonce/`shift_event` rows grow forever (one per event): add partitioning or retention; consider an ops alert when a tech has a flagged event ratio above a threshold
- [ ] fieldops: no admin workflow to review/clear flags or to force-close a shift left open (e.g. phone lost mid-shift); thresholds (5 min, 120 km/h, 100 m buffer) are constants in `ShiftRules`, make them configurable per deployment
- [ ] fieldops: events are compared by device time; a tech with a wrong clock can reorder their own travel history (flagged as clock_skew but not corrected)

## Capture, jobs, S3 (milestone 5)
- [ ] `/internal/**` must be unreachable from the internet: restrict it at the edge/network policy to the ml-worker; rotate `ML_SERVICE_TOKEN` (stored in a secret manager, per-environment) and consider mTLS or a signed short-lived token instead of a static shared secret
- [ ] The MinIO Testcontainers test was skipped in the build sandbox (image not pullable): run it in CI and confirm MinIO/S3 accept the signed `x-amz-checksum-sha256` + `x-amz-meta-sha256` presigned PUT; real S3 with SSE-KMS bucket encryption, bucket policy (private, no public ACL), versioning/object-lock decisions and lifecycle rules still need to be set up
- [x] Uploaded scans/audio, spoken questions and worker TTS clips are encrypted by the api (V82: per-object key wrapped under the worker or bundle key; the ml-worker gets decrypted bytes from `/internal/v1/jobs/{id}/content`, never keys). Crypto-shred now covers object versions, replicas and backups too; they still occupy storage until lifecycle rules purge them
- [ ] Orphaned uploads: files uploaded for bundles that never call `uploads/complete`, and bundles stuck in `awaiting_upload`, need a cleanup/reminder job; rejected (hash/size mismatch) objects are not deleted
- [ ] OCR templates are PLACEHOLDER calibration (see the ml-worker section); `script_hints` come from the template, bounding boxes are not used by the api. Only Form XXVII is wired; other document types are stored and skipped
- [ ] No virus/content scanning of uploaded images and audio; the declared content type and SHA-256 are verified but the bytes are not inspected (the ml-worker decodes with Pillow)
- [ ] Field values from OCR are not validated against `shared-model` rules (Aadhaar checksum, phone, dates) at ingestion; the enrollment milestone should validate when a bundle is turned into a worker/enrollment and surface errors as review items
- [ ] `PUT /v1/bundles/{id}/worker` re-keys inline in one transaction (fine for a bundle of ~50 fields); a bundle with huge numbers of rows, or bulk re-attachment, should move to a background job. The OCR values of `worker.aadhaar_no` are kept as an encrypted field value under the `aadhaar` key: replace with `aadhaar_last4` + encrypted ref on the worker row when enrollment consumes the bundle, and delete the field value
- [ ] Voice facts are only mapped to one field (`origin` -> `worker.origin_village_town`); spouse/children facts are suggestions a human must apply. The mock fact extractor is regex based: real extraction (LLM or rules) needs an evaluation set per language
- [ ] `needs_confirmation` uses one global threshold (0.85): tune per field/type (digits and dates are stricter than free text) with real OCR accuracy data
- [ ] Bundle list has no filtering by date/worker and `status` is filtered after the page is read (page sizes can come back short); add SQL-level status filtering and an admin review queue endpoint (needs_review across the region)
- [ ] The in-process `JobRunner` has no handlers yet (eligibility/notification/analytics register theirs later); backoff has no jitter, queue depth/age/dead-job metrics and alerts are missing, and dead ocr/asr jobs need an operator UI/requeue endpoint
- [ ] Upload completion issues one HEAD per file sequentially (a few files per bundle); batch or parallelise if bundles grow
- [ ] `capture_bundle.signed_payload_enc` keeps the signed envelope for later verification but no tool re-verifies signatures in bulk, and there is no check that the tech was on an open shift at `captured_at` (shift_id is optional and only checked for ownership)
- [ ] Receipt SMS is sent inside the request transaction through the mock sender; send it via the job queue with a real provider and DLT-registered template ids, and get the en/te/hi wording signed off
- [ ] `eligibility_recompute` events coalesce into a still-running job (dedupe key); the milestone 8 consumer must recompute from the current DB state, never from the payload
- [ ] No endpoint to read the Aadhaar reference (`aadhaar_ref_enc`) and no Aadhaar verification/vault integration yet
- [ ] Deleting for good when the worker cannot confirm (no phone, moved away, died), and forms never linked to a worker: blocked until the NGO says who may agree in their place. A legal retention limit may need this too
- [x] Erasure destroys keys first, then commits a retried `object_delete` job with the erasure; bundles never linked to a worker are erased with `POST /v1/admin/bundles/{id}/erase`. Still open: an automatic retention sweep that erases unlinked bundles after N days (policy decision), and alerting on dead `object_delete` jobs (audit `objects.delete_failed`)
- [ ] Consent notice texts and versions have no registry: `notice_version` is free text; add a versioned notice table with translations
- [ ] Duplicate detection only sees the caller's region (RLS); cross-region duplicates surface only as a phone unique violation. Add a privileged, audited cross-region check
- [ ] No periodic job lapses workers/enrollments whose `valid_until` has passed; add a scheduled lapse and renewal-reminder job

## Eligibility (milestone 8)
- PLACEHOLDER scheme amounts (11111), names, waiting periods, age limits, class ranges, claim limits and membership years in `V40__eligibility_module.sql`: every scheme and rule has `needs_verification = true`; an NGO owner must verify each against the current TS BOCW notification, then clear the flags and set `amount_verified` (there is no admin endpoint for schemes yet, only for rules)
- Telugu and Hindi scheme names and the notification SMS texts are machine-written placeholders: translator review, DLT template registration for the SMS provider, language coverage beyond en/te/hi
- `reason` is English only; apps localise through `reason_code` (no translation table exists yet)
- Renewal grace (30 days between registrations keeps the waiting period) and "membership years" counting are assumptions, to be confirmed with the board
- Historical as-of queries use the CURRENT family, registration and claim data with the rules of that date; a full temporal history (who was a nominee on the accident date) needs versioned family data
- `claimed` is derived from `paid` claims only; the claims module (milestone 10) must publish `eligibility_recompute` on claim create/status changes and decide per-claimant rules
- Fan-out after a rule change touches every worker (batch 500); at 30 crore rows it must be narrowed to the workers of the scheme's board/state and partitioned by state, and `eligibility` partitioned as the architecture says
- Nightly job: no metrics/alerting on failure or on a skipped run (lock held for long); the cron is a single daily trigger per instance group
- `eligibility` read path has no cache layer or read replica yet (single indexed lookup; add when monitoring asks)
- No worker push notifications, only SMS; field-tech copy of the "renewal due" alert is not sent yet (only the worker is notified)
- `worker.deceased_on` is stamped by a trigger when the status changes; there is no API to correct it and no proof-of-death workflow
- Sync: `xmin` horizon means one long or idle-in-transaction session delays the feed for all techs; set `idle_in_transaction_session_timeout`/`statement_timeout` and alert on `pg_snapshot_xmin` age; load-test `change_log` compaction (`NOT EXISTS`) at 100 M rows and partition/retain `change_log` (no pruning job yet; clients older than the retention need a fresh snapshot)
- Sync: snapshot for a new device walks the whole region log; add a keyset snapshot over the entity tables for large regions, and per-device cursors/last-synced reporting ("3 techs have not synced since Monday")
- Sync: tech payload field list (PII minimisation) needs the NGO/DPDP review; no payload size/bandwidth tuning, no gzip/delta fields, no media (photos, scans) in sync
- Sync: push only patches existing records; creates (worker/dependant/nominee/enrollment with client-generated UUIDv7) are not accepted offline yet, and deletes are not pushable
- Conflicts: no automatic field-level merge and no SLA/escalation or notification to admins for open items; resolved items keep the encrypted patch (retention policy needed); erased workers' conflicts cannot be applied (`patch_unavailable`)
- Conflicts: `sync_op` and `conflict_review` have no retention/cleanup job
- Claims: board interfaces are manual (status is typed in by coordinators); no document checklist per scheme, no proof-of-death workflow, no payment reconciliation; amounts are free (not checked against the scheme amount, which is PLACEHOLDER)
- Claims: stale threshold and the open-claim definition need NGO confirmation; no notifications to workers on status change (only the eligibility recompute)

## Analytics and AI query (milestone 11)
- [ ] Run `ask` over a dedicated login role/pool (`bocw_analytics_ro` with LOGIN and its own secret) instead of `SET LOCAL ROLE`: today the SQL guard is what stops `RESET ROLE`; a real login makes the role switch irreversible. Prefer a read replica.
- [ ] Differencing protection: per-user query budgets, complementary suppression or noise (differential privacy) for repeated and subtractable queries; alerting on admins who probe small groups (the audit rows already carry the SQL).
- [ ] Privacy review of the quasi-identifier combinations (district x month x trade x category) and of the k = 10 threshold with the DPDP counsel; decide whether groups of exactly 10-20 need more suppression.
- [ ] Status history for enrollments (submitted_at, approved_at): claims_funnel step durations are approximate until then.
- [ ] Rollup scale: social_category_counts decrypts every worker row once per night (one transaction); for millions of workers batch by region, parallelise and keep the transaction short. tech_daily_metrics recomputes 3 days: add an explicit backfill job parameter and monitoring of rollup duration/failures.
- [ ] Rate limiting and per-role concurrency limits on `/v1/admin/ask` (5 s x many callers can exhaust the pool); statement/memory limits on the role (`work_mem`, `temp_file_limit`).
- [ ] Catalog and view documentation review by the NGO (semantic layer is product work); add synonyms/examples per view for the LLM.
- [ ] Drop `SELECT` for bocw_app on analytics views if exports move to a separate role; schedule archival of `audit_log` `ai_query` rows (SQL text) per retention policy.
- [ ] SQL guard hardening: fuzz the lexer/parser pair (differential test against Postgres' own parser), pin JSqlParser upgrades behind the attack corpus tests.
- [ ] LLM prompt injection: the endpoint trusts the SQL, not the model; the NL-to-SQL service (not built) must treat catalog text and results as data.

## Production readiness checklist (milestone 12)

Consolidated list of everything that stands between this build and a real deployment. Section-specific items above remain the detail.

- [ ] Real KMS: replace `LocalKeyService` (master key from env) with a cloud/HSM KMS wrapping per-worker data keys; the `KeyService` seam and wrap AAD are ready.
- [ ] Real OTP/SMS: integrate an India DLT-registered SMS gateway; the dev OTP is fixed and logged only in the dev profile.
- [ ] Sub-AUA onboarding: UIDAI Sub-AUA/KUA registration before any real Aadhaar eKYC or authentication; seeded Aadhaar values are synthetic (prefix 9999).
- [ ] Real form OCR templates: calibrate `ts_form_xxvii.yaml` zones against real scans; the mock engine is what compose and smoke.sh use.
- [ ] Verified scheme amounts and rules: all `scheme`/`scheme_rule` amounts and ages are placeholders until confirmed with the Board.
- [ ] Security audit and penetration test (API, RLS, crypto design, signed-bundle protocol, presigned URLs).
- [ ] DPDP Act review: consent notices, purpose limitation, children's data (dependants), cross-border rules, breach process, DPO.
- [ ] Backups and PITR: managed Postgres with WAL archiving and restore drills; S3 versioning and lifecycle.
- [ ] Monitoring and alerting: metrics, dashboards, on-call alerts (audit-chain verify failures, job backlog, sync lag, error rate); load-test SLOs.
- [ ] Certificate pinning and Play Integrity / device attestation in the Android apps; the server currently trusts device ECDSA keys only.
- [ ] Aadhaar vault: tokenise Aadhaar in a separate vault (only the last four digits and a reference outside it) as UIDAI requires; today it is envelope-encrypted with a blind index in the main database.
- [ ] Edge rate limiting and WAF (login, OTP, presign, sync); application rate limits are minimal.
- [ ] Secrets management: JWT private key, master keys, DB and S3 credentials from a secret store, not env defaults; compose defaults are dev-only.
- [ ] Data retention jobs: purge/anonymise per DPDP and board rules (captures, voice notes, audit payloads, change_log tombstones).
- [ ] Translation quality: human review of Telugu/Hindi/Urdu strings and the transliterated demo names; machine translation is a mock.
- [ ] Key rotation: master-key and per-worker key re-wrap job, JWT key rotation with `kid` overlap, blind-index key rotation (needs re-index).
- [ ] DR region: second-region replica, runbook, RPO/RTO targets; keep data in India regions only.
- [ ] Multi-board support: other states and boards (rules, forms, regions, tenant isolation) are out of scope; the pilot is one board.
- [ ] PgBouncer / connection management: transaction-local `app.*` RLS settings are compatible with transaction pooling; verify under load and size pools.
- [ ] Partition maintenance: automate creation and archival of time-partitioned tables (shift_event, audit, change_log) and monitor default partitions.
- [ ] Audit chain is still a single serialized writer (group commit raised throughput, not removed the lock); consider per-partition chains with periodic anchoring and partition-wise verify.
- [ ] Sync `xmin` hold-back: long-running transactions delay change visibility to pollers; add a lag alert and a transaction-age limit.
- [ ] JWT verify cache means access tokens cannot be revoked before expiry (up to 5 minutes of cache plus token TTL); add a revocation list if immediate logout is required.
- [ ] Docker compose: `docker compose config` validates, but image builds and the MinIO images could not be pulled/built in the sandbox (proxy TLS); run `docker compose up --build` and smoke.sh against it before release.
- [ ] k6 scripts in `loadtest/k6` were never executed here; run them, and run a fixed-arrival-rate test on production-like hardware.
- [ ] 1,000,000-worker scale: seed run and load test at that size not performed (extrapolated about 11 to 12 minutes to seed); validate sync snapshot paging, RLS plans and VACUUM behaviour at scale.
- [ ] `me/schemes` and sync read scaling: read replica and/or short-TTL cache; snapshot pages are the slowest endpoint (p95 about 380 ms on 4 shared cores).
- [ ] The seed tool ships in the production jar (`org.bocw.platform.seed`, run only via JavaExec); remove it from the deployable or guard it, and never run it against a real database (`--reset` truncates).
- [ ] Seeded bundles have placeholder signatures and no S3 objects; the demo-credentials file contains device private keys: generate only in dev.

## Security review fixes
- [ ] Prod secrets: set `BOCW_MASTER_KEY`, `BOCW_BLIND_INDEX_KEY`, `DB_APP_PASSWORD`, `DB_OWNER_PASSWORD`, `S3_ACCESS_KEY`, `S3_SECRET_KEY` from a secret manager (startup now refuses the dev values under profile `prod`); move to KMS (`CRYPTO_PROVIDER=aws-kms`) so the master key never sits in env
- [ ] Client IP: set `TRUSTED_PROXIES` (regex) to the edge/LB addresses only; the edge MUST overwrite `X-Forwarded-For`, and the app must be unreachable except through the edge, otherwise OTP per-IP limits and `audit_log.ip` can be spoofed
- [ ] Worker PIN: no per-IP/edge rate limit yet (the per-account lock is now atomic, with a hard cap of 30 cumulative failures that needs an OTP-verified PIN reset)
- [ ] Analytics ask: the guard blocks count/measure columns inside CASE, unsafe division and computed functions, and data errors are opaque, but timing and result-shape side channels on small groups are not analysed
- [ ] Voice transcripts: digit runs are masked for callers without `view_social_category` and `view_aadhaar_ref`, but free-text social category mentions are not detected; decide in the DPDP review whether transcripts should be withheld from techs
- [ ] Read audit rows for claims, consents and enrollments carry counts only; there is no per-field PII level on those reads

## Field team and emulation (APPS_PLAN §6.1–6.2)
- [ ] Invite SMS go through `MockOtpSender` only: needs the real DLT-registered gateway with separate approved templates for the link SMS and the code SMS, sender ID naming `ankita.support`, and delivery receipts feeding `tech_invite.delivery_status`
- [ ] `ankita.support/join` and `/.well-known/assetlinks.json` (Android App Links) do not exist yet; until they do the link SMS opens a browser page that must say how to get the app
- [ ] A link SMS can be sent and the code SMS then fail (retry resends both); acceptable for now, track per-message delivery if the gateway allows it
- [ ] Optional second factor at enrolment (OTP to the tech's phone via `phone_bidx`) is not built; an intercepted code + public employee code is enough to enrol until the code is used
- [ ] `POST /v1/admin/techs` answers 409 `duplicate_phone` even when the clashing tech is in another region (an existence oracle for staff numbers to coordinators); acceptable for staff, review with the NGO
- [ ] Tech region changes take effect for the tech at their next token refresh (up to the 15 min access-token lifetime)
- [ ] Emulation shows the tech's full PII level to the admin (justified by reason + audit); decide in the DPDP review whether emulation should mask PII instead
- [ ] Emulation sessions are checked against the database on every request (one indexed query); add a short-lived cache with LISTEN/NOTIFY invalidation if it shows in the load test
- [ ] No alerting on emulation use (e.g. many sessions by one admin, or `emulation.denied_write` spikes); wire to monitoring
- [ ] `analytics.tech_daily_metrics` hides a tech's history from admins of regions the tech has left (field_tech RLS); store the region per metrics row in the view instead if supervisors need it
- [ ] The purge job deletes rows without archiving; confirm the retention period (24 h after expiry) with the NGO's DPDP policy

## Android apps (apps/)

- [ ] Telugu and Hindi strings in `apps/worker` and `apps/core-android` are machine placeholders; native-speaker review before any public track (Play listing text too)
- [ ] `apps/worker/src/main/res/values/config.xml` has PLACEHOLDER NGO helpline and grievance contacts; the consent `NOTICE_VERSION` in the app must match the reviewed notice
- [ ] Encrypted-file storage holds the whole region mirror in memory; move to Room + SQLCipher (or paged files) before regions exceed a few thousand workers
- [ ] No certificate pinning for `api.ankita.support`; decide after the hosting/CDN choice (pin the intermediate, with a backup pin)
- [ ] `https://ankita.support/.well-known/assetlinks.json` with the field app's Play app-signing SHA-256, else invite links open the browser instead of the app
- [ ] OIDC issuer/client id for the field app are build properties with empty defaults; register the client at the NGO IdP and pass `-PoidcIssuer/-PoidcClientId` in the release workflow
- [ ] Field enrolment is typed: no scanner/OCR yet (fields-only bundles), no voice notes, no upload of files to the returned URLs. A typed form becomes a worker's record on arrival (`FormIntake`)
- [ ] Apps call proposed endpoints (`/v1/me/profile`, `/v1/me/tech-summary`, `/v1/admin/dashboard/{card}`, `/v1/me/schemes/{code}/listen`, ...) that must be deployed and added to docs/openapi.yaml; until then the apps fall back or show "not available yet"
- [ ] Signing out in the field app drops queued offline edits that were not yet pushed; warn and offer "sync first" before sign-out
- [ ] Crash handler is a local stub (last crash kept on the device, nothing sent); choose a privacy-reviewed crash reporter or keep none
- [ ] Android lint has never run locally (no SDK in the build sandbox); first CI run may need small lint fixes or a baseline
- [ ] Play Console setup (organisation account, both apps, first manual upload, service account, data safety, content rating, listing assets in en/te/hi, privacy policy at https://ankita.support/privacy) per docs/PLAY_RELEASE.md; production waits for backend deployment and the DPDP review

## Admin overrides, offline creates, OIDC, dashboards (APPS_PLAN §6.3–6.4)
- [ ] Choose and configure the NGO's OIDC provider (issuer, JWKS URL, client ids for the console and the Field app, PKCE, nonce); register admins' IdP subjects or verified emails; test key rotation against the real IdP
- [ ] Override reasons are redacted in `record_override` on erasure, but the same reason text is also in `audit_log.reason`, which is hash-chained and not redacted; train staff to write reasons without personal data, or add a reason vocabulary / free-text scrubber
- [ ] Dashboard `reason` is a query parameter (may end up in proxy access logs); move it to a header or drop it if staff put personal data in it
- [ ] `/v1/me/tech-summary` runs ~10 counting queries per call; add indexes on (created_by, created_at) for worker/enrollment or cache per tech if the app polls it
- [ ] Offline worker creates are accepted without consents (consents can follow in the same batch, as in REST); decide whether a pushed worker without enrollment consent should be flagged for follow-up
- [ ] Site geofences are sent in full in the sync pull; simplify polygons (ST_SimplifyPreserveTopology) if large sites make the payload heavy
- [ ] Grant `override_worker` to district coordinators only through a reviewed admin_user change (no UI yet); review the override history regularly

## Voice (APPS_PLAN §6.5)
- [ ] `BhashiniTtsEngine` is a SKELETON: verify the TTS request/response shape (audio field, sampling rate, gender/voice ids), get `BHASHINI_TTS_SERVICE_ID` per language, and confirm quotas; keep a self-hosted India-hosted fallback (AI4Bharat Indic TTS) behind the same `TtsEngine` Protocol
- [ ] te/hi phrases are machine placeholders (`needs_review = true`); have native speakers review every phrase and the scheme names, then set `source = 'human'` (bumps the version and re-renders); add ur/bho/or if the pilot needs them
- [ ] te/hi dates are spoken as dd-MM-yyyy digits; decide native month names / spoken number formats with the NGO
- [ ] S3 lifecycle rules: expire `vq/` objects after 1 day (backstop for audio whose job never ran), and review `tts/w/`; the bucket must stay private (presigned GET only) with long max-age only on `tts/public/` (immutable, content-addressed names) behind an optional CDN
- [x] Worker-scoped clip objects and question audio are encrypted under the worker's key (V82); question audio also loses its object key when transcribed
- [ ] The presigned PUT for tts output is not bound to length/digest; with MinIO/S3 not returning a checksum the api can only check the size. Consider a second step where the api fetches and hashes the object, or a per-job upload size cap via a POST policy
- [ ] No clean-up of unused public clips (old phrase versions, old engine labels, one-off dated clips); add a job deleting clips with `last_used_at` older than N days and their objects
- [ ] Phrase deletions are not visible in `/v1/voice/phrases?since=` (soft-deleted rows are filtered out); add tombstones if phrases are ever removed
- [ ] There is no admin API for the phrase catalog (edits are migrations); add review tooling for the NGO's translators
- [ ] Voice query transcripts are kept until erasure; set a retention period (e.g. 90 days) and a purge job
- [ ] Intent matching is a keyword table; measure it on real (anonymised, consented) questions and replace it with a classifier if needed; add admin voice input (`asr_query` with admin scope) for `/v1/admin/ask` later
- [ ] Rate limits are counted in Postgres per request; add alerts on tts / asr_query job depth and on `voice_rate_limited` rates; Bhashini cost monitoring
- [ ] The endpoint guard stays lexical for TTS too: pin ml-worker egress at the network layer

## Ontology and semantic graph (APPS_PLAN §6.6)
- [ ] te/hi labels and synonyms in `docs/ontology/bocw.ttl` are PLACEHOLDER translations: native-speaker review (with the voice phrases), then bump the version IRI
- [ ] Replace the example namespace `https://ontology.bocw.example/bocw#` with an NGO-owned, dereferenceable IRI; publish the TTL (and an HTML rendering) for partners
- [ ] SHACL shapes mirroring the shared-model validation rules (optional in the plan): add them and validate graph exports in CI
- [ ] DPDP review of the privacy classes (e.g. gender, trade, origin district as `pseudonymous`; disability as `pii`) and of the graph allow-list
- [ ] The graph is rebuilt per worker with ~15 statements per change: batch the projection (one SQL per entity type) before the 1M-worker load; add an alert on projection lag (`graph.projection_cursor` vs the newest `change_log` row)
- [ ] Changes that are not in `change_log` reach the graph only with the worker's next change: eligibility recomputes (eligibility edges), capture bundles linked later, scheme / site / tech / device / shift edits. Add change_log triggers (with sync ignoring the new entities) or a nightly full rebuild
- [ ] Reference nodes (sites, devices, techs, shifts) are never deleted; a periodic sweep should drop those no edge points at and refresh renamed/retired ones
- [ ] The neighbourhood walk can fan out from hub nodes (a region or scheme at depth 2); add per-kind expansion limits and rate limits per admin
- [ ] Erasure deletes graph rows inside the erase transaction, but backups / replicas still hold them until rotated (same as the other tables)
- [ ] The NL->SQL generator that grounds on `concepts[]` is still unbuilt; when it is, test it against synonym-heavy questions in te/hi and keep treating catalog text as data
- [ ] Explanations evaluate the engine live per request (a few queries + decryption of dates of birth); cache per worker/version if the app polls it

## Object encryption, queued deletion, key cache eviction (review rep5 §7 #1-#3)

- [ ] S3 lifecycle rules for the new layout: expire `incoming/` (plaintext staging uploads) after 1 day including noncurrent versions; with bucket versioning on, also expire noncurrent versions of `bundles/`, `vq/` and `tts/w/` (they are ciphertext whose keys may be shredded, but they still cost storage)
- [ ] Objects uploaded before V82 (rows without `content_dek_enc`) are refused by the content endpoint: run a one-off job that seals them (read, encrypt, write a sealed key, store the wrapped key, delete the plaintext and its versions) before go-live, or confirm there are none
- [ ] Sealing reads the whole object into memory (scans <= 15 MB, audio <= 25 MB, AES-GCM single shot); move to chunked/streaming AEAD (e.g. 64 KiB segments with per-segment nonces) if limits grow or memory pressure shows in the load test
- [ ] A crash between sealing and the row commit leaves an orphaned sealed object (`<base>~<seal id>`, unreadable: its object key was never stored); add a sweep that deletes sealed objects no row references, together with the orphaned-upload cleanup
- [ ] The ml-worker now downloads scans/audio through the api (`/internal/v1/jobs/{id}/content`): size the api nodes and the internal network for that traffic, keep `/internal/` unreachable from the internet at the edge, and consider mTLS or a per-worker token instead of the single shared service token
- [ ] The worker photo (`worker.photo_object_key`) has no upload flow yet; when one is added it must go through `EncryptedObjects` (staging key, sealed object, `content_dek_enc` under the worker key) like scans
- [ ] Public TTS clips stay plaintext by design (catalog phrases, non-PII params): keep the `tts_clip_public_plain_ck` invariant and review any new phrase parameter type for PII
- [ ] `POST /v1/auth/admin/oidc/start` is unauthenticated and inserts a row: add a per-IP rate limit at the edge (the api only caps pending nonces at 10 000 globally, which a flood could exhaust for real admins)
- [ ] Confirm the NGO's IdP puts a `jti` in id_tokens (Keycloak and Entra do); without it the replay register keys on the whole token, which still works but cannot correlate with IdP logs
- [ ] Signed bundles queued offline live in `pending-bundles.json` until sent; sign-out (`wipeLocalData`) drops them like queued edits: warn the tech before signing out with pending bundles, and surface bundles the server refused for good (kept, skipped) in a "needs attention" list
- [ ] Keep the S3 lifecycle rule on `incoming/` as a second line of defence behind `VoiceStagingSweep` and the bundle staging cleanup; alert when the sweep logs failures or when `object_delete` jobs die
- [ ] Set repository variables `OIDC_ISSUER` and `OIDC_CLIENT_ID` before the first field-app release (the workflow refuses to build without the issuer)
