# Beta server and beta apps

One small server in India runs everything, **sample data only**: `https://api.ankita.support` for the apps and `https://app.ankita.support` for
signing in on the web ([web/README.md](../web/README.md)). This page covers setting it up, the beta apps,
Google Play internal testing, and what has to be true before a real worker's details go in.

## 1. Server

What it needs: Ubuntu 24.04, 4 GB memory, 2 virtual CPUs, about 20 GB of disk, x86 (the Postgres/PostGIS image has no Arm build), ports 80 and
443 open. In CI the whole stack is measured on every change ("Memory in use" step of the *Beta server* workflow).

On AWS Lightsail (the account holder does steps 1 to 5):

1. **Create instance**, region **Mumbai**, **Linux/Unix**, **OS Only**, **Ubuntu 24.04**.
2. **Add launch script** and paste:
   ```sh
   curl -fsSL https://raw.githubusercontent.com/mbaliga/Migrant-construction-workers-digitization/HEAD/deploy/bootstrap.sh | bash
   ```
   `ankita update` always follows the repository's default branch.
3. Pick the 4 GB plan and create it.
4. **Networking** tab: attach a static IP, then add a firewall rule: Custom, TCP, port 443. Port 80 must be open too.
5. **Connect using SSH** in the browser. `sudo tail -f /var/log/cloud-init-output.log` shows the setup finishing with "ankita beta server ready".
   Then run `sudo ankita secrets` and `sudo ankita testers`, and save both in a password manager. Never paste the first one anywhere else.
6. In Cloudflare DNS add two **A** records, names `api` and `app`, both with the static IP and **DNS only** (grey cloud). The certificates then appear
   by themselves. Open `https://app.ankita.support` and sign in with a line from `sudo ankita testers`.

Any other provider works the same way: the script only needs a fresh Ubuntu 24.04 machine and root.

| Command (with `sudo`) | What it does |
|---|---|
| `ankita status`, `ankita logs api` | what is running, recent logs |
| `ankita testers` | how testers sign in |
| `ankita admin NAME MOBILE` | gives the first admin access |
| `ankita secrets` | every generated secret |
| `ankita backup`, `ankita restore FILE` | also runs nightly at 02:30 IST, keeps 7 |
| `ankita update` | backs up, fetches the current code, restarts |
| `ankita reseed --yes` | wipes what testers typed and reloads the sample people |

A deleted record stays in the backups until they are thrown away: 7 days on the server, and 7 more in the provider's snapshots of it. The privacy page
says 14 days, so keep no more than 7 daily snapshots, delete manual ones, and change that page first if this ever changes. Old
archives go on time even when a new one cannot be made (only the newest always stays), and every `ankita` command then says that the last backup failed.

The ids of deleted records, and nothing else, are copied every ten minutes to `/opt/ankita/deleted-records.txt`, outside the database. `ankita restore`
hides the records that came back before anybody can sign in, and the server deletes them again by itself. If the database could not be read before it
was replaced, the command says since when the list may be incomplete: ask every admin what they deleted after that. A restore
also signs everybody out and lists what somebody has to check by hand: access, mobile numbers, permissions and hidden records are as they were on the day of the
backup.

A restore loads the backup beside the database that is there and only then puts it in its place, so a damaged file changes nothing. What was there before
is kept as `before-restore-….tar` for 7 days, and `ankita restore` with that file goes back to it. This needs free disk space of about twice the data.

To move to another machine: stop the old server (`docker compose` down, or switch the machine off). Create the new one **without** the launch script, because that script starts the
server with new keys. Make the folder `/opt/ankita` there and copy three files from the old machine into it: `beta.env` (the keys), `deleted-records.txt` (what must
not come back) and the newest backup. Only then run the launch script by hand, and `ankita restore FILE` after it. Without `deleted-records.txt` nothing on the new machine knows which records were deleted after the backup, and the restore says so.

Backups stay on the same server, so also turn on the provider's automatic snapshots. A backup is useless without the two `BOCW_` keys from
`ankita secrets`.

