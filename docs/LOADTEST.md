# Load test

Goal: find obvious bottlenecks on the three hottest endpoints against the seeded 10k-worker stack, fix them, and record before/after.
Why these three endpoints: see `docs/DECISIONS.md` (Load test).

## What was run

- Dataset: `./gradlew :api:seed` default (10,000 workers, 50 techs, 13 Telangana districts).
- Scenarios (closed loop, 32 virtual users, 10 s warmup, 45 s measured, `loadtest/loadtest.py`):
  - `GET /v1/me/schemes` (worker token, eligibility read on decrypted worker data)
  - `GET /v1/sync` (incremental polls and snapshot pages, tech token)
  - `POST /v1/bundles` (pre-signed single-use bundles: 201 create, plus about 15 % idempotent replays returning 200)
- Fixtures: `./gradlew :api:loadFixtures` (tokens, signed bundle bodies); regenerated on every run because creates are single-use.
- Run it: `loadtest/run.sh <label>` (env `CONCURRENCY`, `DURATION`, `WARMUP`, `PROCS`). Results go to `loadtest/data/results-<label>.json`.

## Hardware caveats (read before quoting numbers)

- One sandbox VM, 4 shared cores. The load driver, the API JVM (`-Xmx1g`, Hikari pool 20) and Postgres 16 all compete for the same cores. Absolute numbers are a floor, not a capacity estimate.
- The driver is a 2-process Python/httpx asyncio client, not k6. The k6 scripts in `loadtest/k6/` (same three scenarios) were written but NOT executed: the sandbox refused to run the downloaded k6 binary. Treat them as untested.
- S3 is a moto stand-in (not used by these three endpoints). Closed-loop numbers hide coordinated omission; latency at fixed arrival rate would differ.
- Variance between runs on shared cores is roughly +/- 10 %.

## Results

Before: `--bocw.audit.max-batch=1` (old one-commit-per-audit behaviour), no JWT verify cache.

| Endpoint | rps | p50 ms | p95 ms | p99 ms | errors |
|---|---|---|---|---|---|
| me/schemes | 327.6 | 101.9 | 138.7 | 155.9 | 0 % |
| sync incremental poll | 99.7 | 154.9 | 214.4 | 243.3 | 0 % |
| sync snapshot page | 73.0 | 211.8 | 320.6 | 385.7 | 0 % |
| bundles replay (200) | 135.2 | 40.6 | 198.3 | 353.4 | 0 % |
| bundles create (201) | 186.6 | 117.2 | 234.1 | 353.7 | 0 % |

After fix 1 (audit group commit):

| Endpoint | rps | p50 ms | p95 ms | p99 ms | errors |
|---|---|---|---|---|---|
| me/schemes | 501.4 | 43.3 | 175.1 | 282.0 | 0 % |
| sync incremental poll | 175.1 | 60.7 | 117.0 | 158.5 | 0 % |
| sync snapshot page | 111.0 | 163.1 | 358.8 | 449.7 | 0 % |
| bundles replay (200) | 192.2 | 41.8 | 207.4 | 321.4 | 0 % |
| bundles create (201) | 206.6 | 68.9 | 228.5 | 364.8 | 0 % |

After fix 1 + fix 2 (JWT verify cache), final:

| Endpoint | rps | p50 ms | p95 ms | p99 ms | errors |
|---|---|---|---|---|---|
| me/schemes | 596.4 | 33.2 | 155.8 | 251.3 | 0 % |
| sync incremental poll | 180.7 | 59.6 | 112.3 | 158.8 | 0 % |
| sync snapshot page | 106.0 | 168.9 | 378.2 | 486.3 | 0 % |
| bundles replay (200) | 174.1 | 40.5 | 227.7 | 366.9 | 0 % |
| bundles create (201) | 204.7 | 69.3 | 244.4 | 404.8 | 0 % |

Net: me/schemes throughput +82 % and p50 -67 %; sync incremental +81 % rps, p50 -62 %; bundle create +10 % rps, p50 -41 %.
Tail latency (p95/p99) is flat or slightly worse on me/schemes and snapshot sync. This is a closed loop: higher throughput means more concurrent CPU work on 4 shared cores, so the tail is dominated by CPU contention and GC, not by waiting. We did not run an equal-offered-load comparison.

## Findings and fixes

1. Audit serialization (fixed). `pg_stat_activity` showed about 18 backends in `Lock:advisory` plus `WALSync`: every audited request took the global audit-chain advisory lock and did its own fsync, capping throughput. Fix: group commit in `AuditService` (leader/follower batching, one lock + one chain read + one batch insert per commit, `bocw.audit.max-batch`, default 200; 1 restores the old behaviour). Durability semantics are unchanged: the caller returns only after commit, a failed batch fails all its callers, chain order equals id order.
2. ES256 verification on every request (fixed). After fix 1 the JVM sat near 194 % CPU with Postgres mostly idle and `IntegerPolynomialP256` prominent in thread dumps. Fix: a 5-minute, 20k-entry verification cache in `JwtService`; a hit is honoured only while `now < exp + skew`; failures are never cached.
3. Not a problem: sync indexes. `change_log_region_txid_idx` / `change_log_entity_idx` already exist (V55); an extra migration was tried and removed.

## Not done / next

- Single global audit chain is still a serialization point (see `TODO-PRODUCTION.md`).
- No run at 1M workers, no fixed-arrival-rate test, no PgBouncer, no replicas.
- k6 scripts unexecuted.

## Seed throughput

`./gradlew :api:seed` (10,000 workers): about 11 s total, about 1,500 workers/s in the bulk COPY phase (about 955/s including reference data, change_log and ANALYZE), on the same 4 shared cores. Linear extrapolation for 1,000,000 workers is about 11 to 12 minutes; that run was NOT performed here. Generation is deterministic for a given `--seed` (identical ids, application numbers and statuses across `--reset` runs; keys and IVs are random).
