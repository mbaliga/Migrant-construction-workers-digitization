# Signing in: one contract for the web, Android and iPhone

Every client signs in against the same API and gets the same tokens. This page is the contract; [`openapi.yaml`](openapi.yaml) has every field.
Change this page in the same commit as any change to `/v1/auth/**`, `/v1/devices/enroll` or `/v1/me/profile`.

| | Address |
|---|---|
| Beta API | `https://api.ankita.support` (sample data only; not running until the server is up) |
| Web sign-in | `https://app.ankita.support` (same server, same origin as its own `/v1`, so no CORS) |
| Public site | `https://ankita.support` (never collects anything; its sign-in page links to the web sign-in) |

JSON in and out, `snake_case`. Null fields are left out. Errors are `application/problem+json`: switch on `code`, never on `detail`.

## Tokens (everyone)

```json
{ "access_token": "eyJ…", "expires_in": 900, "refresh_token": "…", "token_type": "Bearer", "role": "worker" }
```

- Send `Authorization: Bearer <access_token>`. It lives 15 minutes.
- `POST /v1/auth/refresh {refresh_token}` returns a new pair. **A refresh token works once.** Using one twice ends the whole session
  (`401 invalid_refresh_token`), so run one refresh at a time and store the new pair before using it.
- Refresh tokens last 30 days for a worker, 7 days for a field tech, 12 hours for office staff.
- `POST /v1/auth/logout {refresh_token}` needs the access token as well. Clear local state even when it fails.
- A `401` on any other call: refresh once, repeat the call once, then go back to sign-in.
- **Keep tokens** in the Keychain (iPhone, `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`), in Keystore-encrypted storage (Android) or in
  `sessionStorage` (web: gone when the tab closes, because phones and computers are shared). Never in a log, a URL or a backup.

After any sign-in call `GET /v1/me/profile`. `ui_mode` (`worker`, `field_tech`, `admin`) picks the home screen and `capabilities` decides what to
offer. Do not switch on `role`.

## Workers: phone number, then a code or a PIN

A worker can sign in only after a field tech has registered them, or after the NGO's own records were loaded ([RECORDS.md](RECORDS.md)).
The API never says whether a number is registered.

1. `POST /v1/auth/worker/otp/request {phone}` answers `202 {status, expires_in_seconds}` for any well-formed number.
   Send the number with or without `+91`. `400 invalid_phone`; `429 otp_rate_limited` with `Retry-After` (5 an hour for a number, 30 for an address).
2. `POST /v1/auth/worker/otp/verify {phone, code}` answers tokens. Six digits, 5 minutes, 5 tries. Everything wrong is `401 invalid_otp`.
3. **`409 worker_choice_needed {choice_ticket, expires_in}`**: the code was right, and more than one worker uses this number. Ask for the last four or
   more digits of the worker's card number or receipt number, then `POST /v1/auth/worker/otp/choose {choice_ticket, last_digits}` answers tokens.
   `401 wrong_digits` (five tries), `401 invalid_choice_ticket` (over or used: ask for a new code), `409 more_digits_needed` (type the whole number).
   Say that several people use the number. The API does not say who or how many, and neither should the screen.

PIN, for when no SMS comes:

- `POST /v1/auth/worker/pin/login {phone, pin}`. Everything wrong is `401 invalid_credentials`, also for a shared number and while the PIN is locked (5 misses, then 1, 2, 4 … 60 minutes).
- `POST /v1/auth/worker/pin/set {pin}` when signed in. Four digits; `400 weak_pin` for 1111, 1234 and the like.
- `POST /v1/auth/worker/pin/login {registration_no, pin}`: with the number on the labour card instead of the phone. For workers who share a phone or have none.
  Capitals, spaces and leading zeros do not matter.
- Forgotten: `otp/request {phone, purpose: "pin_reset"}`, then `POST /v1/auth/worker/pin/reset {phone, code, new_pin}`. It ends every open session.
  A shared number answers `409 worker_choice_needed` here too: after `otp/choose` the worker is signed in, so save the new PIN with `pin/set`.

**No phone at all.** Staff look the worker up, check who they are and call `POST /v1/workers/{id}/sign-in-code`, which answers `{code, expires_at}`:
ten letters and digits, one use, 24 hours, and a new one cancels the one before. The worker types it, `POST /v1/auth/worker/code/login {code}` answers
tokens (`401 invalid_code`), and the app offers a PIN straight away. From then on it is card number and PIN.

On the **beta** server no SMS is sent. Testers use a sample number and the shared code from `sudo ankita testers`. Say so on the screen.

## Field techs: this phone, or this browser, is the key

