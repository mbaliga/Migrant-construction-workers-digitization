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
`consent_required`, `otp_rate_limited`, `internal_error`. Full per-endpoint lists are in each operation's description.

## Authentication flows

All tokens are ES256 JWTs (`Authorization: Bearer ...`, 15 min by default) with claims `sub`, `role`, `region_ids`, `perms`, `device_id`; refresh with
`POST /v1/auth/refresh` (rotating refresh token), end a session with `POST /v1/auth/logout`, inspect with `GET /v1/auth/me`.

| Persona | Flow |
|---|---|
| Worker | `POST /v1/auth/worker/otp/request {phone}` -> SMS code -> `POST /v1/auth/worker/otp/verify {phone, code}` -> tokens. Optional 4-digit PIN fallback: `POST /v1/auth/worker/pin/set` (authenticated), then `POST /v1/auth/worker/pin/login {phone, pin}`; forgotten PIN: OTP with `purpose=pin_reset` then `POST /v1/auth/worker/pin/reset`. Five wrong PINs lock the PIN for a while. |
| Field tech | One-time: admin issues a code (`POST /v1/admin/techs/{id}/enrollment-code`), the app generates an ECDSA P-256 key in Android Keystore and calls `POST /v1/devices/enroll {code, public_key, ...}`. Every login: `POST /v1/auth/tech/challenge {employee_code}` -> sign `bocw-tech-login/v1\n{challenge_id}\n{nonce}\n{device_id}\n{employee_code}` with the device key -> `POST /v1/auth/tech/login`. The JWT carries `device_id`. A revoked device gets `403 device_revoked`. |
| Admin | Production: external OIDC provider, `POST /v1/auth/admin/oidc {id_token}` exchanges it for our JWT (role, regions, perms come from `admin_user`). Dev profile only: `POST /v1/auth/admin/login {username, password}`. |

Roles: `super_admin` (all regions), `state_admin`, `district_coordinator` (their `region_ids`), `field_tech` (their region), `worker` (own record).
Permissions in `perms`: `view_pii`, `view_social_category` (super/state admin, and the worker for their own record), `view_aadhaar_ref`, `manage_techs`,
`manage_devices`, `view_audit`, `run_analytics`, `export_data`. Region scoping is enforced in the database (row-level security), not only in controllers.

## Worker app

| Endpoint | Purpose |
|---|---|
| `GET /v1/me/schemes` | Home screen: every scheme with `state_chip` (`active`, `unlocks_on`, `claim_in_progress`, `renewal_due`, `not_eligible`, `claimed`), `unlocks_on`, plain-English `reason` + stable `reason_code` to localise, nominee names for death benefits. Send `Accept-Language` (te/hi/en) and `If-None-Match` (ETag, 304 when unchanged). Precomputed; one indexed lookup. |
| `GET /v1/workers/{id}` (own id) | Own record (the worker sees their social category and Aadhaar last 4 only). |
| `GET /v1/workers/{id}/social-category` | Own social category (audited). |
| `GET /v1/claims`, `GET /v1/claims/{id}` | Own claims and their status. |
| `POST /v1/workers/{id}/consents`, `.../consents/{consentId}/withdraw` | Consent management (enrollment, benefit_tracking, research). |
| `/v1/auth/worker/*`, `/v1/auth/refresh`, `/v1/auth/logout` | Login (see above). |

## Field tech app

| Endpoint | Purpose |
|---|---|
| `POST /v1/devices/enroll`, `POST /v1/auth/tech/challenge`, `POST /v1/auth/tech/login` | Device enrolment and signed login. |
| `POST /v1/shifts/check-in`, `POST /v1/shifts/check-out`, `GET /v1/shifts/current` | Device-signed shift events with geofence and integrity flags (`clock_skew`, `impossible_travel`, `mock_location`, `out_of_geofence`; flagged events are accepted). Retrying the identical signed event is safe (200). |
| `POST /v1/bundles` | Create a capture bundle (scans, voice notes, typed fields, GPS), signed by the device key and **idempotent on the client's UUIDv7 `id`** (201 first time, 200 on repeat). Returns presigned upload URLs. |
| `POST /v1/bundles/{id}/uploads/complete` | After the PUTs: server verifies size, type and SHA-256 and queues OCR/ASR. |
| `GET /v1/bundles/{id}`, `GET /v1/bundles` | Processing status, extracted fields with confidence (decrypted for the allowed roles), voice suggestions. |
| `PATCH /v1/bundles/{id}/fields`, `PUT /v1/bundles/{id}/worker` | Confirm or correct fields, attach the worker once known. |
| `POST /v1/workers`, `POST /v1/workers/from-form` | Create a worker, or a worker + dependants + nominee + enrollment draft from a Form XXVII payload (validation warnings, such as nominee-not-spouse, come back as warnings, not errors). |
| `GET/PATCH/DELETE /v1/workers/{id}`, `.../dependants`, `.../nominees`, `.../enrollments`, `.../consents` | Worker CRUD (writes carry `version`; stale = 409). Nominee replace-all `PUT .../nominees` requires shares summing to exactly 100. |
| `POST /v1/enrollments/{id}/receipt` | Sends the worker the acknowledgement SMS (application/acknowledgement number, date). |
| `GET /v1/workers/{id}/schemes` | A worker's schemes (staff view). |
| `POST /v1/claims`, `PATCH /v1/claims/{id}/status`, `POST /v1/claims/{id}/followups` | Claims and follow-ups. |
| `GET /v1/sync`, `POST /v1/sync/push` | Offline sync, see below. |

