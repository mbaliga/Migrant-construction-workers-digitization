# Device signing: canonical JSON and shift events

Field-tech phones sign every shift event with the ECDSA P-256 key held in Android Keystore (enrolled via
`POST /v1/devices/enroll`). The server verifies the signature over **canonical JSON bytes** of the payload, so the
Android client and the server must produce byte-identical output. The reference implementation is
`shared-model` `org.bocw.shared.canonical.CanonicalJson` (pure Kotlin stdlib, reusable by the app).

## Request

`POST /v1/shifts/check-in` and `POST /v1/shifts/check-out`, `Authorization: Bearer <tech JWT>`:

```json
{ "payload": { ... }, "signature": "<base64 of ASN.1 DER ECDSA signature>" }
```

`signature` = `SHA256withECDSA(device_private_key, canonical_bytes(payload))`, DER encoded exactly as Android's
`Signature.getInstance("SHA256withECDSA")` produces it, then standard base64.

Payload fields (unknown fields are rejected with 422):

| field | type | rule |
|---|---|---|
| `tech_id` | uuid | must equal the JWT subject |
| `device_id` | uuid | enrolled, not revoked, owned by the tech, equals the JWT `device_id` |
| `lat`, `lng` | number | WGS84 degrees, `-90..90` / `-180..180` |
| `accuracy` | number | horizontal accuracy radius in metres, `0..100000` |
| `device_timestamp` | string | ISO-8601 UTC ending in `Z`, e.g. `2026-01-05T04:30:00Z` (fractional seconds allowed) |
| `site_id` | uuid | site in the tech's assigned region |
| `nonce` | string | single use, 16-128 chars of `[A-Za-z0-9_-]` (use a random UUID without dashes) |
| `mock_location` | boolean, optional | client-reported mock-location / spoofing signal |
| `event` | string, optional | `check_in` or `check_out`; recommended: binds the signature to one endpoint |

## Canonical JSON algorithm (RFC 8785 style)

1. Parse the JSON text; reject duplicate object keys, lone UTF-16 surrogates, nesting deeper than 16.
2. Output is UTF-8 with **no whitespace** outside strings.
3. Object members are sorted by key, comparing **UTF-16 code units** (plain `String.compareTo` in Kotlin/Java), recursively. Arrays keep their order.
4. Strings: `"` -> `\"`, `\` -> `\\`, backspace `\b`, form feed `\f`, newline `\n`, carriage return `\r`, tab `\t`; every other
   code point below U+0020 -> `\u00xx` with **lowercase** hex; everything else (non-ASCII, `/`, U+007F) is written literally.
5. Literals: `true`, `false`, `null`.
6. Numbers (deliberate deviation from RFC 8785, which prints ECMAScript doubles; no binary floating point is involved here):
   write the **plain decimal** value of the literal: no exponent, no `+`, no leading zeros (one `0` before the point), no trailing
   zeros in the fraction, no trailing `.`; `-0`, `0.0`, `0e5` all become `0`. Equivalent in Kotlin/Java:
   `BigDecimal(literal).stripTrailingZeros().toPlainString()` (with `0` for zero).
   The server accepts any valid JSON number spelling and normalises it, so `17.3850`, `1.73850E1` and `17.385` sign identically.

The exact bytes signed are therefore the UTF-8 encoding of the canonical string. Client tip: build the payload with a
`BigDecimal`/string-formatted `lat`/`lng` (6+ decimals) rather than relying on `Double.toString`, which can emit exponents.

## Test vectors

Number normalisation: `17.3850` -> `17.385`, `1E2` -> `100`, `1.5e-3` -> `0.0015`, `-0.0` -> `0`, `100.00` -> `100`, `0e5` -> `0`, `-12.50` -> `-12.5`, `5E-1` -> `0.5`.

Key order and escaping:

```
in : { "b" : {"y":"v", "x":[3, 2, {"z":null,"k":true}]}, "a" : 1 }
out: {"a":1,"b":{"x":[3,2,{"k":true,"z":null}],"y":"v"}}

