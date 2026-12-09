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

## 10. Faces, face attendance and video text

This section covers three requests: face recognition in shared-libraries-asoc, "select a person by face and search" in Fotoz, and
face plus location attendance in the field app. It also covers auto-captions and on-screen text extraction for Fotoz videos.

Two corrections to the request come first.

- **Captions need speech-to-text, not text-to-speech.** Fotoz only has text-to-speech today: `LensSpeaker` wraps
  `android.speech.tts.TextToSpeech` to read OCR text aloud (foto-xplorr `app/src/main/java/com/fotoxplorr/app/lens/LensSpeech.kt:4`).
  Auto-captioning a video means turning its audio into text. Nothing in Fotoz does that: there is no `SpeechRecognizer`, Whisper
  or Vosk, and two tests assert `RECORD_AUDIO` is absent (`ChromaPrivacyTest.kt:101`, `SoundtrackPickerTest.kt:76`).
  Text-to-speech can only read captions aloud once they exist (10.3.4).
- **Fotoz's current face grouping cannot be reused for attendance.** Its descriptor is contour geometry plus an 8x8 intensity grid,
  not a trained face embedding. Its own KDoc says it splits one person into several groups
  (`recognition/FaceDescriptorBuilder.kt:25-48`). The clustering threshold of 0.03 cosine is not calibrated
  (`recognition/FaceClustering.kt:40-46`). Attendance needs a trained face-embedding model. Fotoz's people grouping is moved onto
  that same model, so both apps really run the same code.

Unless a path names another repo, Fotoz paths are relative to `foto-xplorr/app/src/main/java/com/fotoxplorr/app/`, shared-library
paths to `shared-libraries-asoc/`, and other paths to this repo.

### 10.1 Shared modules (into `mbaliga/shared-libraries-asoc`)

None of these modules exists. shared-libraries-asoc has no face, ML Kit, TFLite, speech, video or location code today. A grep for
`com.google.mlkit|tflite|tensorflow|TextToSpeech|SpeechRecognizer|BiometricPrompt|FusedLocation|LocationManager|onnx` over
`*.kt`, `*.kts`, `*.toml` and `*.xml` returns nothing.

House rules (§5) apply to every module below:
- `*-core` modules use `kotlin.jvm` and copy the `checkNoAndroidImports` task inline from `diagnostics-core/build.gradle.kts:33-43`,
  wired into `check`. No shared plugin provides it.
- Android libraries copy the `feedback/build.gradle.kts` template, with namespace `com.asystemofcells.<pkg>`, compileSdk 36 and
  minSdk 24 (`feedback/build.gradle.kts:85-90`).
- No network, no INTERNET permission, no `RECORD_AUDIO`, no Hyle and no Compose. Any UI goes in a separate `-ui`/`-compose` module.
- Each new dependency gets a `gradle/libs.versions.toml` entry with a justification comment. agp, kotlin and composeBom stay as
  they are. `verify-pins.py` fails if kotlin is not `"2.1.0"` (`kmp-conventions/verify-pins.py:113-119`).
- The words "multiplatform", "kmpPins" and "kmp-conventions" must not appear in any build file or the catalogue, including
  comments (`verify-pins.py:121-130`).
- Each module gets an `include(...)` with a rationale block in `settings.gradle.kts`, a README table row and consumption line
  (README.md:11-24, :128-142), a `:<m>:test` step in `ci.yml`, and `:<m>:assembleRelease` for Android modules. JVM cores are also
  added to `desktop-linux.yml` next to `:search-core:test`. CI discovers nothing on its own (`ci.yml:46-117`).

Dependencies the catalogue lacks today (`gradle/libs.versions.toml:5-40`):
- kotlinx-coroutines-core and kotlinx-coroutines-play-services, for `suspend` APIs and ML Kit `Task.await`. Pick versions built
  for Kotlin 2.1.0.
- ML Kit face-detection, bundled model.
- The LiteRT (TFLite) runtime. Check that its AAR declares minSdk 24 or lower before adding it.
- Vosk Android (`:speech-vosk` only).

The pure-JVM cores use plain functions and no `Flow`.

#### 10.1.1 Face modules

| Module | Kind | Contents |
|---|---|---|
| `:face-core` | pure JVM | `FaceEmbedding`, `FaceMath`, `MatchPolicy`/`MatchBand`, `FaceMatcher` (1:1), `FaceIndex<K>` (1:N within one library), `FaceClusterer`, `PeopleRoster<K>`, `LivenessChallenge`, `FaceQualityGate`, `FaceAlignmentMath`, `TemplateCodec`, `ModelArtifact` manifest, `Sha256Verifier` |
| `:face-android` | Android library | `MlKitFaceDetector`, `FaceAligner` (bitmap warp only; the maths is in core), `TfliteFaceEmbedder`, `ModelInstaller`, `KeystoreTemplateVault`, encrypted row helpers |
| `:face-testkit` | pure JVM | fake embedder, seeded synthetic identity vectors, golden template bytes. Follows the `search-testkit` pattern |

There is no location code here. Location stays in the field app (`Locator`, `apps/field/.../tech/Location.kt:17-37`) and on the
server (`ShiftRules`, `ShiftService`). shared-libs has no location utility, and attendance policy belongs to the app.

There is no camera module in v1. The field app feeds frames from its own CameraX `ImageAnalysis` into `:face-android`. A
`:face-camera` module is added only if a second app needs the same camera code.

**Frozen `:face-core` API.** The two drafts disagreed: one used `MatchResult`/`FaceTemplate`, the other `MatchBand`/`FaceEmbedding`,
with two different codecs. This API is fixed before any code is written:

```kotlin
// :face-core   package com.asystemofcells.face.core
class FaceEmbedding(val vector: FloatArray, val modelSha: String)          // L2-normalised; 64..1024 dims
enum class MatchBand { STRONG, PROBABLE, WEAK, NO_MATCH }                   // only the band ever leaves the device
data class MatchPolicy(val strong: Float, val probable: Float, val weak: Float,
                       val minQuality: Float, val modelSha: String)        // per model, from calibration only
object FaceMatcher { fun cosine(a: FaceEmbedding, b: FaceEmbedding): Float
                     fun bestOf(probe: FaceEmbedding, refs: List<FaceEmbedding>, p: MatchPolicy): MatchBand } // throws on modelSha mismatch
class FaceIndex<K> { fun upsert(key: K, e: FaceEmbedding); fun remove(key: K)
                     fun nearest(probe: FaceEmbedding, k: Int, p: MatchPolicy): List<Pair<K, Float>> }
object FaceClusterer { fun <K> cluster(items: List<Pair<K, FaceEmbedding>>, p: MatchPolicy): List<List<K>> }
class PeopleRoster<K>                                                       // names, hidden, mergedInto, witness voting
data class FaceObservation(val tMs: Long, val yawDeg: Float, val pitchDeg: Float, val rollDeg: Float,
                           val leftEyeOpen: Float?, val rightEyeOpen: Float?, val smile: Float?,
                           val box: NormBox, val sharpness: Float, val faceCount: Int)
class LivenessChallenge(steps: List<Step>, seed: Long, timeoutMs: Long = 8_000) {
    fun offer(o: FaceObservation): LivenessResult?                          // null = keep going
}
object FaceQualityGate { fun accept(o: FaceObservation): Boolean }
object FaceAlignmentMath { fun similarityTransform(landmarks5: FloatArray, size: Int = 112): FloatArray }
data class ModelArtifact(val id: String, val kind: ModelKind, val sha256: String, val bytes: Long,
                         val inputSize: Int, val embeddingDim: Int, val licence: String,
                         val weightsLicence: String, val trainingDataNote: String, val counselApprovedRef: String?)
object TemplateCodec { fun encode(refs: List<FaceEmbedding>): ByteArray       // "AFT1", version, dim, modelSha, payload, crc32
                       fun decode(b: ByteArray): List<FaceEmbedding> }        // rejects future version, bad crc, truncation
```

Rules built into the API:
- Embeddings from different models are never compared. `bestOf`, `FaceIndex` and `TemplateCodec.decode` refuse a `modelSha`
  mismatch. A model change forces re-indexing in Fotoz and re-enrolment in the field app.
- `MatchPolicy` values come only from calibration (10.6, step 2). Until a calibrated policy exists for a given model sha, a test fails.
- There is no upload or export API for embeddings or templates. `FaceIndex` is in-process only. Callers fill it from their own
  library and nothing else (10.5).

**Porting from Fotoz.** `FaceClustering` and `PeopleRoster` cannot be moved as they are. They import
`com.fotoxplorr.core.model.MediaId`, `PaletteSwatch` and `core.search.PaletteSample`
(`recognition/PeopleRoster.kt:3`, `recognition/FaceClustering.kt:3-6`).
- Port only the greedy clusterer (`FaceClustering.kt:51`) and the roster witness logic (`MIN_CARD_PHOTOS=2`, `MAX_WITNESSES=48`,
  `MIN_UNIQUE_VOTES=3`, `PeopleRoster.kt:137-160`), made generic over an opaque key `K`.
- `RecognitionIndex` and palettes stay in Fotoz.
- Port the existing Fotoz clustering and roster tests first, so the shared code is shown to behave the same before Fotoz switches.

**`:face-android`:**
- **Detector options.** The detector has its own options: `LANDMARK_MODE_ALL` for 5-point alignment, `CLASSIFICATION_MODE_ALL` for
  eye-open and smile probabilities in liveness, FAST mode for live camera and ACCURATE for library photos. Fotoz's current indexer
  uses `CONTOUR_MODE_ALL` (`recognition/RecognitionIndexer.kt:104-109`). ML Kit computes contours only for the most prominent face
  [verify], so other faces in group photos were never described well. Landmarks avoid that.
- **`ModelInstaller.install(source: InputStream, spec: ModelArtifact)`.** It streams to a temporary file, compares the SHA-256 to
  `spec.sha256`, checks the `TFL3` magic, and renames atomically. The library never downloads. The host supplies the bytes from an
  APK asset, a user import or, in Fotoz's connect flavour, its own downloader. This fixes the gap where Fotoz records a model's
  SHA-256 but never compares it to an expected value (`ai/LocalModelManager.kt:100-111`; `ModelSpec` has no hash field,
  `services/ModelCatalogue.kt:18-26`).
