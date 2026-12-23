# Migrant Worker Welfare Platform (BOCW)

Backend for a welfare platform that enrolls construction and migrant workers in government welfare-board schemes
(pilot: Telangana BOCW Form XXVII). One Kotlin/Spring Boot modular monolith, one Postgres database, and a Python
ml-worker for OCR and speech jobs. The OpenAPI spec is the contract for the worker app, field tech app and admin console.

Before you merge: [`CONTRIBUTING.md`](CONTRIBUTING.md). Docs: [`docs/architecture.md`](docs/architecture.md) (design and data model), [`docs/BUILD_BRIEF.md`](docs/BUILD_BRIEF.md)
(requirements and conventions), [`docs/DECISIONS.md`](docs/DECISIONS.md), [`docs/TODO-PRODUCTION.md`](docs/TODO-PRODUCTION.md),
[`docs/openapi.yaml`](docs/openapi.yaml), [`docs/api-overview.md`](docs/api-overview.md) (endpoints per persona),
[`docs/signing.md`](docs/signing.md), [`docs/sync.md`](docs/sync.md), [`docs/LOADTEST.md`](docs/LOADTEST.md).

## Prerequisites

JDK 21, Docker (Testcontainers and the compose stack), Python 3.12 (ml-worker). The Gradle wrapper is committed.

## Quick start

```bash
cp .env.example .env          # dev defaults, never use in production
docker compose up --build     # postgres+postgis, minio (+ bucket), api, ml-worker
```

- API: http://localhost:8080, Swagger UI at `/docs`, OpenAPI JSON at `/v3/api-docs`, health at `/actuator/health`
- MinIO console: http://localhost:9001 (minioadmin / minioadmin), ml-worker: http://localhost:8090

Run the API without Docker for the app: start `postgres` and `minio` from compose, then `./gradlew :api:bootRun`.

## Architecture (text diagram)

```
 worker app / field tech app / admin console
                 | HTTPS, JWT (ES256), signed shift events and bundles
                 v
 +-------------------------- api (Spring Boot) --------------------------+
 |  common (problem+json, request id, RLS tx hook)                        |
 |  identity | enrollment | eligibility | capture | fieldops | claims    |
 |  analytics | audit (hash chain) | crypto (envelope keys) | jobs       |
 +--------+-----------------------+----------------------+--------------+
          | SQL (bocw_app, RLS)    | S3 API (presigned)   ^ HTTP + X-Service-Token
          v                        v                      |
   Postgres 16 + PostGIS      MinIO / S3            ml-worker (FastAPI)
   (job queue, audit_log,     (scans, voice)        OCR / ASR / translate
    change_log, analytics)                          (never sees keys or DB)
```

## Architecture summary

- `shared-model` (pure Kotlin, stdlib only, `org.bocw.shared`): data classes, enums and all validation rules; reused by the Android apps.
- `api` (Spring Boot 3, Kotlin, Java 21, `org.bocw.platform.*`): modular monolith on Postgres 16 + PostGIS with Flyway, hand-written SQL (no JPA).
- `ml-worker` (Python 3.12, FastAPI): pulls OCR/ASR jobs from the api over an internal HTTP contract; never touches Postgres or keys.
- Security: envelope encryption with a per-worker data key (`data_key` table), blind indexes, crypto-shredding, Postgres row-level
  security by region (transaction-local `app.*` settings, FORCEd, app connects as `bocw_app`), append-only hash-chained `audit_log`,
  JSON logs with request ids and no personal data.
- Jobs: Postgres `job` table claimed with `FOR UPDATE SKIP LOCKED`. Files: S3 API (MinIO locally).

## Module map (`api/src/main/kotlin/org/bocw/platform`)

| Package | Responsibility |
| --- | --- |
| `common` | problem+json errors, request-id filter, security chain, RLS transaction hook, config properties, Clock |
| `identity` | worker OTP/PIN login, device enrollment, admin login, JWT |
| `enrollment` | workers, dependants, nominees, consent, enrollments, receipts |
| `eligibility` | rules from `scheme_rule`, recompute queue, `GET /v1/me/schemes` |
| `capture` | bundles, presigned uploads, signature check, ml-worker job contract |
| `fieldops` | shifts (check-in/out), geofence, integrity flags, offline sync |
| `claims` | claim lifecycle and follow-ups |
| `analytics` | de-identified `analytics` schema views and the AI query endpoint |
| `audit` | `AuditService` and hash chain |
| `crypto` | `KeyService`, field encryption, blind index, crypto-shred |
| `jobs` | queue claim/enqueue |

Database migrations live in `api/src/main/resources/db/migration` (`V1` to `V61`: places and field team, people, enrollment and
schemes, capture, consent/audit/jobs/credentials, sync, row-level security, grants, then eligibility, claims, fieldops and analytics).
Migrations are append-only: never edit a committed one, add `V62+`.

## Commands