in : "a\"b\\c\n\t\u0001\u001F\/é€"
out: "a\"b\\c\n\t\u0001\u001f/é€"          (é and € are literal UTF-8 in the output)
```

Full signed vector (also asserted by `ShiftFlowTest` and `CanonicalJsonTest`). Device public key (base64 X.509 SubjectPublicKeyInfo):

```
MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEBHM6ZTNDUnPCdfPoCBUctkJMQNgFhGwRl6fTkfvGTxHK0dd+VlEA0D5psl0JMIzCVvzZrhjicV3aZQErlxFOCg==
```

Payload as the app might send it (note `accuracy` 12.50, arbitrary key order):

```json
{"tech_id":"0190a1b2-0000-7000-8000-00000000e001","device_id":"0190a1b2-0000-7000-8000-00000000d001","lat":17.385044,"lng":78.486671,"accuracy":12.50,
 "device_timestamp":"2026-01-05T04:30:00Z","site_id":"0190a1b2-0000-7000-8000-00000000a001","mock_location":false,"nonce":"k3J9x0Qe7mTn2VbA"}
```

Canonical string (this is what is signed):

```
{"accuracy":12.5,"device_id":"0190a1b2-0000-7000-8000-00000000d001","device_timestamp":"2026-01-05T04:30:00Z","lat":17.385044,"lng":78.486671,"mock_location":false,"nonce":"k3J9x0Qe7mTn2VbA","site_id":"0190a1b2-0000-7000-8000-00000000a001","tech_id":"0190a1b2-0000-7000-8000-00000000e001"}
```

A valid signature over those bytes with the key above (ECDSA signatures are randomised, any valid one verifies):

```
MEQCID4lmBiwKTcseyhVRHZjTgZEv01aEI05ineHZrXMXLT9AiA8Er3+zEozCXVjQhMno5yN3EI+ZIRcN92EHWYT/Pdesg==
```

## Server checks and outcomes

Every rejection is `application/problem+json` with `code` and `request_id`, never echoes request values, and is written to the audit log
(`shift.check_in.rejected` / `shift.check_out.rejected`, reason = code).

| status | code | meaning |
|---|---|---|
| 400 | `malformed_json` | body is not valid JSON (or has duplicate keys) |
| 422 | `validation_failed` | field list in `errors[]` (`field`, `code`) |
| 403 | `tech_mismatch` | payload `tech_id` is not the JWT subject |
| 403 | `device_not_owned` / `device_revoked` | unknown or foreign device / revoked. It may be an earlier device of the same tech: a phone gets a new key at each sign-in by number, and what was signed before still counts |
| 401 | `invalid_signature` | signature does not verify (tampered payload, wrong key, bad encoding) |
| 403 | `site_not_assigned` | site unknown or not in the tech's assigned region |
| 409 | `replay_detected` | `(device_id, nonce)` or `(device_id, device_timestamp)` already used by a different event, or the same signed bytes sent to the other endpoint |
| 409 | `shift_already_open` / `no_open_shift` | state errors |
| 422 | `site_mismatch` / `timestamp_before_check_in` | check-out site differs from the shift's / device time precedes check-in |

**Idempotent retry:** re-sending the exact same signed event to the same endpoint returns `200` with the original shift and
`event.replayed = true`; nothing is written (the app can safely retry after a lost response). New check-in: `201`.

## Geofence rule

`in_geofence` is true when the reported point is inside the site polygon (boundary included, `ST_Covers` on `geography`) **or** the polygon
is within `min(accuracy, 100 m)` of the point (`ST_DWithin`). The accuracy radius therefore forgives GPS jitter near the fence, but a huge
reported accuracy cannot buy more than 100 m. Sites without a geofence: `in_geofence` is omitted and no flag is raised.

## Integrity flags (events are accepted and flagged, never rejected for these)

* `clock_skew`: `|device_timestamp - server now| > 5 min` (strictly; exactly 5 min is fine).
* `impossible_travel`: implied speed > 120 km/h between this event and the tech's latest earlier accepted event (by device time).
  Distance is `ST_Distance` on geography minus both accuracy radii (floored at 0); elapsed time is floored at 60 s so near-simultaneous
  fixes cannot divide by ~0. The first event of a tech is never flagged. Events older than the latest stored event compare with the event before them.
* `mock_location`: the client set `mock_location: true`.
* `out_of_geofence`: `in_geofence` is false.

`shift.integrity_flags` holds the union of flags over check-in and check-out; `shift.in_geofence` / `out_geofence` hold each side's result.

# Capture bundles (`POST /v1/bundles`)

A bundle (scans, voice notes, typed fields, GPS) is signed with the same enrolled device key as shift events, but the signed
object is **the whole request body without `payload_hash` and `signature`** (the "envelope"), so capture time, location,
shift, worker and the file manifest are all covered, not only the manifest.

1. Build the JSON body below *without* `payload_hash` and `signature`.
2. `canonical = CanonicalJson(envelope)` (same algorithm as above: sorted keys, no whitespace, normalised decimals, UTF-8).
3. `payload_hash = lowercase hex SHA-256(canonical bytes)`.
4. `signature = base64( SHA256withECDSA(device_private_key, <the 32 raw bytes of the SHA-256 digest>) )`, DER as produced by Android Keystore.
   (Note: the message that is signed is the 32-byte digest, not the canonical text; ECDSA hashes it once more internally.)
5. Send the envelope plus `payload_hash` and `signature`.

```json
{
  "id": "<client UUIDv7>", "shift_id": "<uuid, optional>", "worker_id": "<uuid, optional>",
  "captured_at": "2026-01-05T04:30:00Z", "lat": 17.385044, "lng": 78.486671, "gps_accuracy_m": 8.5,
  "manifest": {
    "scans": [{ "id": "<uuid>", "doc_type": "bocw_form_page1", "sha256": "<hex>", "content_type": "image/jpeg", "size": 412345 }],
    "voice_notes": [{ "id": "<uuid>", "duration_s": 12.5, "sha256": "<hex>", "size": 90210, "language_hint": "bho", "content_type": "audio/mp4" }],
    "fields": [{ "field_key": "worker.phone", "value": "9000000001", "source": "typed" }]
  },
  "payload_hash": "<hex>", "signature": "<base64 DER>"
}
```

`manifest.voice_notes[].content_type` is optional (default `audio/mp4`); `language_hint`, `shift_id`, `worker_id` are optional;
`manifest.fields[].source` is `typed` or `corrected`. Unknown properties anywhere are rejected (422), because an unsigned-by-intent
extra field could otherwise ride along. At least one scan, voice note or field is required.

Server checks, in order: shape (400/422) -> existing id (same tech and same `payload_hash`: **200** with the existing record and
fresh upload URLs for files still missing; different `payload_hash`: **409 `payload_hash_mismatch`**; another tech: 409
`bundle_id_in_use`) -> `payload_hash` equals SHA-256 of the canonical envelope (**422 `payload_hash_invalid`**) -> device from the JWT is
this tech's active device -> signature verifies against that device key (**422 `invalid_signature`**; nothing is stored, an audit entry
`bundle.create.rejected` is written) -> shift and worker exist and are visible (422) -> stored (**201**). The canonical envelope is
kept encrypted (`capture_bundle.signed_payload_enc`) so the signature can be re-verified later.

## Uploads

The 201/200 response lists `uploads[]` (`kind`, `id`, `url`, `headers`, `expires_at`). The phone sends `PUT url` with exactly the listed
headers (`content-type`, `content-length`, `x-amz-checksum-sha256`, `x-amz-meta-sha256`: all signed, S3 rejects a body that does not hash to the
declared SHA-256). Then `POST /v1/bundles/{id}/uploads/complete`: every file is checked by HEAD (exists, size, content type, SHA-256) and the
response says per file `uploaded | missing | size_mismatch | content_type_mismatch | hash_mismatch | hash_unverifiable`. Verified files enqueue one
OCR job per `bocw_form_page1/2` scan (template `ts_form_xxvii`, page from the doc type) and one ASR job per voice note; repeating the call never
enqueues a second job. Object keys: `bundles/{bundle_id}/scan|voice/{file_id}`.