### Offline sync protocol

1. First sync: `GET /v1/sync` (no `since`), follow `next_cursor` while `has_more` (pages of up to 200, max 500). Pages together are a snapshot (`initial: true`).
   Store the last `next_cursor`.
2. Later syncs: `GET /v1/sync?since=<stored cursor>`. Treat the cursor as opaque. Each change is the **current** state of an entity
   (`op: upsert`, with `version`) or a tombstone (`op: delete`). An entity changed many times arrives once. Reference data (schemes, scheme rules, sites) comes in the same feed.
3. Offline edits: queue them locally with the `version` you read. Flush with `POST /v1/sync/push {operations:[{op_id (UUIDv7), entity, entity_id, base_version, patch}]}` (<= 200).
   Per-operation outcomes: `applied` (new version), `conflict` (stale version: nothing written, a review item is created, server state wins until an admin resolves it),
   `rejected` (validation/permission, with codes), `duplicate` (same `op_id` seen before; the original result is repeated). Retrying a push is always safe.
4. Bundles upload separately (`POST /v1/bundles` is idempotent on its id, files go straight to object storage).
5. Never trust the phone clock alone: shift events and bundles carry the device time, the server stores its own receipt time too.

Details and the proof that the cursor cannot skip rows: [`sync.md`](sync.md). **Signing** (canonical JSON, test vectors, shift and bundle signing rules): [`signing.md`](signing.md).

## Admin console

| Endpoint | Purpose |
|---|---|
| `GET /v1/workers`, `GET /v1/workers/{id}` | Region-scoped, paginated worker list (no phone, no social category, Aadhaar last 4 only) and audited detail view. |
| `GET /v1/workers/{id}/social-category` | Needs `view_social_category`; every read is audited. Never part of lists or exports. |
| `GET /v1/admin/workers/{id}/eligibility?as_of=` | Eligibility as of a date, with the rule that decided it. |
| `GET/POST/PUT/DELETE /v1/admin/scheme-rules` | Scheme rule management (super/state admin); changes queue an eligibility recompute. |
| `GET /v1/admin/shifts` | Shift list with integrity flags, region scoped. |
| `POST /v1/admin/techs/{id}/enrollment-code`, `POST|DELETE /v1/admin/devices/{id}/revoke` | Field tech device lifecycle. |
| `GET /v1/admin/conflicts`, `GET /v1/admin/conflicts/{id}`, `POST /v1/admin/conflicts/{id}/resolve` | Offline-sync conflict review (`keep_server`, `apply_client`, `merge`). |
| `GET /v1/claims`, `GET /v1/claims/stale`, `PATCH /v1/claims/{id}`, `PATCH /v1/claims/{id}/status` | Claims pipeline, stuck-claim list, status machine. |
| `GET /v1/bundles`, `PATCH /v1/bundles/{id}/fields` | Review queue for captures needing review. |
| `GET /v1/admin/analytics/catalog`, `POST /v1/admin/ask`, `GET /v1/admin/exports/enrollments.csv` | De-identified analytics: the catalog describes the views, `ask` runs a guarded SELECT (5 s, 1,000 rows, region-scoped, groups under 10 shown as `<10`, always audited), CSV export is audited. See [`analytics.md`](analytics.md). |
| `POST /v1/admin/workers/{id}/erase` | Erasure (super_admin): soft delete + crypto-shred. |
| `GET /v1/admin/audit/verify` | Verify the audit hash chain (super_admin). |
| `POST /v1/auth/admin/oidc` (`/login` in dev) | Login. |

Not part of the public contract: `POST /internal/v1/jobs/claim` and `/internal/v1/jobs/{id}/result` (ml-worker only, `X-Service-Token`, hidden from the OpenAPI), and `/actuator/health`.
