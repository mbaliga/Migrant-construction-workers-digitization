# Crypto, audit and log hygiene (api module)

## Keys

| Key | Where it lives | Used for |
|---|---|---|
| Master key (`BOCW_MASTER_KEY`, base64, 32 bytes; falls back to `CRYPTO_MASTER_KEY`) | env / KMS | wraps data keys (AES-256-GCM, AAD = key id + owner + purpose) |
| Data key, per worker and purpose | table `data_key` (wrapped) | `worker_data`, `aadhaar`, `social_category`: three independent keys per worker |
| Blind-index key (`BOCW_BLIND_INDEX_KEY`, base64, >= 32 bytes) | env / KMS | HMAC-SHA256 for every `_bidx` column; deliberately not a worker key so lookups work before the worker row exists |

`bocw.crypto.provider=local` (default) selects `LocalKeyService`; `aws-kms` selects `AwsKmsKeyService`, a stub that throws
`UnsupportedOperationException` (PLACEHOLDER, see TODO-PRODUCTION).

Dependants and nominees are encrypted under their **worker's** key (owner = worker id), so one `destroyKeys(workerId)` erases the
whole family.

## Ciphertext format (`FieldCipher`)

`0x01 | key id (16 bytes) | IV (12 random bytes) | ciphertext | GCM tag (16)`. AAD = `table|column|row id`, so a blob copied to
another row, column or table fails authentication. Errors are typed: `KeyDestroyedException` (crypto-shredded),
`KeyMismatchException` (another owner/purpose), `CiphertextTamperedException`, `MalformedCiphertextException`.

## Objects (scans, voice notes, spoken questions, worker TTS clips)

Stored objects are encrypted by the api, not only by the bucket (V82, `crypto/ObjectCipher`, `capture/storage/EncryptedObjects`).

- **Upload path.** Phones (and the ml-worker for worker clips) PUT plaintext to a presigned URL for the *staging* key
  `incoming/<base key>` only. On `uploads/complete` (bundles), `queries/{id}/complete` (spoken questions) or the tts result (worker
  clips) the api reads the staged bytes, checks size and SHA-256 of the bytes themselves, encrypts them and writes the result to a
  new **sealed key** `<base key>~<seal id>`. The row stores that key and the encrypted object key; the staging copy is deleted after
  the commit (failures are queued as an `object_delete` job). A sealed key is fresh per seal, so two concurrent completions never
  overwrite each other's ciphertext; the loser's object is deleted.
- **Format.** `BOCWOBJ` (7) | 0x01 | IV (12) | AES-256-GCM ciphertext + tag. A random 256-bit **object key** per object; AAD =
  `bocw-object/v1|<sealed key>` (an object copied to another key fails).
- **Wrapping.** The object key is encrypted with `FieldCipher` into `<table>.content_dek_enc` (AAD `table|content_dek_enc|row id`) under
  the owner's `worker_data` key, or the bundle's `bundle` key while no worker is attached. `attachWorker` re-encrypts only
  `content_dek_enc` (the object is not rewritten) and then shreds the bundle key. `destroyKeys(worker)` therefore makes every object
  of the worker unreadable at once, wherever copies live (versions, replicas, backups).
- **ml-worker.** It never gets keys or storage URLs for these objects: a claimed ocr/asr/asr_query job carries `content_path`
  (`/internal/v1/jobs/{id}/content`); the api decrypts and streams the bytes to the worker holding the job's lease (`X-Ml-Worker-Id`),
  `Cache-Control: no-store`, audited as `job.content_read`. 410 once the owner was erased or the object was tampered with.
- **Phones.** A worker clip's `url` is `/v1/voice/tts/{id}/audio` (decrypted by the api for that worker only). Public clips (catalog
  phrases with non-PII parameters) stay plaintext and shared (CHECK `tts_clip_public_plain_ck`).
- **Spoken questions.** `content_dek_enc` is nulled when the question is transcribed (or its job dies), so the audio is unreadable even
  before its deletion succeeds.
- **Legacy.** Rows uploaded before V82 have no `content_dek_enc`; their objects are refused (410), never served as plaintext
  (TODO-PRODUCTION: one-off re-encryption).

## Erasure order

