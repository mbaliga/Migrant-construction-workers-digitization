# Apps plan: Field app (tech + admin) and Worker app

Status: proposal, 9 Dec 2026. Sources: the user's claude.ai prototypes ("Field Tech App" 12 screens, "Worker Welfare Admin"
console, public website "three doors"), `docs/architecture.md`, `docs/api-overview.md`, `docs/openapi.yaml`, and read-only
investigation of `mbaliga/fyl-manager`, `mbaliga/foto-xplorr` and `mbaliga/shared-libraries-asoc`.

## 1. What we ship

| App | Who | Shape |
|---|---|---|
| **Field app** | `field_tech`, `district_coordinator`, `state_admin`, `super_admin` | One Android app. `GET /v1/me/profile` after login decides the room set: tech rooms or admin rooms. Admins can *view as* a tech (read-only), invite techs, and add or override a worker. |
| **Worker app** | `worker` | Android app under 15 MB, voice-first, icon-first; same screens later as a PWA under 200 KB. |
| Admin console (web) | admins at a desk | The existing web prototype stays the desktop view; it uses the same endpoints. Not in this plan's first pass. |

iOS is not in scope: the architecture targets low-end Android. Everything below keeps a Kotlin Multiplatform path open
(`shared-model` is already stdlib-only), so an iOS build of the worker app can be priced later.

## 2. Design language (match the author's other apps)

- **Hyle** (Capsule fields, cell-wall segmented buttons, word-wheel selects, full-sheet confirmations, accent `#7A6BFF`,
  provenance colour + word: radium = on this phone, cyan = cloud; state is glyph + word, never colour alone).
- **Two interaction modes via `:interaction-mode`**: *Regular* (default on fresh install: bottom tabs Today / Workers / Me, as
  in the prototype) and *asoc* (rooms via `:cell-shell`: LEFT rail = where to go, TOP = details, BOTTOM = actions,
  RIGHT = view options, shake to refresh, settings as a slide-in panel).
- Large tap targets, usable with gloves and in sunlight; one task per screen; sync indicator always visible.

## 3. Field app screens

**Tech rooms** (from the prototype, plus the missing ones):

| # | Screen | Backend | Offline |
|---|---|---|---|
| T0 | Join (invite) – enter employee code + invite code, create P-256 key in StrongBox, biometric-bound | `POST /v1/devices/enroll` | needs network once |
| T1 | Sign in – biometric unlock, device-signed challenge | `POST /v1/auth/tech/challenge`, `/login` | cached session unlocks local data |
| T2 | Today – shift card, queue, renewals near site, quality | `GET /v1/shifts/current`, **new** `GET /v1/me/tech-summary` | local after sync |
| T3 | Check in / out – fingerprint, geofence, integrity rows | `POST /v1/shifts/check-in|out` | signed offline, retried |
| T4–T9 | Enroll: scan → voice → review → family → consent → sign | bundles, `from-form`, family, consents, enrollments, receipt | capture fully offline; **on-device OCR** pre-fills review (shared `:docscan` + `:ocr`) |
| T10 | Workers + queue – search, provenance | `GET /v1/sync`, `/v1/sync/push` (+ **new** offline creates) | full local search (`search-core`) |
| T11 | Worker detail / claim follow-up | schemes, claims, followups | queued |
| T12 | Me – hours, quality, theme, data toggle, language | **new** tech self-metrics | local |
| T13 | Contribution certificate | **new** signed certificate endpoint | — |
| T14 | Auto Run game | none | offline |

**Admin rooms** (from the web console prototype, phone-sized):