There is no password. Each phone or browser makes its own P-256 key once, and the private half never leaves it.

**First time**, with the employee code and the one-time code that office staff gives (valid 24 hours, one use, spaces and dashes ignored):

1. Make an ECDSA P-256 key pair that cannot be exported: Android Keystore, iPhone Secure Enclave, or WebCrypto with `extractable: false` kept in IndexedDB.
2. `POST /v1/devices/enroll {employee_code, enrollment_code, public_key, model, android_version}`.
   `public_key` is base64 of the X.509 SubjectPublicKeyInfo (91 bytes). `model` is what office staff will see, such as `iPhone 13` or `Chrome on Windows (web)`.
   `android_version` is optional and up to 20 characters; other systems send theirs in it, such as `iOS 18.2`.
3. Keep `device_id` from `201 {device_id, tech_id}`. `401 invalid_enrollment_code`, `400 invalid_public_key`, `409 device_key_exists`.

iPhone gives the public key as 65 raw bytes (`0x04 ‖ X ‖ Y`). Put these 26 bytes in front to get the SubjectPublicKeyInfo:
`3059301306072a8648ce3d020106082a8648ce3d030107034200`.

**Every time after that**

1. `POST /v1/auth/tech/challenge {employee_code}` answers `{challenge_id, nonce, expires_in_seconds}` (120 seconds, one use, also for unknown codes).
2. Sign these UTF-8 bytes with SHA-256 and ECDSA. Lines are joined with `\n` and there is none at the end; `nonce` stays base64, exactly as it came:
   ```
   bocw-tech-login/v1
   {challenge_id}
   {nonce}
   {device_id}
   {employee_code}
   ```
3. `POST /v1/auth/tech/login {employee_code, device_id, challenge_id, signature}` answers tokens. `signature` is base64 of the **ASN.1 DER** form.
   Android and the Secure Enclave (`ecdsaSignatureMessageX962SHA256`) give DER. WebCrypto gives 64 raw bytes (`r ‖ s`), which must be wrapped in DER.
   `401 invalid_credentials`; `403 device_revoked` when office staff switched this device off: forget the key and enrol again.

Use the employee code exactly as it was enrolled, because it is part of the signed bytes.

A browser key is held by software, not by a security chip, so the web shows a field tech their own work and does not offer check-in or form capture.
Those stay in the apps.

## Office staff

- **Beta:** `POST /v1/auth/admin/login {username, password}` with the sample addresses from `sudo ankita testers`. It answers `404` on a real server,
  so a client can offer it only when it was built for the beta.
- **Real server:** the NGO's own identity provider, Authorization Code with PKCE. `POST /v1/auth/admin/oidc/start` answers `{nonce, login_binding, expires_in}`;
  put `nonce` in the authorization request, keep `login_binding`, then `POST /v1/auth/admin/oidc {id_token, nonce, login_binding}`.
  `501 oidc_not_configured` until the NGO has a provider.

## The record each person sees

One set of endpoints for the web, Android and iPhone. The server decides which rows and how much of each; a client never filters for safety.

| Call | Who | Answer |
|---|---|---|
| `GET /v1/me/record` | a worker | their own record, in full. There is no id to pass. `403` for staff. |
| `GET /v1/workers/{id}/record?reason=` | staff | field techs in full; office staff initials and last digits (`masked: true`) unless they give a `reason` of 3 to 200 characters. `404` outside their districts. Every call is logged. |
| `GET /v1/records` | staff | a list with initials only. Filters `district`, `card_status`, `card_received`, `needs_check=true`; exact search by `phone`, `registration_no` or `name`. Follow `next_after` with `after=`. A field tech has to search for somebody (`422` with `search.required`). |
| `GET /v1/records/summary` | office staff | counts for their districts |

`card_status`: `not_applied`, `waiting`, `renewal`, `approved`, `not_approved`, `rejected`. `card_received`: `yes`, `no`, `unknown`.
**`unknown` means that nobody wrote it down; never show it as no.** `valid_until` is there only when the board's date is known. Without it say
"The board approved your card", never "Your card is good". `camps[].date` can be missing. The words in eight languages are in `web/src/text/`
(`given`, `got_yes`, `got_no`, `renewing`, `camps_h`, `many_h`, `many_p`, `staff_h` and so on).

On the beta server the made-up mobile `6000009001` is used by three workers (last digits `1201`, `1202`), and `ALOSMP/2025/01205` has no mobile.

## Languages

The API answers in English, Telugu and Hindi (`Accept-Language`). For the other languages a client translates by code: `scheme_code`, `state_chip`,
`reason_code` and the error `code` are stable. The web keeps those translations in `web/src/text/`, and the apps can reuse them.
