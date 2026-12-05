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
test sources. Erasure: `keyService.destroyKeys(workerId)`; afterwards reads throw `KeyDestroyedException` and new writes for that
owner are refused.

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