| # | Screen | Backend |
|---|---|---|
| A1 | Overview cards (funnel, renewals 30/60/90, category totals with "<10") | **new** canned `GET /v1/admin/dashboard/*` (wrapping the guarded analytics views) |
| A2 | Field team list + tech drilldown, flagged check-ins | **new** `GET /v1/admin/techs`, `/admin/shifts` |
| A3 | Workers list + detail (masked; reason prompt to unmask) | `GET /v1/workers` + **new** filters/sort |
| A4 | Review queue (low-confidence captures) | bundles |
| A5 | Sync conflicts | `/v1/admin/conflicts` |
| A6 | Claims pipeline, stale > 30 days | claims |
| A7 | **Invite a field tech** – name, phone, region, languages → SMS invite | **new** `POST /v1/admin/techs`, `/techs/{id}/invite`, `/exit` |
| A8 | Devices – list, revoke | **new** `GET /v1/admin/devices` |
| A9 | Scheme rules | existing |
| A10 | **Add / override a worker** – same Form XXVII screens, reason required, "edited by office" provenance | **new** `POST/PATCH /v1/admin/workers` |
| A11 | **View as tech** – pick a tech, reason, 30-min read-only session, persistent banner + countdown | **new** `/v1/admin/emulation` |
| A12 | Ask the data – text or voice question, shows SQL + rows | `/v1/admin/ask` (+ NL→SQL later) |

## 4. Worker app screens

No prototype exists. I will design one in the same Hyle look as a clickable artifact for review before building.
W1 language pick · W2 phone → OTP · W3 set PIN · W4 PIN login · W5 forgot PIN · **W6 home: my schemes** (chips Active now /
Unlocks on / Claim in progress / Renewal due) · W7 scheme detail · W8 my record / ID card · W9 renewal due · W10 nominee ·
W11 family · W12 claims · W13 start a claim · W14 my details · W15 consents · W16 help: call / WhatsApp NGO + grievance officer ·
W17 **Listen** on every screen · W18 voice question ("when does my scholarship start?").

## 5. Shared libraries (into `mbaliga/shared-libraries-asoc`)

Both components exist and are already loosely coupled; extraction is mostly moving code, deduplicating and splitting
pure-JVM cores from Android adapters (house rule: `*-core` = `kotlin.jvm` + `checkNoAndroidImports`; Android libs minSdk 24;
no network, no Hyle, no Compose in utility modules; Kotlin 2.1.0, AGP 8.9.1; no KMP plugin).

| Module | From | Content |
|---|---|---|
| `:ocr-core` (JVM) | Fotoz `textselect/*`, `IdentityDocumentHeuristics` | `Quad`/`FrameMap` geometry, `TextLayout` (block/line/word), `TextSelection`, `OcrEngine` interface with per-region **script hints**, `CompositeOcrEngine`, `LayoutCache`, data-driven `DocumentProfile` (incl. `IDENTITY_INDIA`: Aadhaar, ration card, voter ID, BOCW card; English + Telugu + Hindi labels) |
| `:ocr-mlkit` (Android) | Fotoz `MlKitTextAdapter` | `MlKitOcrEngine` (Latin bundled; Devanagari optional), cancellable `Task.await` |
| `:ocr-tesseract` (Android, new) | — | `TesseractOcrEngine` for **Telugu** (`tel`); ML Kit has no Telugu model |
| `:ocr-compose` (Android, optional) | Fotoz `LiveTextOverlay`, `TextSelectGestures` | selection overlay, no MaterialTheme dependency |
| `:docscan-core` (JVM) | Fylz `ScanPdfService`, `PdfToolService`, `PdfPageTools`, `SearchablePdfService` | one page model, `PagePlanPolicy`, `PageRange`, page geometry (affine), `TextLayerPlacement` built on `:ocr-core` boxes, typed errors |
| `:docscan-android` (Android) | same | `DocumentScannerLauncher` (ML Kit Document Scanner), one `PdfAssembler` (images → PDF, PDF → searchable PDF, split/merge), `SourceResolver` instead of raw `ContentResolver` |
| `:speech-android` (Android, new) | Fotoz `LensSpeech` | `Speaker` (on-device TTS with "language unavailable" outcome) + `Listener` (on-device STT), used by both apps' Listen and voice input |

