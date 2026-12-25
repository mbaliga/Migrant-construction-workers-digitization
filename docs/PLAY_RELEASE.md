# Publishing the Android apps on Google Play

Two apps are built from `apps/` (see docs/APPS_PLAN.md):

| App | Package | Who installs it | How it is distributed |
|---|---|---|---|
| Worker | `support.ankita.worker` | Construction workers | Public Play listing (en / te / hi) |
| Field | `support.ankita.field` | NGO field techs and admins | **Private app**: managed Google Play for the NGO's organisation, or a closed testing track with an email list. Never listed publicly. |

CI (`.github/workflows/android.yml`) builds both apps on every change: unit tests, lint, debug APKs and an unsigned
release bundle. It needs no secrets. Signed releases go through `.github/workflows/android-release.yml`, which you run
by hand. It runs only after the one-time steps below are done.

> **Production is blocked** until (1) the backend is deployed at `https://api.ankita.support` with the endpoints the
> apps call, and (2) the NGO's DPDP review has signed off on the privacy policy, consent text and data-safety answers.
> Until then use the **internal** and **closed** tracks only. The `play-production` environment (below) enforces this
> with a human approval step.

## 1. One-time setup in Play Console

1. **Developer account.** Create a Google Play developer account as an **organisation** (the NGO), not a personal
   account. Organisation accounts need a D-U-N-S number and website verification for `ankita.support`. New personal
   accounts would have to run a 12-tester, 14-day closed test before production, and the listing would carry a
   person's name.
