# Epic 05 — Reconciliation

## Goal

Epic 05 makes the ledger answer for the processor's money. Every night the simulated processor produces a
settlement file per UTC business date; reconciliation fetches that file, stores it, matches every record
to the ledger, posts the entries that turn a captured payment from PENDING into POSTED funds (minus the
processor's own fee), and reports every disagreement as a break with both sides. The job is idempotent by
database guard rather than by convention: re-running a date can never post a second settlement entry, and
two runs racing on the same reference settle it exactly once. Business dates are UTC, so a charge late on a
Toronto evening belongs to the next day's file. The epic also proves the whole path end to end — two real
charges and a partial refund through the payments endpoints, one reconciliation run, zero breaks, a zero
trial balance — and the same flow against a deliberately corrupted file with one break of each kind.

## How it works

**Running a date.** `ReconciliationService.run(LocalDate)` fetches the settlement file through
`ProcessorClient.settlement(date)` before it opens any transaction (FR-1.19), then hands the file to one
transaction through `MerchantLedgers.inRetryingTransaction`, so a concurrency conflict re-runs the whole
reconciliation with the shared retry policy. `fetch` and `apply` are separate so the HTTP handler can use
its managed idempotency transaction: fetch outside, then run and store the response together.

**Claiming the run.** `recon_runs (settlement_date, run_type)` is unique: the bank rail sends its own
settlement file, so a date can have one `card` run and one `rail` run. The claim is an
`INSERT … ON CONFLICT DO NOTHING`, followed by a `SELECT … FOR UPDATE` of the date's card run. The insert
waits for a concurrent run of the same date to commit, and the second statement then reads and locks that
run's row, so the later run gets its stored report. A run that is already `completed` is a replay: `run()` returns the report saved in the run row
(`matched_count`, `breaks_count`, `summary`) and posts nothing. That is the normal path for a retried or
duplicated request, a second idempotency key for the same date, and a scheduler overlap.

**Importing the file.** Every CSV row is stored in `settlement_records` with the position it occupied in
the file (`record_no`, unique per run). The row keeps the file's identity columns (processor reference,
idempotency key, object id, merchant reference), its currency, its gross/fee/net amounts and its
`occurred_at`. The unique position is what makes an import run once: a replay cannot duplicate a row.

