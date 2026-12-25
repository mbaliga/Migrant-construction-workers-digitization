# API overview for the app teams

The contract is [`openapi.yaml`](openapi.yaml) (also served live at `/docs` and `/v3/api-docs`); this page is the map of it: who calls what,
how to log in, what errors look like, and how offline sync and request signing work. Regenerate the spec with `./gradlew :api:exportOpenApi`
(a test fails when the committed file is out of date).

Conventions: JSON, `snake_case`, ISO-8601 dates and instants (UTC), ids are UUIDv7 (the client generates ids for things it creates offline:
bundles, push operations). Every response carries `X-Request-Id`; quote it in bug reports. TLS is terminated at the edge, the API assumes HTTPS.
Scheme names/amounts shown in the apps are PLACEHOLDERS until the NGO verifies them: `amount_is_placeholder` and `needs_verification` say so.

## Error model (all personas)

Every error is `application/problem+json` (schema `Problem`):

```json
{ "type": "https://bocw.example/problems/validation_failed", "title": "Unprocessable Entity", "status": 422,
  "detail": "Request validation failed", "code": "validation_failed", "request_id": "6f1c...",
  "errors": [ { "field": "worker.phone", "code": "phone.format" } ] }
```

`code` is the stable machine-readable part (switch on it, translate it in the app); `detail` is English for developers. `errors[]` (422) lists
field + code and never echoes submitted values. 401 = no/expired/invalid token (refresh or log in again), 403 = role/permission/region, 404 also
covers rows hidden by region, 409 = state or version conflict (`version_conflict` carries `current_version` and `conflict_id`), 422 = validation,
429 = throttled (`Retry-After`). Frequent codes: `validation_failed`, `malformed_json`, `version_conflict`, `invalid_credentials`, `invalid_signature`,
`replay_detected`, `shift_already_open`, `no_open_shift`, `device_revoked`, `device_not_owned`, `payload_hash_invalid`, `payload_hash_mismatch`,
`consent_required`, `otp_rate_limited`, `emulation_read_only`, `duplicate_phone`, `tech_not_invitable`, `internal_error`. Full per-endpoint lists are
in each operation's description.

## Authentication flows

Step by step for each client, with the signing details for iPhone and the web: [`SIGN_IN.md`](SIGN_IN.md).

All tokens are ES256 JWTs (`Authorization: Bearer ...`, 15 min by default) with claims `sub`, `role`, `region_ids`, `perms`, `device_id`; refresh with
`POST /v1/auth/refresh` (rotating refresh token), end a session with `POST /v1/auth/logout`, inspect with `GET /v1/auth/me`.

| Persona | Flow |
|---|---|
| Worker | `POST /v1/auth/worker/otp/request {phone}` -> SMS code -> `POST /v1/auth/worker/otp/verify {phone, code}` -> tokens. Optional 4-digit PIN fallback: `POST /v1/auth/worker/pin/set` (authenticated), then `POST /v1/auth/worker/pin/login {phone, pin}`; forgotten PIN: OTP with `purpose=pin_reset` then `POST /v1/auth/worker/pin/reset`. Five wrong PINs lock the PIN for a while. |
| Field tech | One-time: an admin creates the tech (`POST /v1/admin/techs`, status `invited`) and invites them (`POST /v1/admin/techs/{id}/invite {channel: sms \| in_person}`): by SMS the tech gets the deep link `https://ankita.support/join?e=<employee_code>` and the one-time code as two separate messages; in person the admin reads the code from the response (the older `POST /v1/admin/techs/{id}/enrollment-code` still works). The app generates an ECDSA P-256 key in Android Keystore and calls `POST /v1/devices/enroll {code, public_key, ...}`. Every login: `POST /v1/auth/tech/challenge {employee_code}` -> sign `bocw-tech-login/v1\n{challenge_id}\n{nonce}\n{device_id}\n{employee_code}` with the device key -> `POST /v1/auth/tech/login`. The JWT carries `device_id`. A revoked device gets `403 device_revoked`. The first enrolment turns an `invited` tech `active`. |
| Admin | Production: external OIDC provider (Authorization Code + PKCE in the app), `POST /v1/auth/admin/oidc/start` first returns a server-issued `nonce` (goes into the authorization request) and a `login_binding` (stays on the phone); `POST /v1/auth/admin/oidc {id_token, nonce, login_binding}` exchanges the token for our JWT. The server checks the signature against the IdP's JWKS (cached, refreshed on an unknown `kid`), `iss`, `aud`/`azp`, `exp`/`nbf`/`iat` and the `nonce`, then consumes the stored nonce (single use, 10 minutes, bound to the `login_binding`; only hashes are stored) and records the token (`iss`+`jti`, else its hash) until it expires, so a stolen id_token cannot be replayed; it links an admin by IdP subject, or by email only when `email_verified` is true. Role, regions and perms always come from `admin_user`, never from IdP claims. Configure `bocw.identity.oidc.issuer`, `jwks-uri`, `audiences`; without an issuer the endpoint answers `501 oidc_not_configured`. Dev profile only: `POST /v1/auth/admin/login {username, password}`. |