2. **Create both apps manually** (Play Console → Create app). The API cannot create apps:
   - "Ankita – Worker benefits" (or the NGO's chosen name), default language English (India) `en-IN`, App, Free.
   - "Ankita Field" (internal tool), Free. Then under *Advanced settings → Managed Google Play*, make it a private app
     for the NGO's managed Google Play organisation. If the NGO does not use managed Google Play, keep it on the closed
     testing track with an email list of techs and admins.
3. **Upload key and Play App Signing.** Use Play App Signing (the default). Google keeps the app signing key; we keep
   only an *upload key*:
   ```sh
   keytool -genkeypair -v -keystore upload.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000
   base64 -w0 upload.jks > upload.jks.b64      # this text becomes ANDROID_KEYSTORE_BASE64
   ```
   Store `upload.jks` and its passwords in the NGO's password manager. One upload key can serve both apps. If the key
   is lost, Play support can reset the upload key; the app signing key is never at risk.
4. **Upload the FIRST bundle of each app by hand.** The Play API cannot upload to an app that has never had a
   release. Build a signed bundle locally:
   ```sh
   # apps/keystore.properties (git-ignored): storeFile=/abs/path/upload.jks, storePassword=..., keyAlias=upload, keyPassword=...
   ./gradlew -p apps -PversionCode=1 :worker:bundleRelease :field:bundleRelease
   ```
   Then upload `apps/worker/build/outputs/bundle/release/worker-release.aab` to the worker app's **Internal testing**
   track, and the field bundle to the field app. When the console asks, accept Play App Signing. Later releases come
   from the workflow and use versionCode `1000 + run number`, so they are always higher than these first ones.
5. **Least-privilege service account** for the workflow:
   1. In Google Cloud (a project owned by the NGO), create a service account, for example
      `play-publisher@<project>.iam.gserviceaccount.com`. Give it **no** Cloud IAM roles, then create one JSON key.
      Enable the *Google Play Android Developer API* in that project.
   2. In Play Console → *Users and permissions* → *Invite new user*, enter the service account email. Grant
      permissions **per app** (worker and field only, not account-wide) and only *Release apps to testing tracks*.
      Add *Release to production, exclude devices, and use Play App Signing* only when production is approved.
      Do not grant financial, user-management or policy permissions.
   3. Paste the whole JSON key into the `PLAY_SERVICE_ACCOUNT_JSON` secret, then delete the local file. Rotate the
      key yearly, or straight away if it leaks.

## 2. Store listing, policy and declarations

- **Privacy policy**: `https://ankita.support/privacy` must be live before any track beyond internal testing. It must
  describe what both apps collect, why, how long it is kept, how to withdraw consent and how to ask for deletion (DPDP
  Act 2023). The field app's policy section must cover location during shifts and the device key.
- **App access** (worker): workers sign in with phone OTP. Give reviewers a test phone number and a fixed OTP from the
  staging profile. Field: give a demo admin account, or explain it is a private enterprise app.
- **Ads**: none. **Analytics**: none (no SDKs; see `apps/` build files).
- **Content rating** (IARC questionnaire): category *Utility / Productivity*. No violence, sexual content, gambling or
  user-to-user chat. No user-generated content is shared publicly. Expected rating: Everyone / 3+.
- **Target audience**: 18 and over only (workers are adults; nominee details for minors are entered by the adult
  worker). Not designed for children. Not in the Families programme.
- **News app**: no. **Government app**: no. The NGO is not a government body, so the listing must not imply that it
  is the welfare board. Say "helps you apply to the Telangana BOCW Welfare Board". **Financial features**: none
  (claims are applications, not payments).
- **Data safety** answers. Re-check these against the final build before submitting:

  | Data type | Worker app | Field app | Purpose | Shared with third parties? | Optional? |
  |---|---|---|---|---|---|
  | Name | Collected | Collected | App functionality (welfare registration) | No (sent only to the NGO's server; the NGO files with the board on the worker's behalf, with consent) | Required |
  | Phone number | Collected | Collected | Account management, app functionality | No | Required |
  | Government ID (Aadhaar last 4, ration card) | Collected | Collected | App functionality | No | Required for registration |
  | Financial info (bank account, IFSC) | Collected | Collected | App functionality (benefit payout details) | No | Required for claims |
  | Approximate/precise location | Not collected | Collected (only at check-in/out and capture) | App functionality, fraud prevention | No | Required for techs |
  | Photos (scanned forms) | Not collected (no uploads in the worker app yet) | Collected (once the document scanner is wired) | App functionality | No | Optional |
  | Audio (voice notes, voice commands) | Voice commands are processed on the device and not collected | Voice notes collected | App functionality | No | Optional |
  | Crash logs / diagnostics | Not collected (local stub only) | Not collected | n/a | n/a | n/a |
  | Device IDs | Not collected | Device public key + model | Security, fraud prevention | No | Required |

  - Data is encrypted in transit (HTTPS only in release builds).
  - Users can ask for deletion: through the NGO helpline, or by withdrawing consent in W15. Answer "Yes, users can
    request deletion" and link to the privacy-policy section.
  - Data is not sold. Text-to-speech audio comes from the NGO server (`/listen`); no data goes to an ad or analytics
    provider.
- **Permissions declarations**:
  - Worker: `RECORD_AUDIO`, for on-device voice commands; no special declaration needed.
  - Field: foreground location only, so no background-location declaration is needed. Do **not** add
    `ACCESS_BACKGROUND_LOCATION`.

### Listing assets (en / te / hi)

The worker app needs each of these in English (`en-IN`), Telugu (`te-IN`) and Hindi (`hi-IN`). A native speaker reviews
every translation; machine text is not acceptable on the listing:

- App name (max 30 chars), short description (80), full description (4000). Write for a low-literacy reader: short
  sentences, and say what it does ("See your welfare benefits, renew your card, apply for help – in your language").
- App icon 512×512 and feature graphic 1024×500: in `apps/play/` for both apps (the words on the graphics are English).
- At least 4 phone screenshots per language (sign-in, Home with scheme chips, Listen, Renewal), taken from the
  debug build against the staging backend with **synthetic** worker data. Never use a real worker's details.
- Contact email and website `https://ankita.support`. No personal phone numbers.

The field app's listing is private, so English only and minimal assets are fine.

## 3. GitHub secrets and environments

Repository → *Settings → Secrets and variables → Actions → New repository secret*:

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | `base64 -w0 upload.jks` output (one line) |
| `ANDROID_KEYSTORE_PASSWORD` | keystore password |
| `ANDROID_KEY_ALIAS` | `upload` (or the alias you chose) |
| `ANDROID_KEY_PASSWORD` | key password |
| `PLAY_SERVICE_ACCOUNT_JSON` | the full service-account JSON key |

Field app only, *Variables* tab (not secrets; they are compiled into the app): the workflow refuses to build the field
app without `OIDC_ISSUER`, because a release build has no other admin sign-in.

| Variable | Value |
|---|---|
| `OIDC_ISSUER` | exact `iss` of the NGO's identity provider, `https://...` (same as the api's `bocw.identity.oidc.issuer`) |
| `OIDC_CLIENT_ID` | the field app's public client id at the IdP (default `ankita-field`); must be in the api's `bocw.identity.oidc.audiences` |