- **`KeystoreTemplateVault`.**
  - Storage is AES-256-GCM with a non-exportable key in AndroidKeyStore, using StrongBox when present. The pattern is Fotoz's
    `EncryptedSecretStore` (`ai/EncryptedSecretStore.kt:71-97`).
  - Files go in `noBackupFilesDir`.
  - The vault has no plaintext read or write API. `encryptRow`/`decryptRow` are offered for bulk indexes.
  - `KeyPermanentlyInvalidatedException`, or a key missing after a restore or on a new device, returns "not enrolled". It never
    crashes.
- **Logging.** No `Bitmap`, embedding or `FloatArray` is ever logged, cached on disk or attached to crash-recovery or diagnostics
  reports.

#### 10.1.2 Speech, captions and video-text modules

| Module | Kind | Depends on | Contents |
|---|---|---|---|
| `:speech-core` | pure JVM | — | `Transcriber` interface, `PcmChunk`, `TranscriptSegment`, `TimedWord`, `LanguageTag`, `Locality {ON_DEVICE, SERVER}`, `TranscribeOutcome` (`Ok`, `LanguageUnavailable`, `ModelMissing`, `Failed`), `RoutingTranscriber(engines, allowServer = false)` |
| `:media-captions-core` | pure JVM | `:speech-core` | `Cue`, `CueTrack` (with provenance), `ChunkPlanner`, `TranscriptStitcher`, `CueShaper` (never splits grapheme clusters), `WebVttWriter`, `SrtWriter`, `SubtitleParser` (srt/vtt), `SidecarNaming`, `CaptionPipeline` over an abstract `PcmSource` |
| `:media-captions-android` | Android library | `:media-captions-core` | `MediaCodecPcmSource`: MediaExtractor plus MediaCodec, decoded to PCM16, mono, 16 kHz, streamed chunk by chunk, resumable with `SEEK_TO_PREVIOUS_SYNC`. A video with no audio track returns "nothing to caption" |
| `:video-text-core` | pure JVM | `:ocr-core` (§5) | `FrameSource`, `SceneChangeSampler`, `FrameTextDeduper`, `TimedText`, `VideoTextPipeline` over `OcrEngine`/`CompositeOcrEngine` |
| `:video-text-android` | Android library | `:video-text-core`, `:ocr-mlkit` | `RetrieverFrameSource` (MediaMetadataRetriever), reusing the rotation and out-of-memory handling patterns of Fotoz `animate/VideoFrames.kt:128-243` |
| `:speech-android` (already in §5) | Android library | `:speech-core` | `Speaker` (TTS, taken from `LensSpeech`), `Listener` (microphone STT; the host declares `RECORD_AUDIO`, the library does not) |
| `:speech-vosk` | Android library | `:speech-core` | `VoskTranscriber : Transcriber`. The model is passed in by path, its sha is checked, and the module never downloads |

The draft's `:media-captions-core` is split into `:media-captions-core` and `:video-text-core`. The original single module
depended on `:ocr-core`, which does not exist yet (§5). Captions do not need OCR, so they can ship before the OCR extraction lands.

Relation to the §5 modules:
- `:video-text-core` is a consumer of `:ocr-core`. It adds time to OCR output and does not change it.
- Telugu on-screen text depends on `:ocr-tesseract`, because ML Kit has no on-device Telugu model (§5).
- `:speech-android`'s `Listener` and the Fotoz captioner share one `Transcriber` interface.
- The BOCW `BhashiniTranscriber` implements `Transcriber` in `apps/` (api-client), never in shared-libs, because it uses the network.

Not in shared-libs:
- **whisper.cpp.** No shared module uses the NDK or CMake today, and whisper small is about 466 MB [ext]. If it is ever added, it
  stays app-local.
- **Speech benchmarks.** They cannot go in `:modelbench`, which is pure JVM with no native code, and whose real adapters live
  outside the repo (`modelbench/build.gradle.kts:1-11`). They go in a new `:speech-bench-android` or in the host app.

### 10.2 Fotoz: people and face search

What exists today:
- **Detection and storage.** On-device ML Kit face detection with boxes (`recognition/RecognitionIndexer.kt:102-118`). Per-face
  descriptors stored in plain SQLite (`face_descriptor.vector` BLOB, `recognition/RecognitionStore.kt:302-314`).
- **People.** Clustering into people. People survive re-runs through witnesses (`PeopleRoster.kt:137-160`). Rename, hide, merge
  and "not this person" (`gallery/PeopleActions.kt:11-16`).
- **Search.** A person filter combined with a text query, but only inside the People destination
  (`gallery/DestinationBrowserScreen.kt:89-128`).
- **Gaps.**
  - Search knows only "has a face": category `"person"` (`gallery/GalleryScreen.kt:2586`). There is no person term in
    `SearchDocument` (`core/search/.../SearchDocument.kt:27`), and there is no person chip in `SearchChips.kt`.
  - No viewer code draws face boxes or lets you tap a face.
  - Recognition skips videos (`RecognitionIndexer.kt:65`).

Steps:
1. **Opt-in.** Face grouping becomes opt-in and is off by default. Turning it on shows what is stored and where. Existing installs
   that already have `face_descriptor` rows get the same prompt on upgrade. If the owner declines, the rows are purged.
2. **Model catalogue.**
   - `ModelSpec` gains `sha256`.
   - `ModelCatalogue.all` gains `FACE_EMBEDDER` next to `IMAGE_EMBEDDER` (`services/ModelCatalogue.kt:59-77`).
   - `LocalModelManager` holds one slot per model id, and installs through `ModelInstaller` with the hash comparison.
   - The offline flavour bundles the model in assets or imports it from a URI (`ai/LocalModelManager.kt:126-140`). It never
     downloads (`:45-49`).
3. **Indexer.** In `RecognitionIndexer`, after the ML Kit pass, run detector (landmarks) → `FaceAligner` → `TfliteFaceEmbedder`
   once the model is installed. The work stays in the existing JobScheduler pass (`LibraryBackgroundWork.kt:43-83`). Until the model
   is installed, the old descriptor keeps working, unchanged.
4. **Storage: `RecognitionStore` version 6 → 7** (`RecognitionStore.kt:826-835`). This is the only v7, and the face work owns it.
   Video data goes in its own database (10.3).
   - New table `face_embedding(media_id, face_index, model_sha, template BLOB, quality)`. The template is encrypted per row with a
     vault-held data key, and there is no plaintext path.
   - The plaintext `face_descriptor` rows are purged in the same release.
   - Rows whose `model_sha` is not the current model are dropped and requeued.
   - Today the upgrade rebuilds tables with a "wider CREATE TABLE, not a migration" (`:830`). Add upgrade tests that start from
     v5 and from v6.
   - The recognition database and the vault files are excluded from backup.
5. **Clustering.** `FaceClustering` calls `FaceClusterer` with `MatchPolicy` for the current model sha. `PeopleRoster` becomes
   `PeopleRoster<FaceKey>` from `:face-core`. Names, hidden, merged and exclusions carry over. `PeopleActions` stays in Fotoz.
6. **Select a person by face.**
   - The viewer draws `FaceBox` overlays (`recognition/FaceBox.kt:15-26`) when face grouping is on.
   - Tapping a face that belongs to a person opens that person's People destination.
   - Tapping a face that does not belong to a person runs `FaceIndex.nearest(probe, k = 200, policy)` over this library only, and
     shows the result as an unnamed, temporary person. The owner can name it, and that creates a roster entry.
7. **Search everywhere.**
   - Add `person:<name|id>` to `core/search` `SearchQuery` and `SearchDocument`.
   - Fill person ids and names per asset where the document is built (`GalleryScreen.kt:2567-2598`).
   - Add a person chip to `SearchChips.kt`.
   - "Person + text / place / date" then works outside the People destination.
8. **Forget all face data.** One action wipes the vault key and the `face_embedding`, people and person-exclusion tables, roster
   names included. It also clears the in-memory crop cache, which is already cleared when protected folders lock
   (`recognition/FaceCropLoader.kt:276`). No face data is ever written to XMP sidecars.
9. **Not in v1: faces in videos.** Sampling video frames with `FrameSampler` (`moments/FrameSampler.kt:79`) is a later step.

### 10.3 Fotoz: video captions and on-screen text

What exists today:
- **Playback.** Sidecar subtitles (srt, vtt, ass, ssa) and embedded tracks play through Media3 (`viewer/SidecarSubtitles.kt:14-38`,
  `viewer/VideoPlayer.kt:1111-1123`). Sidecars are matched by exact file stem and relative path (`SidecarSubtitles.kt:26-38`).
- **Frame readers.** `moments/FrameSampler.kt:79` and `animate/VideoFrames.kt:128-243`.
- **Shot-change detection.** `moments/VideoMomentIndexer.kt:48-80`.
- **OCR on any bitmap.** `recognition/MlKitTextAdapter.kt:29-30`.
- **Gaps.** Nothing writes subtitles. Nothing decodes audio to PCM. No speech-to-text. No OCR on video frames. Subtitle text is not
  searchable.

#### 10.3.1 Engines for v1
- **On-device Vosk only, and only for videos the owner picks.**
  - The small Hindi and English models are about 40 MB each [ext]. They are imported by the owner or bundled per flavour, with the
    sha checked by `ModelInstaller`.
  - The model files are not TFLite, so `ModelInstaller` takes a `kind` that skips the `TFL3` check for speech models.
- **`CataloguePolicy` needs a new kind.** It has `RUNNABLE_KINDS = emptySet()` and hides `TTS_ONNX`
  (`services/catalogue/CataloguePolicy.kt:9-17`). Add a runnable `STT_VOSK` kind.
- **No server routing.** `RoutingTranscriber(allowServer = false)` in every Fotoz flavour. Personal videos are never sent to a server.
- **No platform `SpeechRecognizer` in v1.** It varies by device. Feeding it a file needs API 33+ (`EXTRA_AUDIO_SOURCE`) [ext], and it
  may require `RECORD_AUDIO`, which would break the two privacy tests above.
