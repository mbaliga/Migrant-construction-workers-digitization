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
{ "access_token": "eyJ…", "expires_in": 900, "refresh_token": "…", "token_type": "Bearer", "role": "worker", "subject": "<id of the worker or member of staff>" }
```

- Send `Authorization: Bearer <access_token>`. It lives 15 minutes.
- `POST /v1/auth/refresh {refresh_token}` returns a new pair. **A refresh token works once.** The one before works again only as long as the
  new one was never used, because an answer can get lost on a weak network; the unused one stops working then. Any other second use ends the whole session
  (`401 invalid_refresh_token`), so run one refresh at a time and store the new pair before using it.
- `POST /v1/auth/worker/code/login {code, attempt?}`: a code from staff works once. With the same `attempt` (a random word made by the app) the same
  code is taken again for ten minutes, for the same reason. Take the worker's id from `subject`; no second call is needed.
- Refresh tokens last 30 days for a worker, 7 days for a field tech, 12 hours for office staff.
- `POST /v1/auth/logout {refresh_token}` needs the access token as well. Clear local state even when it fails.
- A `401` on any other call: refresh once, repeat the call once, then go back to sign-in.
- **Keep tokens** in the Keychain (iPhone, `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`), in Keystore-encrypted storage (Android) or in
  `sessionStorage` (web: gone when the tab closes, because phones and computers are shared). Never in a log, a URL or a backup.

After any sign-in call `GET /v1/me/profile`. `ui_mode` (`worker`, `field_tech`, `admin`) picks the home screen and `capabilities` decides what to
offer. Do not switch on `role`.

Failed sign-ins are counted for the person and for the internet address. `429 sign_in_paused` (with `Retry-After`) means that this way in is closed for
a while for this address: say so, and offer the SMS code when it was the PIN. When the whole service sees far more failures than usual, each address gets
fewer wrong tries for that time. Nobody is refused because of what others did.

## Workers: phone number, then a code or a PIN

A worker can sign in only after a field tech has registered them, or after the NGO's own records were loaded ([RECORDS.md](RECORDS.md)).
The API never says whether a number is registered.

1. `POST /v1/auth/worker/otp/request {phone}` answers `202 {status, expires_in_seconds}` for any well-formed number.
   Send the number with or without `+91`. `400 invalid_phone`; `429 otp_rate_limited` with `Retry-After` (5 an hour for a number; the limit
   for an address is far higher, because a whole labour camp can share one).
2. `POST /v1/auth/worker/otp/verify {phone, code}` answers tokens. Six digits, 5 minutes, 5 tries. Everything wrong is `401 invalid_otp`.
3. **`409 worker_choice_needed {choice_ticket, expires_in}`**: the code was right, and more than one worker uses this number. Ask for the last four or
   more digits of the worker's card number or receipt number, then `POST /v1/auth/worker/otp/choose {choice_ticket, last_digits}` answers tokens. With `{choice_ticket, pin}` their PIN does the same, whether they have a number or not.
   A wrong PIN counts there as on the PIN page, and one mobile has 15 wrong tries a day (`429 too_many_tries`). A code from staff works all the same.
   `401 wrong_digits` (five tries), `401 invalid_choice_ticket` (over or used: ask for a new code), `409 more_digits_needed` (type the whole number).
   Say that several people use the number. The API does not say who or how many, and neither should the screen.

PIN, for when no SMS comes:

- `POST /v1/auth/worker/pin/login {phone, pin}`. Everything wrong is `401 invalid_credentials`, also for a shared number and while the PIN is locked (5 misses, then 1, 2, 4 … 60 minutes).
- `POST /v1/auth/worker/pin/set {pin, refresh_token}` when signed in. With the refresh token of this phone every other phone is signed out. Four digits; `400 weak_pin` for 1111, 1234 and the like (all of them: `contracts/app/weak_pins.json`).
- `POST /v1/auth/worker/pin/login {registration_no, pin}`: with the number on the labour card instead of the phone. For workers who share a phone or have none.
  Capitals, spaces and leading zeros do not matter. The number counts from the NGO's list and from an enrolment alike. If two people have the same
  number in their records, one of them is wrong and neither can use it until the office has put it right.
- Forgotten: `otp/request {phone, purpose: "pin_reset"}`, then `POST /v1/auth/worker/pin/reset {phone, code, new_pin}`. It ends every open session.
  A shared number answers `409 worker_choice_needed` here too: after `otp/choose` the worker is signed in, so save the new PIN with `pin/set`.

**Two people, one phone.** Staff say so when they make the second record (`POST /v1/bundles/{id}/record {shared_phone: true}`). The new one gets a code
from staff once and makes a PIN; after that both sign in with the SMS code and then their card number's last digits or their PIN. That holds for the one
who was there first as well: `shares_with` names those the caller may see, and the app offers a code for each of them. Somebody who forgot both asks staff for a code.

**No phone at all.** Staff look the worker up, check who they are and call `POST /v1/workers/{id}/sign-in-code`, which answers `{code, expires_at}`:
ten letters and digits, one use, 24 hours, and a new one cancels the one before. The worker types it, `POST /v1/auth/worker/code/login {code}` answers
tokens (`401 invalid_code`), and the app offers a PIN straight away. From then on it is card number and PIN,
as soon as the number is in the record; until then a new code from staff each time. Field techs write the number down on the worker's page in the Field app,
office staff on the open record (`PUT /v1/workers/{id}/card-number {registration_no}`; `409 registration_no_in_use` when somebody else has it).
A record says `pin_paused` to staff when too many wrong tries have stopped the PIN; a new PIN after a code from staff clears that.

On the **beta** server no SMS is sent. Testers use a sample number and the shared code from `sudo ankita testers`. Say so on the screen.

## Staff: the same number and code, then a PIN

One mobile number is one sign-in. The same number can be a worker's in the worker app and a member of staff's in the Field app and on the web.
**What opens is only what an admin has granted** (see "Who may do what"). Anybody can install the Field app; a number without access gets no further.

1. `POST /v1/auth/worker/otp/request {phone}`: the same call as for a worker.
2. `POST /v1/auth/staff/verify {phone, code, app}` with `app` `field` (Field app, field page) or `office` (office page) answers
   `{ticket, expires_in, pin, needs_key}`. `401 invalid_otp`; `403 no_access`: no admin gave this number access there;
   `403 setup_closed`: no PIN yet and the seven days to make one are over. The two `403`s come only after a right code.
3. `pin: "create"` is the first sign-in: ask for a new six-digit PIN twice. `"enter"`: ask for the PIN. With `needs_key` (field work) make this
   phone's or browser's key now, as described below.
4. `POST /v1/auth/staff/login {ticket, pin, public_key?, model?, android_version?}` answers tokens, and for field work `device_id` and `employee_code`:
   keep both with the key. `400 invalid_pin`, `400 weak_pin`, `401 wrong_pin`, `403 pin_locked` (5 misses, then 1, 2, 4 … 60 minutes),
   `401 invalid_ticket` (ten minutes, six tries: start again), `400 key_needed`.

The worker's calls do not change. One answer is new there: `POST /v1/auth/worker/otp/verify` says `403 no_worker_record` when the code is right and the
number belongs to staff but to no worker.

A lost PIN: an admin picks *Let them make a new PIN*. The first admin of a server is made on the server: `sudo ankita admin "Full name" MOBILE`.

## Field techs: this phone is the key

After the first sign-in with number, code and PIN the phone signs in with its own P-256 key, and the private half never leaves it.

A browser may be shared, so it stores no key: every sign-in there needs number, code and PIN, or a new one-time code from the office. The page makes a key
for that one sign-in and forgets it, and signing out ends that key on the server too.

**Without a number on the list**, with the employee code and the one-time code that office staff gives (valid 24 hours, one use, spaces and dashes ignored):

1. Make an ECDSA P-256 key pair that cannot be exported: Android Keystore, iPhone Secure Enclave, or WebCrypto with `extractable: false`, which the page never stores.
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

Number, code and PIN as above, on the web or in the Field app. An NGO with its own identity provider can use that instead, Authorization Code with PKCE:
`POST /v1/auth/admin/oidc/start` answers `{nonce, login_binding, expires_in}`; put `nonce` in the authorization request, keep `login_binding`, then
`POST /v1/auth/admin/oidc {id_token, nonce, login_binding}`. `501 oidc_not_configured` without one. `POST /v1/auth/admin/login` with a password exists on
test servers only and no screen offers it.

## Who may do what

An admin manages people and roles on the web (`/v1/admin/access/people`, `/v1/admin/access/roles`). A role is a **base**, which decides the records in reach,
and **permissions**, which decide what may be done with them.

| Built in | Reach | May |
|---|---|---|
| Admin | everywhere | everything, and alone: people and roles, and the last yes before a record is deleted for good |
| State office | a state | work on cases, correct and hide records, manage the field team, download data, see the social category |
| District office | chosen districts | work on cases, manage the field team |
| Field tech | one district | work on cases, hide a record, say yes for the field team before a deletion |

An admin adds other roles with fewer or other permissions. Managing people and the last yes cannot be given to them. A change ends the person's sessions,
so it holds within 15 minutes; a field tech who is switched off is out at once. The last admin cannot be removed, and nobody changes their own access.

## Hiding a record, and deleting it for good

**Hiding** (`DELETE /v1/workers/{id}?reason=`, `hide_worker`) takes a record out of sight and destroys nothing. It is all a field tech can do alone. The office
brings it back: `GET /v1/admin/workers/hidden`, `POST /v1/admin/workers/{id}/restore`.

**Deleting for good** needs three people, each from their own sign-in, in this order or with the first two swapped:

| Check | Call |
|---|---|
| The worker | `POST /v1/me/erasure`; `GET` shows the state (`open`, `you_confirmed`, `staff_confirmed`), `DELETE` keeps the record and ends the request |
| A field tech | `POST /v1/workers/{id}/erasure {reason}` to ask, `POST /v1/workers/{id}/erasure/confirm` to agree, `DELETE` to refuse |
| An admin, last | `POST /v1/admin/workers/{id}/erase {reason}`; `409 checks_missing {missing}` before the other two |

Open requests: `GET /v1/erasures`. They run out after 30 days. `409 same_person` when two checks would come from one mobile number, or from the field tech who
gave the worker their sign-in code. `409 worker_hidden`: bring the record back first. The database refuses too, whatever the server's code does.
A worker who is here but has no phone still answers for themselves, with a sign-in code from staff. A photographed form that was never linked to a worker
has nobody to ask and cannot be deleted.

**When the worker cannot answer any more** (died, or cannot be reached) it takes four steps in this order. While one is missing the record stays hidden:

| Step | Call |
|---|---|
| 1. The record is hidden | `DELETE /v1/workers/{id}?reason=` |
| 2. The family says yes, and a field tech looks at their papers | `POST /v1/workers/{id}/erasure/family {cannot, name, relation, papers}`. `cannot` is `died` or `cannot_reach`; `papers` always has `family_proof`, and `death_certificate` when the worker died. The tech finds the record with `GET /v1/erasures/hidden` |
| 3. One admin approves | `POST /v1/admin/workers/{id}/erasure/approve`; deletes nothing |
| 4. Another admin approves, which deletes | `POST /v1/admin/workers/{id}/erase {reason}`; `409 checks_missing {missing: [first_admin]}`, `409 same_person` for the admin of step 3 |

Bringing the record back ends all of it, and a yes from the worker is never replaced by one from the family. The family's name is kept under the worker's key
and wiped when the request ends. `GET /v1/erasures` marks these requests with `path: family`. The worker apps have nothing to show: a hidden worker cannot sign in.

A client asks the worker twice, says that it cannot be undone and that the board's own card does not change (words: `x_…` in `web/src/text/`), and shows a
request from staff where the worker cannot miss it.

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

The SMS with the code is in the language of the `Accept-Language` header (all eight, `SignInSms`), so send the language the page or app is in.
Everything else the API says is in English, Telugu and Hindi. For the other languages a client translates by code: `scheme_code`, `state_chip`,
`reason_code` and the error `code` are stable. The web keeps those translations in `web/src/text/`, and the apps can reuse them.