Repository → *Settings → Environments*:

- `play-production`: add **required reviewers** (two NGO maintainers) and restrict deployment branches to `main`.
  You can move the five secrets into this environment, so that even testing runs cannot reach production
  permissions. Then also add them to `play-testing`.
- `play-testing`: no protection; used for internal, closed and open tracks. GitHub creates it automatically on the
  first run if it does not exist.

Secrets are only passed to steps through `env:`. The workflow never prints them, and it deletes the decoded keystore
at the end of the job. Fork pull requests cannot reach these secrets, because the release workflow only runs by hand.

## 4. Running a release

*Actions → Android release → Run workflow*, then choose:

- **app**: `worker` or `field`
- **track**: `internal` (default), `closed` (Play "alpha"), `open` (Play "beta", worker only) or `production`
  (waits for approval in `play-production`)
- **status**: `completed`, or `draft` while the app has never been published (Play refuses `completed` releases for
  a draft app)
- **version_name**: optional, default `0.1.<run number>`

The job:

1. checks that all five secrets exist;
2. decodes the keystore into the runner's temp dir;
3. runs `:api-client:test` and `:<app>:bundleRelease`, with versionCode `1000 + github.run_number` (the run number is
   shared by both apps, so versionCodes always go up);
4. verifies the bundle signature;
5. uploads the bundle and the R8 mapping file to the chosen track with `r0adkll/upload-google-play` (pinned by commit
   SHA).

Suggested flow:

1. internal (team phones);
2. closed: field app to all techs; worker app to about 20 workers recruited by the NGO, with consent;
3. open (worker);
4. production after the backend deployment and the DPDP review.

Use staged rollouts in Play Console for production (start at 10%).

## 5. Before the first production release

- [ ] Backend deployed at `https://api.ankita.support`, with `/v1/me/profile`, `/v1/me/schemes/{code}/listen`,
      `/v1/admin/*` and `/v1/me/tech-summary` live (the apps fall back gracefully, but the listing must not promise
      missing features)
- [ ] DPDP review signed off: privacy policy, consent texts (`NOTICE_VERSION`), data-safety answers, retention
- [ ] Telugu and Hindi strings reviewed by native speakers (`apps/*/src/main/res/values-te|hi`; currently machine
      placeholders)
- [ ] Fill in the NGO's help line, WhatsApp number and complaint officer in `apps/worker/src/main/res/values/config.xml`. They are empty, the app says "soon", and
      the release workflow refuses every track but internal until they are there (`apps/tools/contacts.py --release`)
- [ ] `https://ankita.support/.well-known/assetlinks.json` lists the field app's **Play app signing** certificate
      SHA-256 (from Play Console → App integrity), so invite links open the app directly
- [ ] OIDC client for the field app registered at the NGO's identity provider (public client, PKCE, redirect
      `support.ankita.field:/oauth2redirect`); repository variables `OIDC_ISSUER` / `OIDC_CLIENT_ID` set
- [ ] Pre-launch report in Play Console reviewed (crashes, accessibility, low-end devices)