`WorkerService.erase` (and `POST /v1/admin/bundles/{id}/erase` for bundles never linked to a worker): audit -> **destroy keys first**
(the worker's, and the keys of every bundle linked to them) -> one transaction clears rows and identifiers and **enqueues the object
deletion** (`object_delete` job, committed with the erasure, 12 attempts with exponential backoff, each key's base and staging
relatives included) -> sessions revoked. Crypto-shred covers the objects even while the deletion lags or fails; a dead deletion job is
audited (`objects.delete_failed`) and keeps its keys for a manual re-run.

## Key cache and cross-node eviction

`LocalKeyService` caches unwrapped keys (5 min TTL). `destroyKeys` evicts the owner locally and sends
`NOTIFY bocw_key_destroyed '<owner id>'` (delivered on commit; also sent when nothing was left to destroy, so a retried erasure clears
caches a lost notification left behind). Every node runs a `KeyEvictionListener` on its own unpooled connection that `LISTEN`s and
evicts the owner as the notification arrives. While that connection is down the node **does not trust its cache** (`cacheTrusted =
false`: every read goes to `data_key`) and on reconnect it starts from an empty cache, so a missed notification can never keep a
shredded key alive. Recently evicted owners are tombstoned so a read racing the destruction cannot re-cache the key.
`bocw.crypto.cache-eviction-listener=false` disables the listener (single-node development only).

## Using it from a repository

```kotlin
@Repository
class WorkerRepository(private val jdbc: JdbcTemplate, private val cols: EncryptedColumns) {
    fun insert(id: UUID, regionId: UUID, name: String, phone: String?) {
        val rc = cols.forRow(table = "worker", rowId = id, workerId = id)   // dependant: table="dependant", rowId=depId, workerId=parent
        jdbc.update("INSERT INTO worker (id, region_id, full_name_enc, name_bidx, phone_enc, phone_bidx, status) VALUES (?,?,?,?,?,?,'draft')",
            id, regionId, rc.enc("full_name_enc", name), cols.blind.name(name), rc.enc("phone_enc", phone), cols.blind.phone(phone))
    }
    fun phoneLookup(raw: String) = jdbc.query("SELECT id FROM worker WHERE phone_bidx = ?", ..., cols.blind.phone(raw))
}
```

Rules: always encrypt/decrypt through `EncryptedColumns` (the purpose is chosen from the column name: `aadhaar_ref_enc` ->
`aadhaar`, `social_category_enc` -> `social_category`, everything else `worker_data`); null in, null out; use the column's real
name so the AAD matches. Blind-index helpers normalise with the shared-model normalisers (`phone`, `name`, `rationCard`,
`aadhaar`, `token(label, raw)`), so formatting variants hit the same index. Key creation runs in its own transaction (a rolled
back business transaction never strands ciphertext whose key vanished). A full reference is `WorkerPiiTestRepository` in the
test sources. Erasure: `keyService.destroyKeys(workerId)`; afterwards reads throw `KeyDestroyedException` (on every node at once, see "Key
cache") and new writes for that owner are refused.

## Audit

`AuditService.record(action, entity, entityId?, reason?, detail?)` fills actor, IP and request id from the security/request
context (`recordAs(AuditActor.SYSTEM, ...)` for jobs). Rows are chained: `row_hash = SHA-256(prev_hash || canonical fields)`,
first `prev_hash` = 32 zero bytes, appends serialised by `pg_advisory_xact_lock`, written in their own transaction (an access is
logged even when the caller rolls back). `detail` takes non-personal string metadata only. Annotate bean methods with
`@Audited(action = "view", entity = "worker", idArg = 0)` to log before the method runs. `GET /v1/admin/audit/verify`
(super_admin) re-walks the chain and reports the first broken row id.

## Logs

`logback-spring.xml` writes JSON (`ts`, `level`, `logger`, `msg`, `request_id`, `stack_trace`). Every string in the line passes
through `LogScrubber` (Aadhaar, phones, emails, bearer/JWT, long digit runs, base64 blobs, `key=value` for sensitive keys, and
whole-field masking for structured fields with sensitive names). `AccessLogFilter` logs method, path, status and duration only: never
bodies, query strings or headers. The scrubber is a safety net; do not log personal data in the first place.