**Matching.** A record is matched by `processor_ref` with the `idempotency_key` as the fallback:
`CHARGE` against `processor_attempts` (kind `charge`, outcome `approved`) joined to `payment_intents`;
`REFUND` against `refunds` (an approved refund has the rail's reference and its posted entry);
`PAYOUT` against `payouts` (status `paid`); `DISPUTE` and `DISPUTE_REVERSAL` against
`disputes.processor_dispute_ref` (a reversal must be won). The record type's documented sign is applied
before comparing amounts: `CHARGE` and `DISPUTE_REVERSAL` are positive, `REFUND`, `DISPUTE` and `PAYOUT`
are negative.

**Classifying exactly once.** One verdict per record, in this order: a reference already seen earlier in
the file is a `DUPLICATE`; a record with no ledger item is `MISSING_IN_LEDGER`; a different currency or
gross amount is an `AMOUNT_MISMATCH`; a reference another run already matched (re-compared on amount and
processor fee) or an item whose settled-entry column is already set is a `DUPLICATE`; otherwise the record
settles. Every break stores the settlement side and the ledger side as JSON, and `recon_breaks.record_id`
is unique, so a record can be classified once. After the records, the ledger items of the business date
that no record represented — approved charge attempts, approved refunds, paid payouts, opened disputes,
won reversals — become `MISSING_IN_SETTLEMENT`, each with its ledger side. That scan is also why a
skewed or duplicated record does not additionally produce a missing break for the same item: naming an
item is enough to represent it.

**Settling.** A matched `CHARGE` gets one `SETTLEMENT` entry: the capture's PENDING postings
are negated, equal POSTED postings are written, and the processor's own fee is booked as POSTED
`Dr processor_cost` / `Cr processor_receivable`. A matched `REFUND` gets the entry that negates its
PENDING postings and writes them POSTED. `DISPUTE`, `DISPUTE_REVERSAL` and `PAYOUT` are matched without new
entries, because their ledger effect was already posted when the object was processed. The settlement
entries go through the engine's unguarded write path: the money is already encumbered by the capture, so
the FR-1.6 funds guard must not reject the only legal way to make it available. Funds become `available`
only here; before settlement the merchant's balance shows the capture in its pending presentation and
nothing available.

**The database guards.** Two mechanisms, not application counters, make the settlement exactly-once.
`payment_intents.settlement_entry_id` and `refunds.settlement_entry_id` are written with
`UPDATE … SET settlement_entry_id = ? WHERE id = ? AND settlement_entry_id IS NULL`; a zero-row update
means another writer settled the item between the read and the write, so the run raises a concurrency
conflict, the transaction rolls back (including the entry it had just posted) and the retry reclassifies
the record as a duplicate. The unique `(run_id, record_no)` on `settlement_records` and the unique
`record_id` on `recon_breaks` make the import and the classification one-shot as well. The settlement
itself is append-only: PENDING is never updated to POSTED, the PENDING postings are negated and new
POSTED postings are inserted.

**UTC business days.** A ledger item belongs to the UTC date of its own timestamp: an attempt's
`created_at`, a refund's `created_at`, a payout's `paid_at` (the rail's resolution instant carried by
the `payout.paid` event; a row the event never stamped falls back to `updated_at`), or a
dispute's `opened_at`/`resolved_at`. `[D 00:00, D+1 00:00) UTC` is the whole window. A charge at
23:30 America/Toronto in February is 04:30 UTC the next day, and the next day's run is the one that
sees it; the local date's run has nothing to report.

**The HTTP surface and the schedule.** `POST /v1/reconciliation/runs {settlement_date}` is
idempotency-managed: the file is fetched before the transaction, the run and the stored response commit
together, and the response is rendered at the request's API version by the same version chain the GET
endpoints use. `GET /v1/reconciliation/runs` lists newest date first with a cursor;
`GET /v1/reconciliation/runs/{id}` serves the report; `GET …/breaks?type=` filters the breaks; and
`GET …/breaks.csv` serves RFC 4180 with the documented header. The optional fields of a break are omitted
when the side does not exist rather than sent as null, because the contract's schema is not nullable.
`ReconciliationScheduler` polls on a fixed delay and, once the injected clock's UTC time passes 06:00,
reconciles the previous UTC business date once per simulated day; the scheduler only wakes the work up,
the service owns the fetch and the transaction. Every classified break increments
`ledgerline.recon.breaks{type}`, and a completed run publishes `reconciliation.completed` to the outbox for
each merchant the run touched, with the run report as the event's canonical object.

**Tests.** `ReconciliationRunIT` builds the ledger side with fixtures and covers a clean match, a
simulator-corrupted file with one break of each produced kind, a record with no ledger side, an in-file
duplicate reference, and payout/dispute records matched without entries. `ReconciliationRerunIdempotentIT`
asserts the balances before and after settlement, the identical replay and exactly one settlement entry
under two racing runs. `SettlementCutoffTest` proves the UTC business day. `ReconciliationHttpIT`
contract-validates the whole HTTP surface, the replay, the 422/404/400 cases, the metric and the event.
`ReconciliationSchedulerIT` drives the worker with a movable clock. `EpicFiveFlowIT` runs the real
confirm/refund endpoints and reconciles the resulting file, clean and corrupted.

## Key decisions and reasoning

- **Breaks carry both sides and a stable classification order.** A consumer needs to see the file row and
  the ledger item in one place, and a report whose classification depends on iteration order is not
  reproducible. The order (in-file duplicate → missing ledger side → amount/currency → already settled →
  settle) puts the most specific diagnosis first: a skewed record is a mismatch even if the item is also
  already settled by an earlier run, and a repeated reference is a duplicate before any ledger lookup.
- **Duplicate is defined against the file and against prior runs.** FR-1.24 names both cases. In-file
  duplicates are caught by the seen-reference set; prior-run duplicates compare the prior matched
  record's amount and processor fee, so a record that changed between files is a mismatch, not a silent
  duplicate.
- **The settled-entry columns are the concurrency control.** Reading the column and deciding in Java would
  leave a window in which two runs both decide to settle. The conditional update closes it: the database
  refuses the second write, the run retries, and the retry sees the item settled. The entry posted before
  the losing update is rolled back with the transaction, so the retry cannot leave an orphan.
- **Re-playing a completed date is the honest answer to a changed file.** A settlement file is evidence
  the ledger has already committed to; a second, different file for a reconciled date cannot be applied
  without un-settling, which the append-only journal does not allow. The first fetch wins, and a changed
  file needs investigation rather than a silent rewrite. This is why the replay returns the stored report.
- **Settlement is a new entry, not an update.** The journal is append-only; PENDING becomes
  POSTED by negating the PENDING postings and inserting POSTED ones, which leaves an auditable trace of
  both layers and is enforceable by the same balance triggers as every other entry.
- **An approved refund is identified by its processor reference and posted entry.** An approved
  refund is `succeeded`; reconciliation still matches on the rail's reference and the PENDING
  entry, because those are the facts that say the refund exists at the processor. The run moves that
  entry to POSTED and does not change the payments workstream's state machine.
- **Refund settlement books no processor fee.** FR-1.12 names the processor-fee rule for charges only,
  and a refund's settlement only moves it to POSTED. The simulator's refund fee defaults to zero; a
  non-zero refund fee is not booked, which is recorded below.
- **Missing-in-settlement uses ledger timestamps, not the file.** The file is where the money is, but the
  ledger decides which business date an item belongs to; using the file's own date would hide an item that
  the file dropped. The attempt, refund, payout and dispute timestamps are the ledger's UTC facts. A
  payout's is its `paid_at`, the rail's resolution instant from the processor event, so an event
  applied after midnight still belongs to the date the rail resolved the payout; only a row without
  `paid_at` falls back to `updated_at`.
- **The event is per merchant.** A domain event names a merchant and webhook endpoints are merchant-scoped,
  while a reconciliation run is platform-wide over one settlement file. Publishing one event per merchant
  represented in the run (matched or broken) keeps both shapes true; a run over an empty file represents
  no merchant and emits nothing.
- **The corruption e2e searches the seed space.** The simulator derives both processor references and
  corruption draws from its seed, and the payments flow chooses the idempotency keys. After the real
  charges exist, the test looks for a seed whose corrupted file drops one record, duplicates one and skews
  a surviving one, then reconciles with that seed. The outcome is the documented break shape while every
  call still goes through the real endpoints and the real simulator.

## Interfaces for future epics

| Interface / type | Package | Purpose |
|---|---|---|
| `ReconciliationService#run(LocalDate)` | `dev.ledgerline.api.recon` | Fetch plus transaction for a scheduler or a caller with no HTTP idempotency. |
| `ReconciliationService#fetch` / `#apply` | `dev.ledgerline.api.recon` | The split a managed-idempotency handler needs: fetch outside the transaction, run inside it. |
| `ReconciliationService#findRun` / `#runs` / `#breaks` / `#breaksCsv` | `dev.ledgerline.api.recon` | The read surface behind the HTTP endpoints. |
| `ReconRun`, `ReconBreak`, `ReconBreakType`, `ReconBreakCsvRow` | `dev.ledgerline.api.recon` | The report's domain shapes; the web package maps them to the contract. |
| `ReconciliationRepository` | `dev.ledgerline.api.recon` | Run claim, record import, ledger-side reads, settled-entry conditional updates, break queries. |
| `ReconciliationScheduler` | `dev.ledgerline.api.recon` | Daily 06:00 UTC worker on the injected clock; `runDue()` is directly callable by tests. |
| `ReconBreakCsvRow` + `ReconCsv` | `dev.ledgerline.api.recon` | One CSV row per break and the RFC 4180 writer with the documented header. |
| `V400__reconciliation_run_records.sql` | `db/src/main/resources/db/migration` | `settlement_records.record_no` (unique per run) and `recon_breaks.record_id` (unique). |
| Metric `ledgerline.recon.breaks{type}` | Micrometer | One increment per classified break, replays excluded. |
| Event `reconciliation.completed` | Outbox | The run report, published once per represented merchant in the run's transaction. |
| `POST /v1/reconciliation/runs` … `/breaks.csv` | `dev.ledgerline.api.web.recon` | The contract's reconciliation paths, contract-validated. |

## Deviations from the plan

- **The dropped-record break is `MISSING_IN_SETTLEMENT`, not `MISSING_IN_LEDGER`.** FR-1.24 defines
  `MISSING_IN_SETTLEMENT` as "a ledger item in that business date with no record" and
  `MISSING_IN_LEDGER` as the opposite; a dropped file record therefore produces
  `MISSING_IN_SETTLEMENT`. The original example output names
  `MISSING_IN_LEDGER` for that case; the implementation follows FR-1.24 and the dashboard's mock data,
  and the end-to-end test asserts `MISSING_IN_SETTLEMENT=1 DUPLICATE=1 AMOUNT_MISMATCH=1` for the
  simulator's drop/duplicate/skew corruption.
- **A re-run of a completed date reuses the first fetch's file.** FR-1.24 requires re-runs to be
  idempotent; it does not say what a *different* file for the same date means. The run row keeps the first
  SHA-256 and the stored report, so a changed file is ignored with the same report rather than applied
  over already-posted entries.
- **`POST /v1/reconciliation/runs` renders its response itself.** The version advice runs after the
  handler returns, but managed idempotency must store the rendered bytes inside the final transaction, so
  the controller uses the same object mapper and version chain as every other managed handler.
- **The scheduler polls instead of using a cron expression.** A cron fires on the wall clock, and the
  project's business time is the injected (simulated) clock; the fixed-delay poll reads that clock and
  runs the previous UTC business date once per simulated day.
- **The reconciliation event is per merchant.** `DomainEvent` requires a merchant and the webhook
  endpoints are merchant-scoped; the run itself is not. One event per represented merchant is the only
  shape that satisfies both.
- **A break's absent side is omitted.** The contract's optional break fields are typed without `nullable`,
  so the response records use `@JsonInclude(NON_NULL)` and a `MISSING_IN_LEDGER` break simply has no
  `ledger_gross_minor`, no `entry_id`, and no ledger side.
- **The corruption e2e picks a seed at runtime.** The processor references are fixed by the payments
  flow's idempotency keys, so the seed that produces the exact documented corruption is found by a
  bounded search after the charges exist; the reconciliation itself is unchanged.

## Known limitations and deferred items

- **A changed settlement file for an already-reconciled date is not applied.** The run replays its first
  report. Investigating a corrected file means a manual reconciliation process, which Phase 1 does not
  have; the run's `file_sha256` is the place to start.
- **Reconciliation runs and reports are platform-wide.** The contract's run and break schemas carry no
  merchant id and the list has no filter, so a merchant-authenticated read returns the platform report.
  A per-merchant reconciliation view is a later phase.
- **A refund's processor fee is not booked.** FR-1.12's processor-fee rule is written for charges, and
  settlement only moves a refund to POSTED; the simulator's refund fee defaults to zero. A non-zero refund fee would
  stay unbooked until a documented accounting rule exists.
- **A refund's status belongs to the payments flow.** An approved refund is `succeeded`, a
  declined one `failed` and an unresolved one `pending`; reconciliation matches on the rail's reference
  and posted entry and leaves the status alone. The refund's ledger entry does move to POSTED at
  settlement.
- **The ledger-side business date trusts the API-side timestamps.** Attempts and refunds are bucketed by
  the timestamps the payments flow writes from the injected clock; a payout's `paid_at` is the rail's
  resolution instant carried by the processor event, and disputes by their own opening/resolution
  instants. A flow that wrote wall-clock defaults instead would need fixture normalization; the tests set
  the clock explicitly.
- **Disputes and payouts are matched by fixtures, not by the end-to-end flow.** The full payment flow
  covers charges and refunds; dispute and payout records are proven against hand-built rows and scripted
  files because the Epic 04 flow owns their lifecycle.
- **A clock that jumps several days reconciles only the most recent previous date.** The scheduler tracks
  the last date it ran; an idle demo that advances a week runs the last day, not every skipped day.
- **The scheduler is in-process.** Two API instances cooperate because a run is idempotent per date, but
  there is no external job runner.
- **The CSV leaves file-only columns empty for a ledger-side break.** A `MISSING_IN_SETTLEMENT` row has
  no `processor_fee_minor`, `net_minor` or `occurred_at` because no file row exists; the header stays the
  documented one and the empty cells are the honest representation.
