# Offline sync (milestone 9)

Field techs work offline. Three endpoints and one review queue make that safe:

| What | Endpoint |
|---|---|
| Pull changes of the tech's region(s) | `GET /v1/sync?since=<cursor>&limit=` (field tech) |
| Flush the offline write queue | `POST /v1/sync/push` (field tech) |
| Versioned writes | `PATCH`/`PUT` on worker, dependant, nominee, enrollment, claim with `version` (body) or `If-Match` |
| Review stale writes | `GET /v1/admin/conflicts`, `GET /v1/admin/conflicts/{id}`, `POST /v1/admin/conflicts/{id}/resolve` (admins, region scoped) |

## 1. The change feed and why the cursor cannot skip rows

`change_log` is written by `AFTER INSERT OR UPDATE` triggers (worker, dependant, nominee, enrollment, consent, claim, site, scheme,
scheme_rule) **in the writing transaction**. Each row has an identity `cursor` and the writer's `txid` (`xid8`).

The trap: sequence values are handed out when a row is inserted, but become *visible* when the transaction commits. If transaction A
(cursor 5) commits after transaction B (cursor 6), a reader that saw B and remembered "cursor 6" would never see A. The same
happens with transaction ids: a transaction can take its txid first and write its row last.

The design that avoids it:

1. The feed is ordered by **`(txid, cursor)`**, not by `cursor`.
2. A page only contains rows with **`txid < pg_snapshot_xmin(pg_current_snapshot())`**. `xmin` is the lowest transaction id that is still
   running (or not yet started) when the page's statement takes its snapshot, so every transaction below it is finished (committed or
   rolled back) and **can never add a row** below the cursor we hand out. Rows of transactions that are still open are simply *not there
   yet* and appear in a later page, at their position in `(txid, cursor)` order.
3. The cursor given to the client is the `(txid, cursor)` of the last row of the page (opaque, base64 of `v1.<txid>.<cursor>`). The next
   page asks for rows `> (txid, cursor)`. New rows always have a txid >= the xmin of an earlier page, so they sort after every cursor already
   handed out. **No row can appear behind a cursor a client holds.**
4. Compaction: a log row is skipped when a later *visible* row exists for the same entity. Payloads are built from the current row anyway,
   so each entity is sent once at its latest state per sync; soft deletes become tombstones (`op: delete`).
   A record that has moved to another district (`PUT /v1/workers/{id}/case/district`, or a form from there) is a tombstone in the one before, and arrives
   whole in the new one.

Tests (`SyncPullTest`): a lower-cursor transaction that commits last, an older-txid transaction that writes its row last (the case a
cursor-only design loses), concurrent writers while a client pages, one row per page.

Operational consequence: one long-running or idle-in-transaction session holds `xmin` back and **delays sync for everybody** (rows are
late, never lost). Production must set `idle_in_transaction_session_timeout` and `statement_timeout` (see TODO-PRODUCTION).

## 2. Request and response

```
GET /v1/sync                      -> first page of an initial sync (initial: true); follow it with since until has_more is false: together the pages are the snapshot
GET /v1/sync?since=<next_cursor>  -> changes since the cursor
```

```json
{ "changes": [ {"entity":"worker","id":"…","op":"upsert","version":4,"region_id":"…","data":{…}},
               {"entity":"dependant","id":"…","op":"delete","version":3,"region_id":"…","deleted_at":"…"} ],
  "next_cursor": "djEuMTIzLjQ1Ng", "has_more": false, "initial": false, "server_time": "…" }
```

Follow `next_cursor` while `has_more`; persist the last `next_cursor` for the next sync. An empty page returns the cursor unchanged.
`limit` 1-500 (default 200). Entities: worker, dependant, nominee, enrollment, claim (region scoped by RLS and by `region_id`) and the
reference data scheme, scheme_rule (global) and site (regional). A site assignment is `worker.current_site_id`.

Payloads are the PII-minimised contract of the tech app. Names and phone numbers of workers in the region are included (the app needs
them); **never**: social category, Aadhaar reference/number (only `aadhaar_last4`), date of birth, addresses, ration card, bank data,
father/husband name, guardian, nominee phone and bank, geofence polygons. Every page writes one `sync.pull` audit entry with counts only.

## 3. Versions, conflicts and the review queue

Every writable row has `version`; the service increments it on each write and compares it under a row lock (`SELECT … FOR UPDATE`). A
stale version means **no write**: the transaction rolls back, a **`conflict_review`** row is created in a separate transaction and the caller
gets `409 application/problem+json`:

```json
{ "type":"…/version_conflict","status":409,"code":"version_conflict","current_version":7,"conflict_id":"…","request_id":"…" }
```

The row holds entity, entity_id, region, `base_version` (what the client edited), `server_version`, `tech_id`/`device_id`/`submitted_by`,
the proposed patch **encrypted under the worker's data key** (so erasing the worker shreds it) and the patch's field names. Nothing is ever
silently overwritten. A **worker** who changes their own record over REST gets the 409 without a review row (no `conflict_id`): they are on the screen,
look again and save again. When a save works, open items of the same person for the same fields are closed as `superseded`. The nominee replace-all (`PUT /v1/workers/{id}/nominees`) is versioned by the *nominee-set version* (`version` from
`GET /v1/workers/{id}/nominees`, the sum of the versions of all the worker's nominee rows, which only grows).

`POST /v1/admin/conflicts/{id}/resolve {"resolution": "keep_server" | "apply_client" | "merge", "merged_patch"?}`:

* `keep_server`: nothing changes, the item is closed.
* `apply_client`: refused with 409 `changed_since` when the record was changed again after the item was made; otherwise the original patch is applied through the normal write path (so validation, RLS, audit
  and recompute events apply). A 422/409 leaves the item open.
* `merge`: `merged_patch` is applied instead.

The detail holds `current_values` next to `proposed_patch`, and `changed_since`; bank accounts show their last digits only. Resolving is atomic with the apply, audited (`conflict.resolve`), and region scoped by RLS. Reading the proposed patch needs `reason` and `view_pii`.

## 4. Batch push

`POST /v1/sync/push {"operations":[{"op_id","entity","entity_id","base_version","patch"}]}` (max 200). `op_id` is a client UUIDv7. Operations
run in order through the same services as REST. Per-operation results:

| status | meaning |
|---|---|
| `applied` | written, `new_version` returned |
| `conflict` | stale `base_version`: nothing written, `conflict_id` + `current_version` |
| `rejected` | validation / permission / not found; `code`, `errors` (field + code, never values) |
| `duplicate` | this `op_id` was received before; the original outcome (`original_status`, `new_version`, `conflict_id`) is repeated and nothing is applied again |

Idempotency: `sync_op(op_id)` is claimed with `INSERT … ON CONFLICT DO NOTHING` before the operation runs and its result is stored after. A first
delivery that crashed and stayed `pending` is taken over after 5 minutes. A retry with corrected content needs a new `op_id`.