- **Telugu is not promised.** Quality of a Telugu Vosk model is unmeasured. ML Kit cannot read Telugu on-screen text
  on the device (§5), so Telugu on-screen text waits for `:ocr-tesseract`.

#### 10.3.2 Captions
1. **Opt-in per video.** The owner chooses "Generate captions" on a video. Background auto-captioning is a later, separate opt-in,
   limited to clips of 5 minutes or less.
2. **Pipeline.** `MediaCodecPcmSource` → `CaptionPipeline` (30 s windows with 2 s overlap) → `CueShaper` → `CueTrack`.
3. **Checkpoints.**
   - `resume_ms` is saved after every 30 s chunk.
   - `WorkRules` (battery, charging, time window; `background/WorkRules.kt:56-64`) is re-checked before each chunk, not only once
     per job.
   - Cancellation is rethrown, as `VideoMomentIndexer` does (`moments/VideoMomentIndexer.kt:75-80`). There is no `runCatching`
     around suspend calls.
4. **Storage.** Captions are app-private by default, in a new database `foto_xplorr_video_text.db` (version 1). It is kept separate
   from the recognition database so the face work owns recognition v7 alone. Tables:
   - `video_caption_cue(media_id, track_lang, start_ms, end_ms, text, provenance)`
   - `video_text_span(media_id, start_ms, end_ms, text, l, t, r, b)`
   - `video_text_progress(media_id, kind, resume_ms, model_sha)`

   The database is excluded from backup. A new model sha requeues the video.
5. **Playback.** App-private captions reach the player as an extra `MediaItem.SubtitleConfiguration` in `mediaItemFor()`
   (`viewer/VideoPlayer.kt:1111-1123`). No file is written for this.
6. **Export.**
   - A `.vtt` or `.srt` beside the video is written only on an explicit "Save captions as file" action, through SAF.
   - The action warns that the file travels with the video when shared.
   - It never overwrites an existing file with the same stem. It writes `<stem>.vtt`, which the existing stem rule picks up
     (`SidecarSubtitles.kt:26-38`).
   - `SidecarService` has no UI wired today (`metadata/SidecarService.kt:44-46`). This action is its first user.
7. **Existing sidecars.** `SubtitleParser` reads existing srt and vtt sidecars into the same cue table, so subtitles that are
   already on the device become searchable.

#### 10.3.3 On-screen text (after `:ocr-core` lands)
1. **Sampling.** `SceneChangeSampler` chooses at most 120 frames per video, with at least 1 s between samples, from frame
   signatures. `RetrieverFrameSource` reads them at a 1280 px long edge.
2. **OCR and merging.** OCR runs through `CompositeOcrEngine`. `FrameTextDeduper` merges the same text in the same place across
   frames into one `TimedText` span.
3. **Redaction.** Before indexing, run `IdentityDocumentHeuristics` over the span text and drop matches: Aadhaar numbers,
   addresses on ID cards.
4. **Isolation.** The `isVideo` exclusion is lifted only for the new indexers. `RecognitionIndexer.kt:65` and the other exclusions
   stay.

#### 10.3.4 Search and read-aloud
- **Search.**
  - Search queries the cue and span tables and returns `(mediaId, startMs)`. Results open the video at that time.
  - Whole transcripts are not copied into the in-memory `SearchDocument`, which is per asset and has no position field
    (`GalleryScreen.kt:2567-2598`).
- **Read-aloud.** Reading captions aloud through `Speaker` is optional and off. It conflicts with the product rule "no audio except
  the reel soundtrack" (`services/catalogue/CataloguePolicy.kt:9-14`). It ships only if the owner changes that rule (10.7).

### 10.4 Field app: face and location attendance

**Scope: field techs only.**
- Workers are not tracked (docs/architecture.md:540). Their only face path is Aadhaar face authentication at enrolment through the
  licensed partner (:63; `api/.../identity/AadhaarAuthProvider.kt:11-47`, mock only).
- The Aadhaar face capture and its result are never used in fieldops. Using them for attendance would be a purpose UIDAI did not
  approve.
- The server enforces the scope: face fields are accepted only on `shift_event` rows whose subject is a `field_tech`.

**What exists:**
- **Check-in flow.** `ShiftScreen` picks a site, takes one GPS fix, builds a `ShiftEvent`, signs it with BiometricPrompt, then
  sends or queues it (`apps/field/src/main/kotlin/support/ankita/field/tech/Shift.kt:41-146`).
- **Server checks.** The server verifies the signature, region, replay, the geofence with an accuracy buffer, and integrity flags.
  Flagged events are accepted and flagged (`api/.../fieldops/ShiftService.kt:39-45, :189-196`; `ShiftController.kt:21-22`).
- **No camera.** There is no camera step and no CAMERA permission (`apps/field/src/main/AndroidManifest.xml:5-12`). The manifest
  has `allowBackup="true"` (:16).

**What the face check proves and what it does not.**
- The device decides the face band and signs it.
- `KeystoreSigner` accepts a device PIN as well as a biometric
  (`apps/core-android/.../security/KeystoreSigner.kt:73-76, :129-133`).
- Play Integrity and key attestation are not built (docs/TODO-PRODUCTION.md:61).

So a rooted phone, or anyone who knows the PIN, can send `strong`. The face result is therefore advisory. It deters casual proxy
attendance, but it is never proof of presence. It is never an input to pay, deductions, discipline or performance metrics.
architecture.md:55-57 is amended to say this.

#### 10.4.1 Gate before build
Face attendance is not built until all three of these are done:
1. Play Integrity and key attestation exist (TODO-PRODUCTION.md:61).
2. NGO counsel has signed off on the legal basis, the DPIA records the self-reporting limit, and the model licence decision is in
   DECISIONS.md (10.7).
3. A calibrated `MatchPolicy` exists for the chosen model, with per-subgroup false-reject rates (10.6, step 2).

#### 10.4.2 Enrolment (extends T0, once per device)
1. **Consent.** After `POST /v1/devices/enroll` (§3 T0), show a consent screen in the tech's language. It states:
   - the purpose
   - that the template stays on this phone and is never uploaded
   - that refusing has no effect on pay, review or flags
   - how to withdraw
   - the retention period

   The tap is sent as a signed `staff_consent` row (purpose `attendance_face`). It contains no biometric data. Location consent is
   recorded the same way as `attendance_location`, which makes the existing GPS collection explicit.
2. **Camera permission.** Request CAMERA at runtime. If it is denied, the tech uses the fingerprint/PIN path, which is equal in
   every respect.
3. **Capture.** Run a `LivenessChallenge`, then capture 5 frames that pass `FaceQualityGate`, at varied yaw. The capture screen sets
   `FLAG_SECURE`.
4. **Template.** Embed the frames and keep the mean plus the 5 vectors. Encode them with `TemplateCodec` and store them in
   `KeystoreTemplateVault`, in `noBackupFilesDir`. Add `dataExtractionRules`/`fullBackupContent` entries that exclude the vault, with
   a test.
5. **Wrap the vault key under the device key.** Server-initiated remote wipe (architecture.md:507) or device revocation (A8) then
   destroys it the next time the phone is online.
6. **Discard frames.** Bitmaps are recycled after inference and nothing is written to disk.
7. **Tell the server.** The server learns only `face_enrolled_at` and `face_model` for the device, through a signed device event.

#### 10.4.3 Check-in (changes to `ShiftScreen`, `Shift.kt:41-146`)
1. Pick a site (unchanged, `:50`).
2. Start the GPS fix with `Locator` first, because it can take up to 30 s (`tech/Location.kt:17-37`). Keep `isMock` (`:36`).
3. In parallel, open the front camera and run a 2-step random `LivenessChallenge` with an 8 s timeout.
4. Embed the best frame that passes the quality gate and call `FaceMatcher.bestOf(probe, vault.load(techId))`.
   - On `WEAK` or `NO_MATCH`, offer one retry with exposure guidance, for example "move out of direct sun" or "remove helmet".
   - Then offer the fingerprint/PIN path. Neither outcome blocks check-in.
5. Build the extended `ShiftEvent` and sign it with `signedBody` (`:121`).
6. Send it or queue it.
   - The single `pendingShiftEvent` slot (`:124-128`) becomes a small ordered list, because a retry and an offline period can
     produce more than one event.
   - Face matching works offline, because the template is on the phone.

#### 10.4.4 What the server receives and stores
New optional signed fields. Each one is added to:
- `ALLOWED_FIELDS` (`ShiftService.kt:334`)
- `ShiftEventPayload` (`ShiftDtos.kt:20-32`)
- the client `ShiftEvent` (`apps/api-client/.../signing/PayloadSigning.kt:41-55`)
- `docs/signing.md:10-31`

| Field | Values |
|---|---|
| `face_check` | `match_attempted` \| `fingerprint` \| `supervisor_override` \| `not_enrolled` |
| `face_band` | `strong` \| `probable` \| `weak` \| `no_match` \| absent |
| `liveness` | `passed` \| `failed` \| `timed_out` \| absent |
| `face_model` | first 16 hex characters of the model sha |
| `override_ref` | UUID, only with `supervisor_override` |

- **Never sent:** images, embeddings, raw scores, or a selfie hash. A hash of a face image is biometric-derived and protects nothing.
  TODO-PRODUCTION.md:63 is closed as "won't do". architecture.md:55 and :57 lose the selfie hash and the profile-photo comparison,
  because a server-side reference photo would break :53.
- **Test:** `ALLOWED_FIELDS` contains no image, embedding or score field.
- **Old clients.** A client that omits the fields is accepted unchanged. The server stores `face_check = null` and raises no flag.

**Flags.** The privacy review removes every flag that penalises refusal or failure:
- There is no `face_fallback`, no `face_absent`, and no flag for `weak` or `no_match` on its own.
- Face fields are stored as advisory columns and shown in A2 next to existing flags.
- The only server action is rejection, with 422 and audited as `shift.check_in.rejected`, in two cases:
  - face fields sent after the tech's `staff_consent.withdrawn_at`;
  - face fields sent for a subject that is not a `field_tech`.
- Whether any face-derived flag is allowed at all is an owner decision (10.7, Q4).