Roles: `super_admin` (all regions), `state_admin`, `district_coordinator` (their `region_ids`), `field_tech` (their region), `worker` (own record).
Permissions in `perms`: `view_pii`, `view_social_category` (super/state admin, and the worker for their own record), `view_aadhaar_ref`, `manage_techs`,
`manage_devices`, `view_audit`, `run_analytics`, `export_data`, `emulate_tech` (super/state admin, district coordinator), `override_worker` (super/state admin;
a district coordinator only when granted in `admin_user.perms`). Region scoping is enforced in
the database (row-level security, including the field team tables `field_tech`, `device`, `admin_user`, `tech_enrollment_code`, `tech_invite`,
`emulation_session`), not only in controllers.

**After login: `GET /v1/me/profile`.** Every app calls it to pick its rooms: `ui_mode` (`admin` | `field_tech` | `worker`), `display_name`
(admin display name or the tech's employee code; never set for workers), `regions` (id, district, state), `all_regions`, `perms` and `capabilities`.
Switch features on `capabilities`, never on the raw role: `emulate_tech`, `invite_tech`, `manage_techs`, `manage_devices`, `override_worker`,
`review_conflicts`, `view_dashboard`, `view_workers`, `manage_claims`, `run_analytics`, `ask_data`, `export_data`, `view_pii`, `view_social_category`,
`view_aadhaar_ref`, `view_audit`, `capture`, `check_in`, `enroll_worker`, `sync`, `my_schemes`, `my_claims`, `my_record`, and `read_only` under
emulation. During emulation `emulation` holds `{session_id, tech_employee_code, expires_at, admin_role}` for the banner. Null fields are left out of
responses (here and everywhere), so treat a missing field as null.

**View as tech (emulation).** `POST /v1/admin/emulation {tech_id, reason}` returns a read-only access token for a tech in the admin's regions:
`sub` = tech, `role` = field_tech, `act` = `{sub, role}` of the admin, `emu_sid`, `scope: read`, no `device_id`, `region_ids` = tech regions ∩
admin regions, at most 10 minutes and **no refresh token**. It may only GET/HEAD `/v1/auth/me`, `/v1/me/**`, `/v1/sync`, `/v1/shifts/current`,
`/v1/bundles*`, `/v1/workers*` (not social category / Aadhaar), `/v1/claims*`; anything else is `403 emulation_read_only`. Every response carries
`X-Emulation-Session: <id>` (show a banner and a countdown from `session.expires_at`). `POST /v1/admin/emulation/{id}/end` (admin token) kills it
at once; starting a new session ends the admin's previous one. Audit rows of the session name the admin, with `as_tech` and `emulation_session`.

## Worker app

| Endpoint | Purpose |
|---|---|
| `GET /v1/me/schemes` | Home screen: every scheme with `state_chip` (`active`, `unlocks_on`, `claim_in_progress`, `renewal_due`, `not_eligible`, `claimed`), `unlocks_on`, plain-English `reason` + stable `reason_code` to localise, nominee names for death benefits. Send `Accept-Language` (te/hi/en) and `If-None-Match` (ETag, 304 when unchanged). Precomputed; one indexed lookup. |
| `GET /v1/workers/{id}` (own id) | Own record (the worker sees their social category and Aadhaar last 4 only). |
| `GET /v1/workers/{id}/social-category` | Own social category (audited). |
| `GET /v1/claims`, `GET /v1/claims/{id}` | Own claims and their status. |
| `POST /v1/workers/{id}/consents`, `.../consents/{consentId}/withdraw` | Consent management (enrollment, benefit_tracking, research, voice_assist). Withdrawing the last `voice_assist` consent deletes what it allowed in the same transaction: the worker's clips, spoken questions and their transcripts (stored audio queued for deletion); a question in flight is not transcribed. |
| `GET /v1/me/schemes/{code}/explanation?lang=` | "Why?" for one scheme: the eligibility engine's checks of the deciding rule, in order, as `steps[{step, concept_iri, reason_code, value_class}]` (`value_class`: met, not_met, pending, future, unknown, not_applicable; the last `outcome` step carries the state) with `step_label` / `reason_label` / `concept_label` in `lang` or Accept-Language (en, te, hi) from the ontology's SKOS labels. No values, no personal data. Engine reason codes are also voice phrases `reason.<code>`. |
| `GET /v1/me/schemes/{code}/listen?lang=` | "Listen" for one scheme: a playlist of segments (scheme name, state, unlock date, reason, renewal date, amount) built from the same eligibility rows as `/v1/me/schemes`. Each segment has `text` (speak it with on-device TTS first) and a public `clip` (presigned WAV URL when ready, or `queued`). ETag + `If-None-Match` (304). Parameters are non-PII (dates, amounts, codes), so the clips are shared between workers. |
| `GET /v1/voice/phrases?lang=&since=` | Phrase manifest for offline prefetch: catalog texts (te/hi flagged `needs_review` = machine placeholder) and, for fixed phrases, the pre-rendered clip with a stable `cache_key_hex` to key the phone's cache on. Page with `since` = previous `cursor` while `more`. Any signed-in role. |
| `POST /v1/voice/tts`, `GET /v1/voice/tts/{id}`, `GET /v1/voice/tts/{id}/audio` | A clip for `phrase_id` + `params` (types date, number, amount_inr, scheme_code, reason_code, state_chip) or, for the worker's own words, `text` (needs `voice_assist` consent; private, `Cache-Control: no-store`, erased with the worker). Worker clips are stored encrypted under the worker's key: their `url` is the api path `/v1/voice/tts/{id}/audio`, which answers the decrypted WAV to that worker only (410 `clip_unavailable` once gone). 200 when ready, 202 + `Retry-After` while the ml-worker renders it. Cache misses are limited per day (429 `voice_rate_limited`). |
| `POST /v1/voice/queries`, `POST /v1/voice/queries/{id}/complete`, `GET /v1/voice/queries/{id}` | Spoken question (needs `voice_assist`; 20 per day, 429 `voice_rate_limited`): declare size + SHA-256, PUT to the presigned URL with exactly `upload.headers`, complete (409 `upload_missing`, 422 `upload_mismatch`; the recording is then encrypted under the worker's key), then poll: `transcript`, `intent` (`my_schemes`, `claim_status`, `renewal`, `call_ngo`, `unknown`), `action` (`open_my_schemes`, `open_claims`, `open_renewal`, `call_ngo`, `none`) and a spoken `answer` segment. The audio is deleted once transcribed. `voice_assist` is checked again at complete (403, the upload is deleted) and when the ml-worker claims the job (not transcribed, audio deleted). Plaintext staging uploads never completed are deleted by an hourly sweep once the upload window has closed. |
| `/v1/auth/worker/*`, `/v1/auth/refresh`, `/v1/auth/logout` | Login (see above). |

## Field tech app

| Endpoint | Purpose |
|---|---|
| `POST /v1/devices/enroll`, `POST /v1/auth/tech/challenge`, `POST /v1/auth/tech/login` | Device enrolment and signed login. |
| `POST /v1/shifts/check-in`, `POST /v1/shifts/check-out`, `GET /v1/shifts/current` | Device-signed shift events with geofence and integrity flags (`clock_skew`, `impossible_travel`, `mock_location`, `out_of_geofence`; flagged events are accepted). Retrying the identical signed event is safe (200). |
| `POST /v1/bundles` | Create a capture bundle (scans, voice notes, typed fields, GPS), signed by the device key and **idempotent on the client's UUIDv7 `id`** (201 first time, 200 on repeat). Returns presigned upload URLs (to a staging key `incoming/...`). |
| `POST /v1/bundles/{id}/uploads/complete` | After the PUTs: server verifies size, type and SHA-256, **encrypts each file** (per-object key wrapped by the worker's or bundle's key, docs/crypto.md "Objects"), deletes the plaintext staging copy and queues OCR/ASR. A file can report `retry` when a worker was attached meanwhile. |
| `GET /v1/bundles/{id}`, `GET /v1/bundles` | Processing status, extracted fields with confidence (decrypted for the allowed roles), voice suggestions. |
| `PATCH /v1/bundles/{id}/fields`, `PUT /v1/bundles/{id}/worker` | Confirm or correct fields, attach the worker once known. |
| `POST /v1/bundles/{id}/record` | **The form becomes a worker who can sign in**: person, family, consents and enrolment in one transaction. A form typed in full does this by itself on arrival. One that cannot (`record_problem`: the mobile is taken, somebody with this name is on the NGO's list (`maybe_listed`, with the people as `listed`; answer with `worker_id` or `not_listed`), no consent, a wrong value) waits in `GET /v1/bundles?open=true` for the tech or the office, who correct it or name the `worker_id` it belongs to. |
| `POST /v1/workers`, `POST /v1/workers/from-form` | Create a worker, or a worker + dependants + nominee + enrollment draft from a Form XXVII payload (validation warnings, such as nominee-not-spouse, come back as warnings, not errors). |
| `GET/PATCH/DELETE /v1/workers/{id}`, `.../dependants`, `.../nominees`, `.../enrollments`, `.../consents` | Worker CRUD (writes carry `version`; stale = 409). Nominee replace-all `PUT .../nominees` requires shares summing to exactly 100. |
| `POST /v1/enrollments/{id}/receipt` | Sends the worker the acknowledgement SMS (application/acknowledgement number, date). |
| `GET /v1/workers/{id}/schemes` | A worker's schemes (staff view). |
| `GET /v1/workers/{id}/schemes/{code}/explanation` | The same explanation for a worker in the caller's region (404 otherwise); checks about sensitive data (pii/restricted ontology properties, e.g. a dependant's disability) come back as `withheld`. Audited. |
| `POST /v1/claims`, `PATCH /v1/claims/{id}/status`, `DELETE /v1/claims/{id}?reason=` (only started), `POST /v1/claims/{id}/followups` | Claims and follow-ups. |
| `GET /v1/claims?open=true` | Claims that wait for staff, longest wait first. |
| `GET /v1/workers/{id}/case`, `PUT .../case/person`, `POST/DELETE .../case/family`, `PUT .../case/nominee`, `PUT .../case/phone`, `PUT/DELETE .../case/death` | Person, family, nominee, a new mobile or none (their sign-ins end; 409 `duplicate_phone` until `shared` is said), a death, benefits and claims of one worker (staff who work on claims). |
| `GET /v1/sync`, `POST /v1/sync/push` | Offline sync, see below. |
| `GET /v1/me/regions` | Admins: the regions they may pick (assign a tech, place a new worker) with district and state names; every region for a super admin. |
| `GET /v1/me/tech-summary` | The tech's own week (Monday to today, India time): shifts, hours on site, on shift now, workers registered, enrollments (week, total), correction rate of captured fields, flagged check-ins, renewals due in 30 days in their region, open conflicts. Counts only; audited. |
| `GET /v1/workers?site=&enrolled_by=&renewal_due_before=&sort=renewal_due_on&cursor=` | Worker list for the field: filter by current site, by who registered or enrolled them, by renewal date; `sort=renewal_due_on` (soonest first, only workers with an approved enrollment) or `created_at` (newest first). Follow `next_cursor` (opaque keyset cursor; `offset` still works but can skip rows while data changes). Items carry `current_site_id`, `record_source`, `renewal_due_on`. |

### Offline sync protocol

1. First sync: `GET /v1/sync` (no `since`), follow `next_cursor` while `has_more` (pages of up to 200, max 500). Pages together are a snapshot (`initial: true`).
   Store the last `next_cursor`.
2. Later syncs: `GET /v1/sync?since=<stored cursor>`. Treat the cursor as opaque. Each change is the **current** state of an entity
   (`op: upsert`, with `version`) or a tombstone (`op: delete`). An entity changed many times arrives once. Reference data (schemes, scheme rules, sites) comes in the same feed.
3. Offline edits: queue them locally with the `version` you read. Flush with `POST /v1/sync/push {operations:[{op_id (UUIDv7), entity, entity_id, base_version, patch}]}` (<= 200).
   Per-operation outcomes: `applied` (new version), `conflict` (stale version: nothing written, a review item is created, server state wins until an admin resolves it),
   `rejected` (validation/permission, with codes), `duplicate` (same `op_id` seen before; the original result is repeated). Retrying a push is always safe.
   **Offline creates** use `{op_id, op: "create", entity, entity_id, worker_id, data}` for `worker`, `dependant`, `nominee`, `enrollment` and `consent`:
   `entity_id` is a UUIDv7 the tablet generated (it becomes the record id), `data` is the body of the matching REST create (no `id`/`version`), and
   children name their `worker_id`. Push a new worker and its consents and family in order in one batch. A create runs the same validation, dedupe and
   consent rules as REST. If a record with that id already exists the answer is `duplicate` with `code: entity_exists` and its version (a lost
   response); a consent the worker already gave is `duplicate` with `already_recorded`. Rejection codes: `invalid_entity_id`, `data_required`,
   `data_must_not_hold_id_or_version`, `worker_id_required`, `unknown_entity`, `unknown_op`, plus the validation codes.
   The pull carries `record_source` on workers, dependants, nominees and enrollments (`tech_capture`, `tech_typed`, `admin_direct`, `admin_override`,
   `self_service`, `import`) and each site's `geofence` as a GeoJSON Polygon (lng, lat) for on-device geofence hints.
4. Bundles upload separately (`POST /v1/bundles` is idempotent on its id, files go straight to object storage).
5. Never trust the phone clock alone: shift events and bundles carry the device time, the server stores its own receipt time too.

Details and the proof that the cursor cannot skip rows: [`sync.md`](sync.md). **Signing** (canonical JSON, test vectors, shift and bundle signing rules): [`signing.md`](signing.md).

## Admin console

| Endpoint | Purpose |
|---|---|
| `GET /v1/workers`, `GET /v1/workers/{id}` | Region-scoped, paginated worker list (no phone, no social category, Aadhaar last 4 only; filters and keyset cursor as in the field app) and audited detail view. |
| `POST /v1/admin/workers`, `PATCH /v1/admin/workers/{id}` | Office add / override of a worker (`override_worker`). Same body, validation, dedupe and consent rules as the tech endpoint plus `reason` (10-500 characters; 422 `reason.required` / `reason.too_short`); create needs `region_id`. PATCH needs `If-Match: "<version>"` (428 `if_match_required`); a stale version is 409 `version_conflict` with `conflict_id`, i.e. an override never auto-wins. Records get `record_source` `admin_direct` / `admin_override`; an append-only `record_override` row (field names, versions, reason, never values) is written and its id returned in `X-Record-Override`. |
| `POST/PATCH /v1/admin/workers/{id}/dependants[/{dependantId}]`, `POST/PUT /v1/admin/workers/{id}/nominees`, `PATCH .../nominees/{nomineeId}`, `POST /v1/admin/workers/{id}/enrollments`, `PATCH /v1/admin/enrollments/{id}` | The same add / override pattern for family and enrollments. |
| `GET /v1/admin/workers/{id}/overrides` | Who added or changed what and why (field names only), any admin in the region. |
| `GET /v1/admin/dashboard/{overview\|field-team\|renewals\|activity\|workers}` | Canned dashboards over the analytics views with the same guard, region scoping, `<10` suppression and audit as `ask`. Overview: enrollments by district/status, funnel met -> paid, renewals 30/60/90, claims stuck > 30 days, category totals (only with `view_social_category`, else listed in `omitted_tiles`). `activity?from=&to=`: the team's work per day, for trends. `workers`: home states, funnel and stuck claims for the whole area. |
| `GET /v1/workers/{id}/social-category` | Needs `view_social_category`; every read is audited. Never part of lists or exports. |
| `GET /v1/admin/workers/{id}/eligibility?as_of=` | Eligibility as of a date, with the rule that decided it. |
| `GET/POST/PUT/DELETE /v1/admin/scheme-rules` | Scheme rule management (super/state admin); changes queue an eligibility recompute. |
| `GET /v1/admin/shifts` | Shift list with integrity flags, region scoped. |
| `POST /v1/admin/techs`, `GET /v1/admin/techs`, `GET/PATCH /v1/admin/techs/{id}` | Field team (`manage_techs`, region scoped): create (status `invited`, phone encrypted), list (never the phone), detail (with phone, audited), version-checked edit (409 `version_conflict`). |
| `POST /v1/admin/techs/{id}/invite`, `POST /v1/admin/techs/{id}/exit` | Invite by SMS (link + code as two SMS, sent by a job) or in person (code in the response); exit revokes every device, refresh token, unused code and pending invite. |
| `GET /v1/admin/devices`, `POST /v1/admin/techs/{id}/enrollment-code`, `POST|DELETE /v1/admin/devices/{id}/revoke` | Field tech device lifecycle (device list has no key material). |
| `POST /v1/admin/emulation`, `POST /v1/admin/emulation/{id}/end`, `GET /v1/admin/emulation` | View the app as a tech (read-only, see above) and the session history. |
| `GET /v1/admin/conflicts`, `GET /v1/admin/conflicts/{id}`, `POST /v1/admin/conflicts/{id}/resolve` | Offline-sync conflict review (`keep_server`, `apply_client`, `merge`). |
| `GET /v1/claims`, `GET /v1/claims/stale`, `PATCH /v1/claims/{id}`, `PATCH /v1/claims/{id}/status` | Claims pipeline, stuck-claim list, status machine. |
| `GET /v1/bundles`, `PATCH /v1/bundles/{id}/fields` | Review queue for captures needing review. |
| `GET /v1/admin/analytics/catalog`, `POST /v1/admin/ask`, `GET /v1/admin/exports/enrollments.csv` | De-identified analytics: the catalog describes the views and, in `concepts[]`, the ontology concepts (trades, relations, statuses, reason codes, graph keys) with en/te/hi labels, synonyms and the `view.column`s they are bound to; `ask` runs a guarded SELECT (5 s, 1,000 rows, region-scoped, groups under 10 shown as `<10`, always audited), CSV export is audited. `analytics.graph_edges_agg` summarises the semantic graph (district, trade, scheme, month, tech code keys). See [`analytics.md`](analytics.md). |
| `GET /v1/admin/graph/neighbourhood?node=&depth=` | Semantic graph around an entity id (worker, enrollment, scheme, site, ...), `depth` 1 or 2: node ids and kinds, edge predicates (ontology IRIs), never values. Region RLS (an invisible root is 404 `node_not_found`), at most 500 edges (`truncated`), audited as `graph.neighbourhood`. Admin roles only. |
| `POST /v1/admin/workers/{id}/erase` | Erasure, the admin's check and the last of three (409 `checks_missing` until the worker and a field tech have agreed): crypto-shred first (worker keys and the keys of bundles linked to the worker), then soft delete and a queued, retried deletion of every stored object (`objects_queued`). |
| `GET /v1/admin/workers/hidden`, `POST /v1/admin/workers/{id}/restore` | Hidden records and bringing one back (`hide_worker`). |
| `GET/POST/DELETE /v1/me/erasure`; `POST/DELETE /v1/workers/{id}/erasure`, `POST .../erasure/confirm`; `GET /v1/erasures` | The worker's and the field tech's checks. See [SIGN_IN.md](SIGN_IN.md). |
| `GET /v1/erasures/hidden`, `POST /v1/workers/{id}/erasure/family`, `POST /v1/admin/workers/{id}/erasure/approve` | For a worker who cannot answer any more: the family's yes with papers a field tech has seen, then the first of two admins. |
| `/v1/admin/access/people`, `/v1/admin/access/roles` | Who may sign in as staff, with which role and where (Admin only). |
| `POST /v1/admin/bundles/{id}/erase` | Erasure of a bundle never linked to a worker (super_admin, `reason`): bundle keys destroyed first, rows soft deleted, open jobs closed, objects queued for deletion. 409 `bundle_linked_to_worker`. Off by default (`bocw.unlinked-bundle-erasure`): such a form has no worker to agree. |
| `GET /v1/admin/audit/verify` | Verify the audit hash chain (super_admin). |
| `POST /v1/auth/admin/oidc/start`, `POST /v1/auth/admin/oidc` (`/login` in dev) | Login (server nonce, then token exchange). |

Not part of the public contract: `POST /internal/v1/jobs/claim`, `GET /internal/v1/jobs/{id}/content` (the decrypted scan/audio of a job, only for the ml-worker holding its lease: `X-Ml-Worker-Id`) and `/internal/v1/jobs/{id}/result` (ml-worker only, `X-Service-Token`, hidden from the OpenAPI), and `/actuator/health`.
