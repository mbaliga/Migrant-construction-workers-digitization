# Eligibility engine (milestone 8)

Eligibility is data, not code: rules live in `scheme_rule`, the pure Kotlin `EligibilityEngine` evaluates them, the result is stored in
`eligibility` (one row per worker and scheme) and `GET /v1/me/schemes` only reads those rows. Everything seeded is a PLACEHOLDER that
needs NGO verification against the current TS BOCW notification (`scheme.needs_verification`, `scheme.amount_verified`).

## Evaluation

Input: worker, dependants, nominees, enrollments, schemes, rules, number of `paid` claims per scheme and an `asOf` date.
Output per scheme: `state` (`active | unlocks_on | not_eligible | claimed`), `unlocks_on`, a plain English `reason`, a stable `reason_code`,
the deciding rule, the registration's `valid_until` / `renewal_due_on` and `recheck_on` (the first future date the outcome can change by itself).

* Rules in force on `asOf`: `effective_from <= asOf <= effective_to` (open end allowed). An admin can ask for any date
  (`GET /v1/admin/workers/{id}/eligibility?as_of=`), e.g. the accident date.
* Registration backs a date when an enrollment is `approved` (or has since `lapsed`) and `enrolled_on <= date <= valid_until`: decided by dates, not by the stored status.
  Renewals starting within 30 days after the previous `valid_until` continue the same membership (waiting period and membership years keep counting).
* `unlocks_on = membership start + waiting_days` (days, not calendar years: day 364 locked, day 365 active). No approved enrollment but a captured/submitted one:
  state `unlocks_on` with no date and reason "Unlocks after board approval of the registration".
* Lapsed registration: `not_eligible`, reason "Registration lapsed on <date> - renew to restore" (also for the death benefit, `waiting_days = 0`).
* `min_age` / `max_age` are inclusive and apply to the person named by `applies_to` (worker, each dependant, each nominee). Age comes from the birth date, else the age
  on the form rolled forward from `captured_on` / `age_at_capture`. "Age n on d" means `birth + n years <= d` (29 Feb counts from 28 Feb in common years).
  Worker with only a birth year: 31 Dec of that year (never promises early).
* Several rules or people per scheme: the best outcome wins (active > claimed > unlocks_on, earliest first > not_eligible, most informative reason first).
* Deceased worker (`worker.deceased_on`, stamped by a trigger): worker-level benefits are `not_eligible`; nominee benefits are `active` if the registration was valid on the date of death.
* `not_eligible` is not always a no: `details_missing` (gender, family or a relative's age, school or gender is not written down, and with it somebody might fit), `age_unknown`, `card_date_missing` (the NGO's list says that the card is approved, but nobody wrote its date down),
  and `paused` (the worker took back the yes to `benefit_tracking`; every scheme gets it, nothing else is worked out and no SMS is sent). Apps show these as "we do not know yet".
* Reasons never contain names. The API adds `nominee_display` separately for nominee benefits (audit logged).

## `scheme_rule.conditions` schema (all keys optional)

| key | type | meaning |
| --- | --- | --- |
| `requires` | list of `approved`, `not_lapsed` | registration prerequisites; absent = both. A waiting period or `min_membership_years` implies `approved`. |
| `gender` | `male` / `female` / `other` | the evaluated person (worker, dependant) must have it |
| `relation` | list of strings | dependant / nominee relation must be one of these, e.g. `["spouse"]` |
| `is_student` | boolean | dependant flag must equal it |
| `school_class` | `{"min": n, "max": n}` | numeric class (digits are read from free text such as "Class 7") within the range |
| `disability` | boolean | dependant flag must equal it |
| `max_claims_per_worker` | int 1..100 | once that many claims are `paid` the state is `claimed` (maternity: 2) |
| `unmarried` | `true` | worker rules: nobody is written down as their husband or wife, in the family or as nominee (marriage) |
| `min_membership_years` | int 1..60 | whole years of membership needed (pension) |

Unknown keys or wrong types are rejected with 422 by the admin API (`conditions.<key>` / `unknown_condition|invalid`) and never grant a benefit if they exist in the database.
Several people for one benefit are several rules: birth is for a woman worker, a wife and a daughter, marriage for a woman worker who is not married and a daughter. The sentence that the website and the apps show has to say the same.

## Moving parts

* Queue: `eligibility_recompute` jobs, payload `{"worker_id", "reason", "at"}`, one per worker (dedupe key `eligibility:<id>`), published in the transaction of the change
  by `DomainEvents` (worker, dependant, nominee, enrollment, consent) and, for rule changes, the fan-out job `{"fanout": true, "run_id", "reason", "after"}` which enqueues the next
  batch of workers plus a continuation (`bocw.eligibility.batch-size`).
* Recompute: advisory lock per worker, facts read after the lock, upsert that only writes changed rows. Runs as the `system` RLS role.
* Nightly job (`bocw.eligibility.nightly-cron`, default 01:30 India time, guarded by a session advisory lock): lapse expired registrations (enrollment and worker status
  transitions, audited), recompute workers with `recheck_on <= today`, enqueue `notification` jobs (`scheme_unlocked`, `renewal_due`) once each (`eligibility_notice`), sent through `SmsSender`
  in the worker's language (en, te, hi).
* `GET /v1/me/schemes`: chip `state_chip` = `claim_in_progress` > `renewal_due` (active, registration ends within 30 days, and no new form is on its way; the scheme can still be claimed: `state` stays `active`) > stored state. ETag + `Cache-Control: private, no-cache`.