#### 10.4.5 Migration (next free number at merge, V84 today)
The last migration is now `V83__oidc_replay_voice_staging.sql`, and Flyway runs without `outOfOrder` (`api/src/main/resources/application.yml:11-16`).
A number far ahead, such as `V90`, would cause later lower numbers to be ignored or to fail validation. Use the next free number when the change merges; today
that is `V84__shift_face_attestation.sql`. The file contains:
- **`shift_event`:** add `face_check`, `face_band`, `liveness`, each with a CHECK on the values above, plus `face_model text`.
- **`device`:** add `face_enrolled_at timestamptz` and `face_model text`.
- **`staff_consent`:**
  - columns: `id`, `tech_id → field_tech`, `purpose` CHECK in (`attendance_face`, `attendance_location`), `notice_version`,
    `given_at`, `withdrawn_at`, `device_id → device`, `sig`, `region_id`;
  - it is a separate table because `consent.worker_id` is NOT NULL and `purpose` is limited by a CHECK
    (`V5__consent_audit_jobs_credentials.sql:3-20`, `V30__enrollment_module.sql:11`).
- **`supervisor_override`:** `id`, `tech_id`, `supervisor_id`, `site_id`, `reason_code`, `valid_until`, `used_by_event`, `region_id`.
- **RLS:** `app.region_visible(region_id)` on all new tables.
- **Grants:** `GRANT SELECT, INSERT` only on `staff_consent`, following the append-only pattern of V10 (`V10__fieldops_shift_events.sql:31-37`).
  Withdrawal is a new row, not an update.
- **Retention:** a retention value for the attestation columns and `staff_consent`, defined in the same change (TODO-PRODUCTION.md:64).

There is no `shift_review` table with a per-tech flag ratio. A per-tech 30-day ratio would be a biometric-derived performance score.

#### 10.4.6 API
- **`POST /v1/fieldops/staff-consent`:** signed by the device key; body has purpose and notice version. Withdrawal uses the same
  endpoint with `withdrawn: true`.
- **`POST /v1/devices/{id}/face-enrolment`:** signed; body `{face_model, enrolled_at}`. A signed `{erased: true}` clears both
  device columns.
- **`POST /v1/admin/shift-overrides`:** supervisor role. Returns a single-use `override_ref`, valid for 30 minutes, bound to tech
  and site, with a reason code.
- **`GET /v1/admin/shifts`:** the existing endpoint (`ShiftController.kt:54-67`) returns the new columns. There is no filter by
  face band.
- **Audit actions:** `staff_consent.given|withdrawn`, `device.face_enrolled|face_erased`, `shift.override_issued|used`. `detail`
  holds codes only, never a band per named tech in exports (`V5:25-43`). Admin views are audited as views (architecture.md:45).

#### 10.4.7 Fallbacks
1. **Fingerprint/PIN.** This is the default route for anyone who has no camera, declined consent, denied the permission, or did not
   match after a retry. It carries `face_check=fingerprint` and raises no flag. It is not visible in any metric.
   - A second signing key with `BIOMETRIC_STRONG` only, without `DEVICE_CREDENTIAL`, can be added later. A fingerprint check-in
     would then prove a biometric was used. That is an owner decision (10.7, Q6).
2. **Supervisor override.** For a phone that cannot sign at all.
   - The supervisor issues a ref on their own device. The tech enters it, and it is signed into the payload.
   - The server checks tech, site, expiry and single use.
   - Every issue and every use is audited.
   - The DPO sees per-supervisor counts in aggregate.
3. **Offline.** Face matching and signing work offline. Override refs need connectivity on the supervisor's side only.

### 10.5 Privacy rules (non-negotiable)

**Biometric data**
- Face templates, embeddings, face images and scores never leave the device. The server receives a band, a liveness code and a model
  id prefix, nothing else (architecture.md:53).
- No selfie hash. No server-side profile-photo comparison. architecture.md:55 and :57 are amended accordingly.
- Face data is stored encrypted only, with a Keystore-held key, and excluded from backup. No module offers a plaintext storage API.
  Fotoz's plaintext `face_descriptor` rows are purged in the release that adds encrypted embeddings.
- No bitmap, embedding or face crop is logged, cached on disk, or attached to crash-recovery or diagnostics reports. Face capture
  screens set `FLAG_SECURE`.

**Scope and use**
- Face attendance is for field techs only. Workers are never enrolled. Aadhaar face captures and results are never reused outside
  enrolment.
- The face result in attendance is advisory. It is never proof of presence, and never an input to pay, deductions, discipline or
  performance metrics.
- Refusing face attendance has no consequences. The fingerprint/PIN route raises no flag, appears in no ratio, and is identical in
  the UI.
- Withdrawing consent erases the template on the device. The server rejects face fields after withdrawal. Device revocation or
  remote wipe destroys the vault key.
- In Fotoz, face grouping is opt-in and off by default. "Forget all face data" removes templates, people and names. Face search runs
  only over the owner's own library on the device. Face data is never written to sidecars.
- The `:face-*` README states the rules: on-device only, no upload API, no identification of people outside the host's own data,
  no use for workers.

**Models and calibration**
- Each shipped model sha has a recorded licence, weights licence, training-data note and counsel approval reference. A JVM test fails
  if any is missing or `unknown`.
- Release is gated on calibration against a consented set that is stratified by skin tone, sex and age, and includes helmet, dust,
  backlight and low-end front camera conditions. The false-reject rate is published per subgroup, with a maximum gap between
  subgroups. False rejects are reported to techs.

**Audio, video and text**
- No `RECORD_AUDIO` in any library manifest. Fotoz captions only from the file's own audio track.
- Fotoz never sends audio, video or transcripts to a server. In the BOCW apps, server speech-to-text (Bhashini through ml-worker)
  needs a consent purpose per audio use, and processor terms for India residency and no training (architecture.md:532).
- Transcripts and video text are app-private by default. A sidecar file is written only on explicit action, with a warning. Video
  OCR text passes through `IdentityDocumentHeuristics` and matches are dropped before indexing.

### 10.6 Build order, and what can be tested without the Android SDK

**Order.**

1. **Gate.**
   - Model licence decision, recorded in DECISIONS.md.
   - An int8 TFLite conversion of the chosen embedder.
   - A benchmark on an Android 8, 2 GB phone: p95 embed latency and peak RSS.

   Nothing else is calibrated or shipped until this is done. Candidates [ext, verify each]:
   - OpenCV Zoo SFace: Apache-2.0 file, MS1M-derived training data, about 10 MB int8.
   - dlib ResNet: released as CC0, trained on scraped data, about 22 MB.
   - MobileFaceNet ports: MS-Celeb weights.
   - InsightFace and EdgeFace models: non-commercial. Excluded.
2. **`:face-core` plus tests.** Port the Fotoz clustering and roster tests first. Add ci.yml and desktop-linux.yml steps in the
   same PR. Write a calibration harness that reads a genuine/impostor embedding CSV and writes FAR and FRR per threshold, per
   subgroup. It produces `MatchPolicy`.
3. **`:face-android`** (detector, aligner, embedder, installer, vault) and **`:face-testkit`**. Merge shared-libs with `--no-ff`.
   Check the pin SHA exists on the remote before any app PR merges.
4. **`:speech-core`, `:media-captions-core`, `:media-captions-android`, `:speech-vosk`.** These are independent of steps 1–3 and can
   run in parallel.
5. **Fotoz people** (10.2): opt-in, multi-slot catalogue with sha, recognition v7 with upgrade tests, viewer face tap, `person:`
   search and chip, "Forget all face data".
6. **Fotoz captions** (10.3.2): user-initiated Vosk, video database, player attach, SAF export.
7. **`:video-text-core` / `:video-text-android`**, after `:ocr-core` from §5. Then Fotoz on-screen text (10.3.3).
8. **BOCW server.** Prerequisites: Play Integrity and key attestation (TODO-PRODUCTION.md:61), and the counsel sign-off. Then:
   - the migration (next free number)
   - `ALLOWED_FIELDS`, DTOs, `docs/signing.md`
   - the consent, enrolment and override endpoints
   - the rejection rules
9. **BOCW client.** Ship this only after both the api and the api-client accept the optional fields:
   - CAMERA permission
   - backup exclusion
   - enrolment screen
   - `ShiftScreen` camera step
   - pending-queue list
   - pin bump
10. **A2 shows the advisory columns. A8 revoke wipes the vault key.**

**Tests that run as plain JVM tests (`./gradlew :<m>:test`, no Android SDK; also in desktop-linux.yml):**
- **`:face-core`:**
  - `FaceMatcherTest`: cosine on fixed vectors, band edges, model-sha mismatch throws.
  - `FaceIndexTest`: nearest-k order, cut-off, LSH recall against brute force on 10k synthetic vectors.
  - `FaceClustererTest` and `PeopleRosterTest`: the ported Fotoz cases, seeded synthetic identities, names surviving re-clustering,
    merge, hide, exclusion, `MIN_UNIQUE_VOTES=3`.
  - `LivenessChallengeTest`: scripted observations for pass, timeout, box jump (face swap), two faces, and a constant replayed
    sequence.
  - `FaceQualityGateTest`.
  - `FaceAlignmentMathTest`: landmark-to-matrix transform against golden matrices.
  - `TemplateCodecTest`: round trip, future version, bad CRC, truncation, foreign sha, golden bytes.
  - `Sha256VerifierTest`: one tampered byte fails.
  - `ManifestLicenceTest`: 64-hex sha, allowlisted weights licence, `trainingDataNote` is not `unknown`, counsel reference present.
  - `MatchPolicyTest`: every manifest entry has a calibrated policy.
  - `checkNoAndroidImports`.
- **`:speech-core`:**
  - `RoutingTranscriberTest`: `allowServer=false` never selects `SERVER`; `LanguageUnavailable` when nothing fits.
- **`:media-captions-core`:**
  - VTT and SRT writer golden files: header, `.` vs `,` milliseconds, times over one hour, escaping, empty track.
  - `SubtitleParser` round trip.
  - `SidecarNaming` against a copy of Fotoz's stem rule (`clip.mp4 → clip.vtt`, `my.trip.mp4 → my.trip.vtt`).
  - `ChunkPlanner`, `TranscriptStitcher`, and `CueShaper` (42 characters, 2 lines, 1–7 s, Devanagari and Telugu graphemes never
    split).
  - `CaptionPipeline` with fakes: resume from `resumeFromMs`, cancellation propagates.