What is exposed: only Caddy listens on the internet. It serves the sign-in pages, and passes on `/v1/*`, `/actuator/health` and signed file links. `/internal/*` (ml-worker
jobs), `/docs`, the rest of `/actuator`, Postgres and the file store are not reachable. The `beta` profile refuses to start with any secret published
in this repository, exactly like `prod`; unlike `prod` it allows the mock SMS sender, one shared tester code and the sample staff (published numbers, this server's own PIN).

MinIO is not used: the project is archived and its Docker Hub images were removed (so `docker compose up` in the repository root, which still names
them, no longer works on a clean machine). The beta uses [Versity S3 Gateway](https://github.com/versity/versitygw) on local disk.

## 2. How testers sign in

No SMS is sent. `sudo ankita testers` prints the values for this server.

- **On the web:** `https://app.ankita.support`, with any of the sign-ins below.
- **Worker:** a sample phone number, 6000000000 to 6000000019, then the shared 6-digit tester code (or the sample PIN).
- **Staff:** the same way, with a sample staff number (6000009101 admin, 9102 state office, 9103 and 9104 district offices, 9111 field tech), the tester code and
  then the staff PIN of this server. The admin adds people and roles on the web under *People and roles*. Somebody new makes their own PIN.
- **A field tech without a number on the list:** office staff gives a one-time code: *Give a code* on the web, or *In person* when adding someone in the Field app.

For the first admin of a server: `sudo ankita admin "Full name" MOBILE`.

Both apps show "Beta: sample data only" above every screen.

## 3. Beta apps

The *Android beta* workflow builds both apps against `https://api.ankita.support` on every change to `apps/`:

- `ankita-beta-apks`: install directly on a phone, no Play account needed. App ids end in `.beta`, so they sit beside the Play versions. They are
  signed with a throwaway key, so uninstall the old one before installing a newer one.
- Phones: Android 8 or newer. A field tech's phone also needs a screen lock (a PIN is enough), and with Android 8 to 10 a fingerprint reader: forms are
  signed with a key that Android keeps behind it. The worker app needs neither.
- `ankita-play-bundles`: for Google Play. Unsigned until the upload key below exists.

The look, the pictures and the launcher icons follow [site/BRAND.md](../site/BRAND.md): Ankita is a white ladder on peacock, Ankita Field a peacock
ladder on marigold. The worker app is in the same eight languages as the website and the iPhone app; the Field app is in English, with the consent notice in all eight.
*Apps with server* uses both apps on an emulator against this whole server: a worker's code, office staff with code and PIN, a field tech who joins with a
one-time code and signs a check-in, and a record that a field tech, the worker and an admin delete together.

## 4. Google Play internal testing

These need the account holder; none of them can be automated.

1. **Choose the developer account first.** The first upload ties `support.ankita.worker` and `support.ankita.field` to that account. An organisation
   account in the NGO's name is the long-term home ([PLAY_RELEASE.md](PLAY_RELEASE.md) §1). Starting in another account means transferring the apps later.
2. **Make the upload key** on your own computer, or in Termux (`pkg install openjdk-17`), and keep the file and password in a password manager:
   ```sh
   keytool -genkeypair -v -keystore upload.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000
   base64 -w0 upload.jks
   ```
3. **Add four repository secrets** (GitHub → Settings → Secrets and variables → Actions): `ANDROID_KEYSTORE_BASE64` (the long line printed above),
   `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` (`upload`), `ANDROID_KEY_PASSWORD`.
4. Re-run *Android beta*. Download `ankita-play-bundles`: it now holds `ankita-worker-play.aab` and `ankita-field-play.aab`.
5. In Play Console, **Create app** twice: "Ankita" and "Ankita Field", App, Free. Creating an app includes declarations that are yours to accept.
6. In each app: **Test and release → Testing → Internal testing → Create new release**, accept Play App Signing, upload that app's bundle, then
   **Next** and **Save and publish**.
7. **Testers** tab: create an email list (up to 100 people per app), save, copy the opt-in link and send it to them.
8. When you fill in **Main store listing**, the app icon and feature graphic for both apps are ready in [apps/play](../apps/play).

Internal testing can start before the store listing is finished. Every wider track needs the privacy page live, the data safety form and the
rest of [PLAY_RELEASE.md](PLAY_RELEASE.md). Internal-track builds carry the beta sign-in; the release workflow never puts it on another track.

## 5. Before any real worker's details go in

The beta must not hold them. This is a decision for the NGO, and each line below is missing today ([TODO-PRODUCTION.md](TODO-PRODUCTION.md) has the detail).

| Gap today | What closes it |
|---|---|
| **Consent and law:** no DPDP review, consent wording not approved, no named grievance officer | The NGO's sign-off on privacy policy, consent texts, retention and breach steps |
| **Anyone with the tester code can sign in** as any sample worker | A DLT-registered SMS provider, and the `prod` profile (it refuses the tester code) |
| **The sample staff numbers share one PIN** and everybody's code is the same | Real SMS codes. Then every person has their own number, code and PIN; the sample staff exist only on test servers |
| **Aadhaar** checks are simulated and there is no Aadhaar vault | The licensed AUA/KUA partner connected, and UIDAI's storage rules met. Until then collect no Aadhaar numbers |
| **Scheme amounts and rules are placeholders**, so the app can tell a worker something false about money | Each scheme checked against the board's current notification. Money for school is switched off, because the board's list on the website does not have it. If the board pays it: `UPDATE scheme SET deleted_at = NULL WHERE code = 'EDU_SCHOLARSHIP'; UPDATE eligibility SET recheck_on = current_date;`, and workers see it from the next night on |
| **Form reading, speech and translation are canned samples** | Real engines, measured on real Form XXVII scans |
| **Encryption keys sit on the same server as the data** | A cloud key service with separate access |
| **Backups are on the same machine**, no point-in-time recovery | Managed Postgres and off-server backups in India, with a tested restore |
| **No outside security test**, no monitoring or alerts, few rate limits | A penetration test, its findings fixed, and alerts someone receives |
| **Telugu and Hindi text is machine-written** | Review by native speakers, consent text first |

Real data starts on a new, empty production server. The beta database is never promoted.