```bash
./gradlew build                  # compile + all tests (Testcontainers needs a running Docker daemon)
./gradlew :api:test              # api tests (one postgis/postgis:16-3.4 container per JVM)
./gradlew :shared-model:test
./gradlew :api:exportOpenApi     # regenerate docs/openapi.yaml (boots the API on Testcontainers)
./gradlew :api:bootRun           # run locally against compose services
cd ml-worker && pip install -r requirements-dev.txt && python -m pytest
```

DB-backed tests extend `org.bocw.platform.PostgresTestBase`.

## Security summary

- Personal data (name, phone, Aadhaar, social category, dependants, nominees) is AES-256-GCM encrypted per field with a per-worker data key wrapped by the master key; lookups use HMAC blind indexes; deleting a worker's key crypto-shreds it.
- Region scoping is enforced by Postgres row-level security (FORCEd, app role `bocw_app`, transaction-local `app.*` settings), not only in code.
- Field tech devices hold ECDSA P-256 keys; shift events and capture bundles are signed over canonical JSON (`docs/signing.md`); the server verifies, flags and never trusts client geofence results.
- Every sensitive action is written to a hash-chained append-only `audit_log` (verify: `GET /v1/admin/audit/verify`). Logs are JSON with request ids and no personal data.
- Analytics are served from a de-identified schema with small-cell suppression; the AI query endpoint cannot read personal tables.
- Dev defaults (`.env.example`, dev OTP, local master key, mock engines) are not production-safe: see `docs/TODO-PRODUCTION.md`.

## API documentation

Swagger UI at `/docs`, JSON at `/v3/api-docs`, committed spec in `docs/openapi.yaml`, per-persona guide in `docs/api-overview.md`.
Regenerate after any API change with `./gradlew :api:exportOpenApi`. `OpenApiExportTest` (part of `./gradlew build` and CI) fails when the committed file is stale.

## Tests

```bash
./gradlew clean build            # shared-model + api (Testcontainers, needs Docker)
cd ml-worker && python -m pytest
scripts/smoke.sh                 # end-to-end against a running stack, see below
```

## Seed data

Deterministic fake data with the real crypto, loaded via COPY in parallel; needs the compose postgres (or `DB_URL` etc.) running.

```bash
./gradlew :api:seed                                     # 10,000 workers (about 11 s on 4 shared cores)
./gradlew :api:seed --args='--workers=1000000 --reset'  # 1M workers (extrapolated 11-12 min; not run here)
./gradlew :api:seed --args='--workers=50000 --seed=7 --reset'
```

Flags: `--workers=N` (default 10000), `--seed=S` (same seed gives the same ids and plaintext), `--reset` (truncates data tables; without it the seed aborts if workers exist), `--threads`.
It creates Telangana districts and sites with geofences, techs with real device keys, workers with Indian-style names, synthetic Aadhaar (prefix 9999, Verhoeff-valid) and reserved-range phones,
dependants, nominees (a few spouse-first violations), consents, 1y/5y enrollments with mixed statuses and renewals over 30/60/90 days, eligibility, 30 days of signed shifts, bundles with scan/voice rows,
claims, tech daily metrics and a social-category mix that makes analytics suppression visible.
At the end it prints demo logins and writes `seed-output/demo-credentials.json` (git-ignored): 20 demo workers (PIN `4321`), techs with device private keys, and admins (`super@`, `state@`, `hyd@`, `wgl@demo.bocw.example`, dev profile).
Seed tool is dev-only: it ships in the jar but must never run against a real database.

End-to-end check against a running stack (api with `SPRING_PROFILES_ACTIVE=dev`, ml-worker, S3): `scripts/smoke.sh`
(seeded worker login, /v1/me/schemes, tech login with device signature, check-in, signed bundle create, upload, mock OCR through the ml-worker, bundle shows fields, check-out).

## Load test

Three hottest endpoints, seeded 10k workers, 32 closed-loop virtual users, 4 shared cores (driver, JVM and Postgres on the same VM, so numbers are a floor). Details and caveats: [`docs/LOADTEST.md`](docs/LOADTEST.md).

| Endpoint | rps before / after | p50 ms | p95 ms | p99 ms (after) | errors |
|---|---|---|---|---|---|
| GET /v1/me/schemes | 328 / 596 | 102 / 33 | 139 / 156 | 251 | 0 % |
| GET /v1/sync incremental | 100 / 181 | 155 / 60 | 214 / 112 | 159 | 0 % |
| GET /v1/sync snapshot page | 73 / 106 | 212 / 169 | 321 / 378 | 486 | 0 % |
| POST /v1/bundles create | 187 / 205 | 117 / 69 | 234 / 244 | 405 | 0 % |

Fixes behind the improvement: audit-chain group commit (the global advisory lock plus one fsync per request was the bottleneck) and a JWT verification cache.
The harness actually run is `loadtest/run.sh` (Python httpx driver); the k6 scripts in `loadtest/k6/` were written but not executed because the sandbox blocked the k6 binary.