- **`:video-text-core`:**
  - `SceneChangeSamplerTest` with synthetic cuts.
  - `FrameTextDeduperTest`: the same text across 5 frames becomes 1 span; changed text becomes 2 spans; one-character jitter still
    merges.
  - `VideoTextPipeline` with a fake `OcrEngine`.
- **api (JVM, Testcontainers as today):**
  - `ShiftServiceTest`: new fields accepted; unknown fields still 422; old payload accepted with no flag; face fields after
    withdrawal give 422; face fields on a non-tech subject give 422; override single use and expiry.
  - The `ALLOWED_FIELDS` no-biometric-field test.
  - Migration test for RLS and append-only grants.
- **apps/api-client:** `PayloadSigningTest`, canonical JSON with the new fields, kept in step with `docs/signing.md` vectors.

**Needs a device or the Android SDK.** The repo has no androidTest or Robolectric (none in any `*/build.gradle.kts`):
- TFLite parity against reference outputs
- ML Kit detector behaviour
- `MediaCodecPcmSource` decoding
- Keystore vault behaviour after restore
- real-time factor and heat for Vosk

These run as unit tests with hand-written fakes where possible. The rest is measured by hand or in a new `:speech-bench-android` /
`:face-bench-android` until instrumented-test infrastructure is added.

### 10.7 Open questions for the owner

1. **Embedding model and licence.** No candidate has documented, consented training data. Is "Apache-2.0 weights trained on
   MS1M-derived data" (SFace) acceptable to counsel, or the weaker dlib model? Is the ML Kit licence acceptable for an NGO working
   for government?
2. **Calibration data.** Who supplies a consented, stratified test set of Indian faces in site conditions? What false-accept target
   and maximum false-reject gap between subgroups are acceptable?
3. **Legal basis.** Does counsel accept consent, with an equal non-biometric route, as the basis for tech face attendance under
   DPDP? Who signs the DPIA?
4. **Flags.** Should any face-derived result ever raise a flag, for example repeated `no_match` followed by a fallback? This plan
   says no, because a flag penalises refusal or bias.
5. **Integrity first.** Do you agree face attendance waits for Play Integrity and key attestation? Without them the band is
   self-reported.
6. **Second key.** Should the fingerprint route use a `BIOMETRIC_STRONG`-only key, so it proves a biometric rather than a PIN?
7. **Overrides.** Is audit plus aggregate DPO reporting enough for supervisor overrides, or must a second person approve each one?
8. **Liveness.** Is the active challenge (blink or head turn) enough, or is a passive anti-spoof model required against printed
   photos and screen replay? Silent-Face's training data is undocumented.
9. **Fotoz model size.** Is a face model of about 10 MB in the APK acceptable, or must the offline flavour import it? The same
   question applies to 40 MB+ speech models.
10. **Telugu.** If no on-device Telugu speech model is good enough, are Telugu captions dropped from Fotoz? On-screen Telugu text
    waits for `:ocr-tesseract`.
11. **Caption files.** Are app-private captions the default, with sidecar export by explicit action only? Are multi-language files
    (`clip.hi.vtt`) needed? They would need a change to Fotoz's stem rule.
12. **Read-aloud.** Should reading captions aloud override the "no audio except the reel soundtrack" rule
    (`CataloguePolicy.kt:9-14`)?
13. **Workers.** Confirm that face attendance and location tracking never extend to workers (architecture.md:540).

## 11. Semantic and visual search in Fotoz
> Note: §11 was designed in parallel with §10. Where §11 names `SubjectDirectory`, `IdentityClusterer` and `TextHitSource`, those are the contracts §10's `:face-*` and `:media-captions-*` / `:video-text-*` modules must expose; reconcile the names when the first of these modules is built.

Goal: Fotoz answers questions like "pictures of flowers taken in autumn over the years, near Bangalore, possibly including Amma and Bruno" fully on the phone. It must also answer "photos like this one".

Path conventions:
- Fotoz paths are relative to `/home/user/mbaliga/foto-xplorr`.
- `app/…/` means `app/src/main/java/com/fotoxplorr/app/`.
- `core/search/…` means `core/search/src/commonMain/kotlin/com/fotoxplorr/core/search/`.
- Shared-library paths are relative to `/home/user/shared-libraries-asoc`.

People, face clusters, attendance and video captions/OCR (`:face-core`, `:face-android`, `:media-captions-*`) belong to §10 (plan10). This section uses them only through the contracts in 11.2. plan10.md did not exist when this was written, so those contracts are a proposal that §10 must accept or rename before step 8 of 11.9.

Starting point (what exists today):
- **Search is a plain text match.** Each keystroke runs a linear `contains` filter during composition (`app/…/gallery/GalleryScreen.kt:785,800,808` and `:2556-2621`).
  - `SearchDocument` has no place, person, caption or scene-category fields (`core/search/…/SearchDocument.kt:16-58`).
  - `camera:` and `iso:` always match (`SearchDocument.kt:76-84`).
- **Dates and "in".** A date term is one contiguous window (`SearchQuery.kt:100-111`). The word `in` always means a folder (`SearchQuery.kt:41`).
- **Location data exists but only the map uses it.** GPS is indexed (`app/…/spatial/GeoMetadataRepository.kt:271-318`). There are no place names; the bundled basemap has "Bengaluru" but not "Bangalore" (`scripts/gen_basemap.py:35-40`).
- **Embeddings are image-to-image only.** The single embedder is MobileNetV3, and every query reads all vectors again (`app/…/services/ModelCatalogue.kt:62-77`, `app/…/ai/EmbeddingRepository.kt:107-147`).
- **Model hashes are recorded, not checked.** The model SHA-256 is written down but never compared with a pinned value (`app/…/ai/LocalModelManager.kt:104-112`).
- **Built but not shown.** The chips UI and the suggestion engine exist but are not wired in (`app/…/search/SearchChips.kt:60`, `core/search/…/SearchSuggestions.kt:11-40`).
- **Computed but not searched.** Captions and scene categories are computed and never searched (`app/…/recognition/FaceClustering.kt:163-190`).

Design choice. This section starts from the low-end-first, ship-in-steps design: every step is useful without a vision-language model (VLM). On top of that it takes:
- the reuse-first rule that Fotoz's pure KMP grammar stays in `core/search` behind resolver interfaces;
- the quality-first design's year grouping, its use of the time zone of the nearest place, and a multilingual tier for later.

The default model is one size up from the smallest candidate, because the smallest one is too weak for the example query.

### 11.1 What the user can ask

The user types or speaks one sentence. Fotoz turns it into chips, which the user can edit, and nothing is hidden: every chip says exactly what it filters or boosts. Six examples follow, with how each is parsed.

1. "pictures of flowers taken in autumn over the years, near Bangalore, possibly including Amma and Bruno"
   - Stopwords remove "pictures of" and "taken".
   - "flowers" becomes a semantic term. It also adds a lexical signal on `label:flower` and the FLORA scene category.
   - "autumn" becomes a recurring season window.
     - For a photo inside India it means October to November.
     - For a photo in the southern hemisphere it means March to May.
     - Otherwise it means September to November.
     - The chip reads "Autumn · India Oct–Nov ▾".
   - "over the years" removes any year limit and groups the results by year.
   - "near Bangalore" resolves through the gazetteer alias to Bengaluru. It becomes a place term with a 35 km radius.
   - "possibly including" applies to the whole list that follows. Amma (a person) and Bruno (a named pet) both become boosts, not filters.

2. "dogs on the beach in Goa with Bruno"
   - "Goa" is both a gazetteer region (an admin1 area) and, on this phone, a folder name. The planner uses the place reading: Goa becomes a region term.
   - The folder reading is offered as an ALTERNATIVE suggestion ("Folder 'Goa' instead?").
   - "with Bruno" makes Bruno a required pet.
   - "dogs on the beach" becomes semantic text, plus lexical signals on `label:dog` and `label:beach`.

3. "rangoli during Diwali every year"
   - "Diwali" is a festival. It resolves through the bundled festival date table to a different window each year: the festival's dates ±2 days.
   - "every year" removes any year limit.
   - "rangoli" is semantic text only, because ML Kit has no such label. The "Why this result" sheet says the match is semantic only.

