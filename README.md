# Migrant Worker Welfare Platform (BOCW)

Backend for a welfare platform that enrolls construction and migrant workers in government welfare-board schemes
(pilot: Telangana BOCW Form XXVII). One Kotlin/Spring Boot modular monolith, one Postgres database, and a Python
ml-worker for OCR and speech jobs. The OpenAPI spec is the contract for the worker app, field tech app and admin console.

Docs: [`docs/architecture.md`](docs/architecture.md) (design and data model), [`docs/BUILD_BRIEF.md`](docs/BUILD_BRIEF.md)
(requirements and conventions), [`docs/DECISIONS.md`](docs/DECISIONS.md), [`docs/TODO-PRODUCTION.md`](docs/TODO-PRODUCTION.md),
[`docs/openapi.yaml`](docs/openapi.yaml).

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

Database migrations live in `api/src/main/resources/db/migration` (`V1` places and field team, `V2` people, `V3` enrollment and
schemes, `V4` capture, `V5` consent/audit/jobs/credentials, `V6` sync and analytics stub, `V7` row-level security, `V8` grants).
Migrations are append-only: never edit a committed one, add `V9+`.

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

## Seed data

TODO (final milestone): seed script with fake data (default 10,000 workers, flag for 1,000,000).

## Load test

TODO (final milestone): k6/Gatling run against the three hottest endpoints with p95 results.