Fixes made during extraction (found in review): the live Fylz scan never adds a text layer; two conflicting text-layer
implementations; page-size-equals-pixels bug; output truncated before validation; duplicated `renderDimensions` and `await`.
Then Fylz and Fotoz switch to the shared modules (`--no-ff` merge in shared-libraries first, then bump each app's pin).

## 6. Backend additions (this repo), in order

1. **V70–V71 field team**: RLS on `field_tech`, `device`, `admin_user`, `tech_enrollment_code`; tech CRUD, invite (SMS
   with code and link in separate messages), exit; purge job for expired codes.
2. **Emulation**: `emulation_session`, read-only JWT (`sub` = tech, `act` = admin, no `device_id`, ≤ 10 min, no refresh),
   GET-only allow-list filter, session check bypasses the token cache, audit records the **real** admin with `as_tech`.
   Also fix the existing `ConflictAdmin.asWriter` audit mislabelling.
3. **V72 admin worker override**: `record_source` on worker/dependant/nominee/enrollment, append-only `record_override`
   (reason ≥ 10 chars, field names only), perm `override_worker`, `If-Match` required, conflicts still go to review.
4. **`GET /v1/me/profile`** (ui_mode, capabilities, emulation), real OIDC + PKCE for admin sign-in on the phone,
   tech self-metrics, worker list filters, offline creates in `/v1/sync/push`, geofences in sync.
5. **V75 voice (STT + TTS)**: ml-worker `TtsEngine` (mock + Bhashini), job kinds `tts` and `asr_query`; `tts_phrase`
   catalog with **non-PII** parameters only so clips are cacheable and shareable; worker-specific audio kept per worker,
   encrypted, erased with the worker, behind a new `voice_assist` consent; `/v1/me/schemes/{code}/listen` playlists;
   `/v1/voice/queries` for spoken questions with a small intent set. On-device TTS first, server clips as fallback.
6. **V80 ontology + semantic graph**: `docs/ontology/bocw.ttl` (OWL 2 + SKOS, en/te/hi labels, every property tagged
   public / pseudonymous / pii / restricted); `ontology` schema loaded from it; operational `graph.node/edge` (ids, codes,
   enums only, region RLS, fed from `change_log`, erased with the worker); de-identified `analytics.graph_edges_agg` with
   k=10 suppression; concepts added to the analytics catalog to ground NL→SQL; eligibility explanation endpoint that walks
   the graph. Plain Postgres tables, not Apache AGE (AWS RDS has no AGE; Cypher would bypass RLS and the SQL guard).
7. Still-open review items to close alongside: encrypt S3 objects per worker so erasure covers scans and audio; retry
   job for object deletion; key-cache shred delay.

## 7. App architecture

- Location: `apps/` in this repo as its own Gradle build (AGP 8.9.1, Kotlin 2.1.0, JDK 17) so Android tooling never
  touches the Spring build. Modules: `apps:core` (generated API client from `docs/openapi.yaml`, auth, Keystore signer,
  canonical JSON from `docs/signing.md`, Room + SQLCipher, WorkManager sync), `apps:field`, `apps:worker`.
  Consumes `shared-model` (validation identical to the server), `hyle-design-system` and `shared-libraries` via
  `includeBuild`, the same way Fylz and Fotoz do.
- Reused shared modules: `cell-shell`, `interaction-mode`, `crash-recovery`, `diagnostics-noop` (release safety),
  `search-core` (worker search), plus the new ones in §5.
- Login: techs use the device key (biometric-bound); admins use OIDC on the phone. The website prototype's
  "Employee ID + SMS code" and "email + password" doors need updating to match.

## 8. Domain (`ankita.support`, pending)

Planned: `api.ankita.support` (API), `ankita.support` (site + PWA), `ankita.support/.well-known/assetlinks.json` so invite
links open the Field app (Android App Links), OIDC redirect URIs, SMS sender ID / DLT templates naming the domain.
Nothing is blocked on it until deployment.

## 9. Order of work and what blocks what

| Step | Needs |
|---|---|
| Backend §6.1–6.4 | nothing; can start now |
| `:ocr-core`, `:docscan-core` (JVM) | JDK 17 here (apt) |
| Android modules and both apps | Android SDK here (license acceptance) or CI only |
| Commit to shared-libraries-asoc, then Fylz/Fotoz migrations | write access to those repos |
| Worker app | review of the worker prototype |
| Admin sign-in in production | an identity provider choice |
| Voice with real engines | Bhashini credentials |
| Deployment | cloud account, `ankita.support` |