4. "photos like this one but in winter" (sent from the viewer's "Search like this" action)
   - The current photo becomes a like-image term.
   - "winter" becomes a recurring season window: December to February for an Indian or northern-hemisphere photo, June to August for a southern-hemisphere one.
   - "but" is a stopword.

5. "Amma and Appa at Lalbagh in the 2019 monsoon"
   - "Amma and Appa" have no mode word in front of them, so both are required.
   - "Lalbagh" is a landmark (a park) from the India landmark layer of the gazetteer. It becomes a place term with a 1 km radius taken from its feature class.
   - "2019 monsoon" becomes the recurring window June to September, limited to the year 2019.

6. "ಹೂವು near Mysuru -screenshot"
   - "Mysuru" resolves to a place term with a 20 km radius.
   - "-screenshot" is the existing negation and excludes the screenshot category.
   - "ಹೂವು" (Kannada for flower) is sent to the semantic term.
     - On the default English-only tier, the planner first tries the small multilingual lexicon. It maps "ಹೂವು", "hoovu" and "phool" to "flower".
     - If a word is not in the lexicon and the tier is English-only, the chip is marked "text match only". The word then searches captions and OCR, and is not sent to the VLM.

### 11.2 Shared modules and interfaces

Rules for these modules:
- They live in `shared-libraries-asoc`, group `com.asystemofcells`.
- `*-core` modules are pure JVM, use `checkNoAndroidImports`, and have no network, Hyle or Compose.
- Android modules have minSdk 24.
- There are four new modules. Vector and planner code share one core so the module count stays small.

| Module | Kind | Contents |
|---|---|---|
| `:geo-core` | pure JVM | Gazetteer binary codec and lookup, aliases, forward geocode, reverse geocode (nearest place, admin1, country, IANA zone id), radius policy, haversine, bounding box. No polygons. |
| `:calendar-core` | pure JVM | `SeasonCalendar` profiles (NORTH, SOUTH, INDIA), `RecurringWindow`, festival table (1990–2040, per-year dates, region scope), local-date resolution. Kept apart from the gazetteer so `search-core` can use it later. |
| `:semantic-search-core` | pure JVM | `QueryPlan`, `RulePlanner`, CLIP BPE tokenizer, `FlatInt8Index`, reciprocal rank fusion, `Explanation` adapter, `IdentityClusterer` (only if §10 does not supply one). |
| `:vlm-embed-android` | Android | LiteRT image and text encoders (both towers on one runtime), bitmap preprocessing, memory policy, MediaPipe ObjectDetector wrapper for pet boxes, Keystore `VectorCipher`. |

Ownership and time APIs:
- **Fotoz-only code.** The grammar stays in Fotoz's `core/search` (KMP, jvm target, `core/search/build.gradle.kts:3-14`). New terms and resolver interfaces are added there. The app implements the resolvers with the JVM-only shared cores, so the shared libraries never need the KMP plugin. The adapters live in `app/…/search/semantic/`.
- **java.time.** The shared cores use `java.time`. Fotoz is minSdk 26 (`app/build.gradle.kts:19`), so it needs nothing extra. Any shared-library consumer below API 26 must turn on `coreLibraryDesugaring`, and the module README says so.

New terms in Fotoz `core/search` (pure KMP):

```kotlin
sealed interface Term {
  data class Recurring(val months: Set<Int>, val festival: String? = null, val years: IntRange? = null,
                       val profile: String, val label: String) : Term
  data class Near(val lat: Double, val lon: Double, val radiusKm: Double, val placeId: Long, val label: String) : Term
  data class InRegion(val countryCode: String, val admin1: String?, val label: String) : Term
  data class Subject(val ids: Set<String>, val kind: SubjectKind, val mode: Mode /* REQUIRE, BOOST, EXCLUDE */) : Term
  data class Semantic(val text: String, val textOnly: Boolean) : Term
  data class LikeImage(val mediaId: Long) : Term
}
interface PlaceResolver  { fun resolve(phrase: String): List<PlaceHit> }
interface SeasonResolver { fun resolve(word: String, ctx: SeasonContext): Term.Recurring? }
interface SubjectResolver { fun resolve(name: String): Set<String> } // all clusters sharing a roster name
```

Shared contracts. These are the one set of names proposed to §10; it replaces the three different names used in the drafts.

```kotlin
// Read side. §10 :face-core implements it for PERSON; this plan implements it for PET.
interface SubjectDirectory {
  fun subjects(): List<SubjectCard>            // id, kind, displayName, coverMediaId, hidden
  fun mediaIds(subjectId: String): LongArray
  fun forget(subjectId: String)                // one-transaction delete cascade, see 11.8
}
// Cluster side. Owned by §10 if it is generic; otherwise extracted into :semantic-search-core.
interface IdentityClusterer<V> {
  fun assign(v: V, species: String?): Assignment // named, unsorted or new
  fun merge(a: String, b: String); fun split(id: String, members: LongArray)
  fun exclude(id: String, mediaId: Long)        // "not this pet/person"
}
interface TextHitSource { fun hits(query: String, among: LongArray): Map<Long, Float> } // OCR, captions, §10 video captions
// :semantic-search-core
data class QueryPlan(val terms: List<Term>, val chips: List<PlanChip>, val suggestions: List<Suggestion>, val groupByYear: Boolean)
interface QueryPlanner { fun plan(text: String, ctx: PlanContext): QueryPlan }   // RulePlanner now, LLM later
class FlatInt8Index(dim: Int) { fun upsert(id: Long, v: ByteArray); fun remove(id: Long)
  fun topK(q: ByteArray, k: Int, among: LongArray? = null): List<Hit> }
fun fuseRrf(lists: Map<Source, List<Long>>, boostCount: Map<Long, Int>, k: Int = 60): List<Ranked>
// :geo-core
data class Place(val id: Long, val name: String, val lat: Double, val lon: Double, val featureClass: Char,
                 val admin1: String, val cc: String, val pop: Int, val zoneId: String)
interface Gazetteer { fun lookup(phrase: String): List<Place>; fun nearest(lat: Double, lon: Double): Place? }
// :vlm-embed-android
interface ImageEncoder : AutoCloseable { val modelPairId: String; val dim: Int; fun encode(batch: List<Bitmap>): List<ByteArray> }
interface TextEncoder  : AutoCloseable { val modelPairId: String; fun encode(text: String): ByteArray }
```

`Ranked` carries a list of reasons. It maps onto the shared `Explanation` (`search-core/src/main/kotlin/com/asystemofcells/search/Model.kt:231`).

### 11.3 Models and licences

Licences follow the model cards. Each one must be re-read from a pinned revision and recorded as verified or unverified in `docs/MODEL_LICENSES.md` (its convention is at `:13-18`). That file also gets a dataset-provenance column, because the weight licence alone does not say what the model was trained on. Every new file needs a row, or `scripts/verify-governance-docs.sh` fails CI (`MODEL_LICENSES.md:4-10`).

Latency is an estimate for a 3–4 GB phone with a Helio G85 or Snapdragon 680 class chip, running XNNPACK on 4 threads. Step 0 replaces these numbers with measurements.

| Use | Model | Weights licence | Training data (provenance row) | int8 size | Est. per image | Status |
|---|---|---|---|---|---|---|
| Text↔image, tier S (default on every phone) | TinyCLIP ViT-39M/16 + Text-19M (Microsoft) | MIT | Distilled from OpenCLIP; YFCC/LAION per the card | ~60 MB | 120–200 ms | Default |
| Tier M (default at ≥6 GB RAM, opt-in at ≥4 GB) | OpenCLIP ViT-B/32 `laion2b_s34b_b79k` | MIT | LAION-2B (known content issues, noted) | ~155 MB | 300–500 ms | Opt-in |
| Tier L (later, opt-in at ≥8 GB RAM) | SigLIP 2 B/16-256 multilingual (Google) | Apache-2.0 | WebLI | ~380 MB | 0.9–1.5 s | After bake-off; needs SentencePiece |
| Benchmark floor only | TinyCLIP ViT-8M/16 + Text-3M | MIT | YFCC-15M | ~12 MB | 30–50 ms | Not default (about 41% IN-1k zero-shot) |
| Pet boxes | EfficientDet-Lite0 (MediaPipe ObjectDetector, existing `tasks-vision:0.10.35`, `app/build.gradle.kts:291`) | Apache-2.0 | COCO (annotations CC-BY 4.0) | ~4.4 MB | 40–80 ms, pet photos only | Step 7 |
| Pet re-ID (optional slot) | DINOv2 ViT-S/14 | Apache-2.0 | LVD-142M | ~22 MB | 80–150 ms per crop | Only if step 7 shows VLM crops cluster poorly |
| Gazetteer | GeoNames `cities15000` worldwide, `cities1000` for IN, IN features of class S/L/T/H filtered by importance, `alternateNamesV2` (en/hi/kn/ta/te/ml), `admin1CodesASCII`, plus a small hand-made alias table ("blr", "Bombay") | CC-BY 4.0 (attribution in About and in the licence row) | GeoNames snapshot, pinned by date and SHA-256 in the generator | ~2 MB | n/a | Step 2 |
| Multilingual lexicon | Hand-made list of common Kannada, Hindi, Tamil, Telugu and Malayalam words (flower, temple, wedding and similar) | Project's own | n/a | <50 KB | n/a | Step 4 |

Rejected or held back:
- **MobileCLIP and MobileCLIP2 (Apple):** research-use terms.
- **jina-clip v1/v2:** CC-BY-NC.
- **nomic-embed-vision v1.5:** the drafts disagree on its licence, so it waits until a pinned revision is checked.
- **The Nooz LLM catalogue:** not used for search now.

Runtime rules:
- **One runtime.** Both towers run on the LiteRT Interpreter: one runtime and one preprocessing path, using the CLIP mean and std. Exports are made with ai-edge-torch and pass the existing `TFL3` check (`LocalModelManager.kt:172-181`).
- **Model pairs.** Image and text towers ship as one model pack under one `modelPairId`, so their vectors can never be mixed.
- **Catalogue fixes come before any new model.**
  - `ModelSpec` gains a pinned SHA-256, and installs fail closed when it does not match. Today the hash is only recorded and read back (`LocalModelManager.kt:104-112`).
  - `LocalModelManager` becomes multi-slot (today there is one `MODEL_FILE_NAME`, `:206`).
  - The Offline flavor installs a pack by importing a file. The Connect flavor downloads it on a tap, with the existing metered-network prompt.

### 11.4 Index and background work

Storage (`fotoz-vectors.db`, `core/db/…/entity/Embedding.kt:21-31`):
- **New columns.** Add `kind` (IMAGE, VIDEO_FRAME, PET_CROP), `crop_id`, the box as `bx, by, bw, bh`, and `frame_ms` (default -1).
  - `model_sha` keeps meaning only the pinned hash of a real model.
  - The `x, y` columns keep their meaning: the similarity layout.
- **No plaintext leak.** New rows store `signature = 0` and `x = y = null`, because a plaintext LSH signature or layout would leak similarity structure next to encrypted vectors. Those columns stay only on MobileNet rows until MobileNet is retired.
- **Encryption.** Each vector BLOB is AES-GCM encrypted with a key wrapped by the Android Keystore. The database is already excluded from backups.
- **Decrypt cost.** Step 5 measures decrypting about 22k blobs. If it takes more than 1 s on the 3 GB reference phone, the fallback is to also keep one encrypted slab cache file, written after indexing and deleted whenever the table changes.
- **Delete sweeps.** The vectors database has no foreign keys, so the `MediaIndexer` full-pass sweep also deletes embeddings.

Query-time index:
- **One flat slab.** At the first search, the vectors of the active model pair are decrypted once into one contiguous `ByteArray` plus an id array. Size: 22k × 512 B ≈ 11 MB. This replaces the `readAll` on every query (`EmbeddingRepository.kt:111`).
- **Updates and speed.** Changes are applied as deltas. Scoring is an exact int8 dot product over the hard-filter survivors: about 20–60 ms for 22k vectors in Kotlin.
- **No ANN graph.** There is no HNSW or other graph below about 150k vectors, so no derived graph file has to be encrypted, invalidated or wiped. The LSH prefilter is kept only for libraries above 50k.
- **Text tower lifetime.** The text tower loads when search opens and unloads after 60 s idle or on `onTrimMemory`.
- **Query vector cache.** An LRU of 64 entries, memory-only. It is cleared when query history is cleared.

The `SemanticIndexer` stage:
- **Where it runs.** It is added to `LibraryBackgroundWork.runPendingWork` after `RecognitionIndexer` and before `AutoCurationPass` (`app/…/LibraryBackgroundWork.kt:43-114`). It runs on the existing JobScheduler job (`app/…/background/BackgroundScheduler.kt:107-121`).
- **Order and keys.** Newest photos first. Work is keyed on `(asset_id, model_sha, revision)`.
- **Decode and batch size.** Each photo is decoded once at 256 px with `inSampleSize`, then fit-cropped to 224. Batches are 8 photos on `isLowRamDevice` phones and 32 otherwise.
- **Budgets.**
  - Each job stops after 8 minutes. It checks for cancellation between batches, as the existing work does (`LibraryBackgroundWork.kt:83-91`).
  - It backs off when `PowerManager` thermal status is MODERATE or higher (API 29+).
  - A backfill of more than 2k photos runs only while charging. New photos run on battery-not-low.
  - At tier S, about 22k × 0.2 s means roughly 1.5–2 h of charging spread over nights. Tier M takes about 2–3 h.
- **Never index protected photos.** Locked folders are skipped using `PrivateFolderStore.observeLockedFolders()`, the same source `AutoCurationPass` uses (`LibraryBackgroundWork.kt:81`, `app/…/curate/AutoCurationPass.kt:66-75`). Sensitive and archived ids are also excluded, as the gallery visibility filter does. If a folder is locked later, its vectors are deleted.
- **Video.** Video keyframes are taken from `VideoMomentIndexer` moments as `kind = VIDEO_FRAME`.
- **Progress.** Settings shows "Smart search ready for 12,400 / 22,034", the storage used, and a "Remove index" button.

Per-photo place and time (Fotoz schema, next to `geo`):
- **New `geo_place` table.** One row per located photo, computed once: `place_id`, `admin1`, `cc`, `zone_id`, `utc_offset_min`, `date_source` (EXIF_OFFSET, PLACE_ZONE or DEVICE_ZONE), `local_month_day`.
- **EXIF in the same pass.** The EXIF pass `GeoMetadataRepository` already makes (`:271-294`) also reads `OffsetTimeOriginal`, the camera make and model, and ISO. That makes `camera:` and `iso:` real instead of always-true.

Model upgrade:
- A new model pair indexes in the background next to the old one, and queries keep using the old pair.
- The switch happens when the new pair covers 95% of indexable photos. Then the old rows are deleted.
- MobileNet "similar photos" moves to the VLM image tower at that point, and MobileNet is retired.

### 11.5 Query planner

The `RulePlanner` wraps the existing `parseSearchQuery` (`SearchQuery.kt:164`); it does not replace it. It runs off the main thread and produces one `QueryPlan`. The passes run in this order.

1. **Normalise.** Lowercase the text and apply the existing stopwords (`SearchQuery.kt:130-150`). Explicit `field:value`, `-x`, `not` and `or` keep today's meaning.

2. **Entities (people and pets).** Names are matched longest-first against the `SubjectDirectory` roster.
   - **Many clusters, one name.** One name resolves to every cluster with that roster name. The current face descriptors split one person into several clusters (`app/…/recognition/FaceDescriptorBuilder.kt:12-30`), so taking the union keeps recall until §10's `:face-core` arrives.
   - **Mode words and their scope.** A mode word applies to the whole conjunction list after it, up to the next mode word or the end of the clause.
     - "with A and B": both required.
     - "possibly including A and B": both boosted.
     - "with A and possibly B": A required, B boosted.
     - "without A": A excluded.
   - **No mode word.** A bare list of names is required.
   - **Unknown names.** A name not in the roster becomes a "Pick a person…" suggestion and is also kept as caption text.

3. **Time.**
   - **Existing phrases.** "august 2025", "last month" and `after:`/`before:` are kept (`SearchQuery.kt:315-456`).
   - **Season words** (autumn/fall, winter, spring, summer, monsoon) become recurring windows. The profile is chosen per photo:
     1. the country from `geo_place` (IN gives INDIA);
     2. otherwise the hemisphere from latitude;
     3. otherwise the country of the query's place term;
     4. otherwise the device locale.
   - **Season months by profile:**
     - **NORTH:** autumn is Sep–Nov.
     - **SOUTH:** the northern months flipped, so autumn is Mar–May.
     - **INDIA:** winter is Dec–Feb, summer is Mar–May, monsoon is Jun–Sep, and autumn (post-monsoon, sharad) is Oct–Nov.
   - **India autumn choice.** India autumn starts in October so it does not overlap monsoon. The chip offers Sep–Nov and the IMD reading Oct–Dec as one-tap alternatives. A query that names both monsoon and autumn means the union of the two windows.
   - **Festivals** (Diwali, Dasara, Ganesh Chaturthi, Onam, Ugadi, Pongal, Holi, Christmas, Eid al-Fitr):
     - They come from the per-year date table in `:calendar-core`, as each year's dates ±2 days.
     - Dates come from published calendars and are checked against a second source for each year.
     - Region-scoped festivals (Onam: Kerala; Dasara: also Mysuru) only boost photos inside that region; they do not filter. Elsewhere they apply by date alone.
   - **Year ranges.** "over the years", "every year" and a bare season mean no year limit, and the results are grouped by year. "autumn 2023" and "2019 monsoon" limit to that year. "since 2019" sets the lower year bound.
   - **Local date** comes from, in order: EXIF `OffsetTimeOriginal`; then the `zone_id` of the nearest gazetteer place to the photo's GPS (GeoNames carries the zone, so no tz-boundary file is needed); then the device zone. The date source shows in "Why this result". Month boundaries use this local date.

4. **Place.** The trigger words are near, around, in, at and from. "within N km of X" overrides the radius.
   - **Matching.** Text after a trigger word is matched as n-grams, longest first, against names, alternate names, aliases and admin1 names.
   - **Radius from what was matched:**
     - city of 5M or more: 35 km;
     - city of 1M or more: 20 km;
     - town: 10 km;
     - landmark (class S/L/T/H): 1–3 km by feature type.
   - **Regions.** An admin1 or country name becomes `InRegion`, which matches against the cached `admin1`/`cc` of each photo.
   - **What "in X" means**, decided in this order:
     1. person or pet;
     2. season or festival;
     3. gazetteer;
     4. an existing folder name;
     5. semantic text.
   - **Overrides.** An explicit `folder:` always wins. Every reading that lost is offered as an ALTERNATIVE suggestion (`SearchSuggestions.kt:11-40`).
   - **Photos without GPS.** WhatsApp images, received files and redacted photos have no location.
     - A place term is a hard filter only on photos that have a location.
     - If more than 30% of the photos that pass the other filters have no location, a chip says "1,240 photos without location not checked" and offers "include as weaker matches".
     - **Inferred location is opt-in and off by default.** When the user turns it on in settings, a photo without GPS can borrow the location of a located photo taken within ±3 h. The inference stays in memory and in `geo_place` with `inferred = 1`. It is never written to EXIF, sidecars or exports (export already strips GPS, `MetadataEdit.kt:167-232`). It is shown as "location inferred".

5. **Semantic remainder.**
   - **What is left.** The remaining content words become `Semantic`, sent to the encoder as "a photo of {text}".
   - **Lexical signals.** Words that match an ML Kit label or a scene category also add a `label:` / `is:` signal. That signal is used for ranking, and it is what the search uses before the VLM index is ready.
   - **Other languages.** Non-English words go through the multilingual lexicon first. On an English-only tier, an unmatched word is marked `textOnly` (see 11.1, example 6).

6. **LLM rewrite, later and optional.** A small on-device LLM may rewrite the sentence into the same `QueryPlan` JSON. The output is validated against the schema and shown as chips, and any failure falls back to the rules.

Golden tests:
- Every example in 11.1.
- "possibly including A and B" (both boosted).
- "in Goa" with a folder named Goa.
- "in autumn" never becoming a folder.
- monsoon + autumn.
- A photo at 23:30 on 31 August in a different zone from the device.
- Diwali in 2019 and in 2024.
- Bangalore, Bengaluru, ಬೆಂಗಳೂರು and "blr" resolving to one place.
- Lalbagh and Nandi Hills.
- The antimeridian.

### 11.6 Ranking

1. **Hard filters**, as bitsets over in-memory metadata: date windows, `Recurring`, `Near` (bounding box, then haversine over `GeoIndexState.metadataById`), `InRegion`, scope (`BrowserRoute`), type and `is:`, required subjects, and every negation.
2. **Ranked lists**, computed only over the photos that survive the filters:
   - **V:** cosine to the text vector, or to the image vector for `LikeImage`.
   - **L:** labels, tags, scene categories, captions (`captionsByMedia`), OCR, and §10 video captions through `TextHitSource`.
   - **Machine concept tags** from step 10 are left out of L whenever V is present, so one model's mistakes are not counted twice.
3. **Fusion.** Reciprocal rank fusion, `Σ w_i / (60 + rank_i)`, with every `w_i` set to 1 at first. Then:
   - multiply by `(1 + 0.15 × matched boosted subjects)`, capped at ×1.3;
   - multiply by `(1 + 0.1 × in-region festival match)`;
   - add a recency tie-break of at most 0.001.
   - Multipliers keep a "maybe" person from beating a much better match, because the boost scales with the photo's own score.
4. **Cut-off for VLM-only hits.**
   - A hit that appears only in V is kept only if its cosine is above the floor calibrated for that model on the golden set, stored in the model pack's manifest.
   - When more than 200 photos survive the filters, the hit must also beat the query's own μ + 1.5σ.
   - When the filtered set is small (200 photos or fewer), only the model floor applies, so a tight query like "autumn flowers near Bengaluru" keeps its true hits.
   - Weaker hits go behind "Show weaker matches".
   - An empty result shows WIDEN suggestions, such as "widen to 50 km" or "drop autumn".
5. **Partial index coverage.** While the index does not cover the whole library, each year group shows its coverage ("semantic index covers 62% of 2019"). Older years are then not silently ranked below newer ones.
6. **Explanations.** Every result carries its reasons, for example "flowers (semantic 0.31) · label flower · Oct 2022, autumn (India), EXIF time · 12 km from Bengaluru · Bruno".

### 11.7 Fotoz UI

- **Search bar.** It keeps `SearchFab` (`app/…/hyle/SearchFab.kt:36`). The placeholder becomes "Try: flowers in autumn near Bengaluru with Amma".
- **Off the main thread.** Planning and ranking run on `Dispatchers.Default` with a 200 ms debounce. They replace the filter that runs during composition (`GalleryScreen.kt:785-808`). The old lexical path stays as the fallback when no model pack is installed.
- **Chips.** The existing `SearchQueryChips` (`SearchChips.kt:60`) is wired to `QueryPlan.chips`. Each chip opens an editor:
  - **Season:** month range, "every year", and the profile switch (India Oct–Nov / Sep–Nov / IMD Oct–Dec).
  - **Festival:** a ±days stepper.
  - **Place:** a radius slider on a mini map using the offline basemap, plus "all of Karnataka".
  - **Person/pet:** must / maybe / exclude.
  - **Semantic:** shows "text match only" when it applies.
- **People and pets picker.** "+ Person/pet" opens a sheet of `SubjectDirectory` covers, using the `PeoplePane` tiles. The pane is renamed "People & pets". One tap adds "maybe", a second tap makes it "must".
- **Results.** They are grouped by year whenever the plan has a recurring term or "over the years".
- **Visual query.** The viewer has "Search like this", which can be combined with text. The share sheet has "Search with this photo". The existing "Similar" action is kept.
- **Why this result.** A long-press opens the reasons from 11.6, including the date source and "location inferred".
- **Index status.** A banner shows "Smart search ready for N / M" while indexing. Lexical results still appear, so the search is never a dead end. With no pack installed, a one-line "Install smart search (60 MB)" prompt appears.

### 11.8 Privacy rules

1. **No network in search.** Search, planning, encoding and indexing use no network. The modules involved contain no network code. The Offline flavor has none at all (`app/…/services/catalogue/CatalogueStore.kt:17-19`).
2. **Downloads.** Model packs and the gazetteer are the only downloads, and only in the Connect flavor, on a tap. Each has a pinned SHA-256 and fails closed on a mismatch. The gazetteer ships bundled in both flavors.
3. **Encryption and storage.**
   - Vectors are AES-GCM encrypted under a Keystore-wrapped key and decrypted only into memory.
   - Query text vectors are never stored on disk.
   - New rows carry no plaintext signature or layout columns.
   - Everything stays out of backups.
4. **Protected folders.** Locked folders, sensitive photos and archived photos are never embedded, detected or tagged. Locking a folder deletes its vectors, crops and derived labels.
5. **Deleting a person or pet.**
   - `SubjectDirectory.forget` removes, in one transaction: clusters, face or crop vectors, centroids, seed crops, the name, derived machine labels, and saved searches that mention the subject.
   - The face side is owned by §10. Pets are owned here.
   - Deleting a photo cascades by `asset_id`.
6. **Inferred locations.** Off by default. Never written to EXIF, sidecars or exports. Always labelled.
7. **Zero-shot concept tags (step 10).**
   - They come only from a reviewed allowlist of about 300 non-sensitive concepts and go through `AutoAnnotator` (never overwriting a human caption, `app/…/curate/AutoAnnotator.kt:67`).
   - They respect `AutoTagger`'s privacy exclusions (`app/…/curate/AutoTagger.kt:8-71`), and those exclusions are re-checked for open-vocabulary concepts.
   - They stay out of sidecars and exports unless the user promotes them to tags.
8. **Query history.** Off by default. It can be cleared, and clearing it also clears the text-vector LRU.
9. **Pet naming.** Pets are named only by the user and are never auto-named. Low-margin matches ask "Is this Bruno?".

### 11.9 Build order

Each step can ship and be reverted on its own. "JVM" means testable with `./gradlew test` and no Android SDK.

0. **Benchmark gate.**
   - Add an `EmbedderAdapter` to `:modelbench`. Its `EngineAdapter` is LLM-shaped (`loadModel`, `processPrompt`, `generateTokens`; `modelbench/src/main/kotlin/com/asystemofcells/modelbench/EngineAdapter.kt:12-41`), so encoders need their own adapter.
   - Convert TinyCLIP 39M/19M, 8M/3M and OpenCLIP B/32 to int8 and fp16.
   - Measure latency, RSS and thermals on 3 GB and 4 GB reference phones.
   - Measure recall@20 on a 200-query personal golden set that never leaves the device.
   - Fix the tiers, the per-model floors and the pinned SHA-256 values.
   - JVM: the adapter interface and the report format. The device runs need the Android SDK.
1. **Hygiene, no models.**
   - Pinned-hash checks and a multi-slot `ModelCatalogue`.
   - Move search off the main thread with the debounce.
   - Add captions, scene categories, `person:` and EXIF camera/ISO to `SearchDocument`.
   - Wire up `SearchQueryChips` and the suggestions.
   - JVM: `core/search` matcher and grammar tests, and the hash-check logic once it is extracted to a pure function.
2. **Place.**
   - `:geo-core`, plus the gazetteer generator (pinned GeoNames snapshot and SHA) and its licence rows.
   - The `geo_place` table and the `Near`/`InRegion` terms.
   - The "in X" order.
   - JVM: the whole of `:geo-core` (aliases, radius policy, haversine and antimeridian, reverse geocode, zone id) and the planner's place rules.
3. **Season and festivals.**
   - `:calendar-core`, `Term.Recurring`, the local-date resolution, and the season chips.
   - JVM: everything. That covers the profiles, the hemisphere flip, the India choices, monsoon ∪ autumn, 29 February, the festival table across years, and local-date boundaries.
4. **Planner.**
   - `:semantic-search-core` `RulePlanner`, the multilingual lexicon, mode-word scope, people chips, and the non-VLM "Why this result".
   - At this point "flowers in autumn near Bangalore with Amma" already works through ML Kit labels and FLORA.
   - JVM: the planner golden tests from 11.5 and RRF ordering with boosts.
5. **Vector index.**
   - `FlatInt8Index` replaces the `readAll` on every query. MobileNet "similar" moves onto it.
   - `VectorCipher`, the new columns, and new rows with no plaintext signature.
   - Measure decryption time.
   - JVM: int8 top-K against fp32 brute force (recall@10 = 1.0 for exact flat), delta updates, slab layout. The cipher and Room migration need the Android SDK or Robolectric.
6. **VLM search.**
   - `:vlm-embed-android` at tier S, with `SemanticIndexer`, its budgets, and the locked-folder skip.
   - Text→image and image→image search, the cut-off rules, year coverage, and the model-upgrade switch.
   - JVM: the CLIP BPE tokenizer against golden token ids, the cut-off logic and the switch-over rule. The encoders need the Android SDK.
7. **Pets.**
   - The EfficientDet detector, gated on `PetClassifier` and FAUNA (`app/…/recognition/PetClassifier.kt:20-33`, `SceneClassifier.kt:108-120`).
   - Crop embeddings from the VLM tower, `IdentityClusterer` per species, naming, and `pet:` terms.
   - If clustering on the golden pets is poor, add the optional DINOv2 slot.
   - JVM: clusterer threshold monotonicity, merge/split/exclude, and assignment margins.
8. **§10 integration.**
   - `SubjectDirectory` and `forget` from `:face-core` replace the `PeopleRoster` adapter (`app/…/recognition/PeopleRoster.kt:27,53`).
   - A `TextHitSource` is added for `:media-captions-*`.
   - JVM: contract tests using fakes.
9. **UI polish.** Chip editors, the picker, year grouping and the why sheet. Testable only on Android.
10. **Zero-shot concept tags.** Through `AutoAnnotator`/`AutoTagger`, with the allowlist. JVM: the allowlist and the rules for when L is skipped.
11. **Later.**
    - Tier M and L packs and SigLIP 2 multilingual.
    - An optional LLM planner behind `QueryPlanner`.
    - Weights in `fuseRrf` tuned per source.

### 11.10 Open questions

1. **§10 contract.** Will §10 accept `SubjectDirectory` and `IdentityClusterer` as named here, and will it own the clusterer? If it keeps the clusterer face-specific, it moves into `:semantic-search-core`.
2. **Licences to verify.** The TinyCLIP 39M/19M training-data provenance, and the nomic-embed-vision v1.5 licence. Both must be checked against pinned revisions before `MODEL_LICENSES.md` can say "verified".
3. **India autumn default.** Oct–Nov is the default to avoid overlapping monsoon. Does the owner prefer Sep–Nov, as in common usage?
4. **Festival source.** Which source of festival dates is acceptable for licence and accuracy, and who checks the table each year?
5. **Inferred locations.** Should they ever be offered when a folder has location deliberately stripped, or should such folders be excluded automatically?
6. **Decrypt cost.** Is decrypting rows one by one fast enough on 3 GB phones, or is the encrypted slab file needed (step 5 measures this)?
7. **Landmark layer size.** How many GeoNames S/L/T/H features for India fit in the ~2 MB budget, and should other countries get a landmark layer?
8. **Multilingual tier.** Should a multilingual text tier (SigLIP 2) come earlier for Kannada and Hindi queries, given its ~380 MB size?
9. **LLM planner.** Should the optional LLM planner reuse the Nooz catalogue's local model, which is list-only today (`CataloguePolicy.RUNNABLE_KINDS = emptySet()`)?
10. **Gazetteer updates.** Should the gazetteer ever update on its own in the Connect flavor, or only with app releases?
