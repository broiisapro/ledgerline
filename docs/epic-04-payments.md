# Epic 04 — Payments

## Goal

Epic 04 turns the ledger and the processor simulator into a payments product: merchants create
payment intents, confirm them with documented test cards, refund them, receive payouts on a
schedule, and see chargebacks resolved — every one of those movements is a balanced journal entry
written through the same engine, every mutating request is idempotent, and every processor call
happens outside a database transaction with a deterministic idempotency key. The epic's claim is
that the money behind an intent is always explainable: a capture is PENDING until settlement, a
refund is PENDING until its settlement record matches, a payout is encumbered before it leaves,
and a dispute debits a merchant even when it overdraws them, is forced and flagged when it does,
and is reversed except for the fee when the merchant wins.

## How it works

**Intents and the state machine.** `PaymentIntents` owns the `payment_intents` row and the only
transition path, `transition(id, action, actor, reason)` — public and `Propagation.MANDATORY`, so
it always commits with its caller. It validates every move against `PaymentIntentStateMachine`,
updates the row under an optimistic `version` predicate, appends a `payment_intent_transitions`
row with actor and reason, and publishes the contract's event for the action
(`payment_intent.succeeded|failed|canceled`, `dispute.opened|won|lost`) through the transactional
outbox. The three-argument overload of the state machine answers the `dispute_won` case by
returning a disputed intent to the state recorded in `status_before_dispute`; an illegal action is
`409 invalid_state_transition` with the current state and the allowed actions.

**Confirm — two transactions and an outside call.** `POST /v1/payment_intents/{id}/confirm` is
`@IdempotencyManaged` (decision K12): the handler owns its transaction boundaries and stores the
byte-exact response in its final transaction. `PaymentConfirmations.begin` validates the payment
method against the simulator's `test-cards.yaml` allowlist (anything else is
`400 test_mode_only`), reduces the card to brand/last four/expiry before anything is persisted or
logged, records it on the intent, moves the intent to `processing` and opens a
`processor_attempts` row with the deterministic key `<pi_id>:attempt_<n>`. The
`ProcessorClient.charge` call then runs with no transaction open. `finish` records the outcome,
moves the intent to `succeeded` or `failed`, posts the PENDING capture entry (decision K31: Dr
`processor_receivable` gross / Cr `merchant_balance` net / Cr `fee_revenue` fee, the fee from
`FeeCalculator` with the merchant's `fee_bps` and `fixed_fee_minor`) and publishes the event — all
in one commit, together with the stored response. A `processor_outcome = unknown` attempt is
resolved by the recovery worker, never by charging again.

**Recovery.** `PaymentRecovery` claims attempts whose outcome is `unknown` and whose
`next_lookup_at` is due — and stale `pending` attempts a crash left between the call and the
second transaction after a 30-second grace — with `FOR UPDATE SKIP LOCKED`. The claim extends the
capped exponential backoff (1 s, 2 s, 4 s … 60 s on the injected clock), so cooperating instances
never fight over the same attempt. Each claimed attempt is resolved with
`ProcessorClient.lookup(key)` outside any transaction and completed through the same code path the
confirm flow uses; the first completion claims `completed_at`, so an exactly-once completion holds
even when a live request is still finishing. On the demo stack the simulated clock survives an api
restart (decision K45, Epic 08): its offset and instant are persisted and restored before the
recovery worker starts, so an attempt whose `next_lookup_at` was due before the restart is still due
after it and is resolved by lookup, never by a second charge.

**Refunds.** `POST /v1/refunds` refunds the full remaining amount by default or a partial amount,
bounded by the captured amount and the cumulative refunded total (`422
refund_exceeds_captured`). A refund requires the merchant's available balance to cover it, posts
Dr `merchant_balance` / Cr `processor_receivable` in the PENDING layer (decision K31), and moves
the intent to `partially_refunded` or `refunded`. The processor's answer sets the refund's status
(decision K38): an approval becomes `succeeded` with the PENDING entry, a decline becomes `failed`
with the rail's `failure_code`, and an unknown outcome stays `pending` until it is resolved;
reconciliation later moves the entry to POSTED without touching the status. The platform fee is not
returned (the documented default policy `keep_fees`).

**Balances and payout schedules.** `GET /v1/balances` presents the merchant's `merchant_balance`
pending / posted / available per currency in normal-side form, with an inclusive `as_of` that
recomputes from postings. `GET`/`PUT /v1/payout_schedule` read and set a `daily` run at a UTC hour
or `manual`; every merchant is provisioned with a `manual` row in the same transaction that
creates it.

**Payouts — encumber, submit, resolve.** A payout run (manual `POST /v1/payouts`, or the daily
scheduler for `daily` merchants) opens one transaction that takes a Postgres advisory lock per
(merchant, currency), checks the UTC day's unique payout, computes `available` (never PENDING
funds), places an ENCUMBERED hold through the ledger's hold API and inserts the payout row plus
its processor attempt. The bank rail call runs outside every transaction with the key
`<po_id>:attempt_1`; `Unknown("pending")` moves the payout to `in_transit` (decision K24). The
event consumer picks up `payout.paid` (Dr `merchant_balance` / Cr `payout_clearing`, POSTED, hold
released) or `payout.failed` (hold released, no entry) from the feed — the rail's event is the
only source of a terminal state. A worker also re-drives payouts that were created but never
submitted, always with the same deterministic key.

**The processor event consumer.** One consumer (decision K29) reads
`ProcessorClient.events(cursor, limit)` outside any transaction, dispatches each event to every
`ProcessorEventListener` that claims its type, and advances the cursor in `worker_cursors` in the
same transaction as the effects. A redelivered page is a no-op because every listener is
idempotent per event: the payout terminal transition is a guarded update, a dispute is inserted
with `ON CONFLICT (processor_dispute_ref) DO NOTHING`, and resolutions are guarded updates from
`opened`. An unknown cursor (the processor's in-memory state was reset) clears itself and re-reads
from the start, which the idempotent listeners absorb.

**Disputes.** From the feed (FR-1.16, decision K31): `dispute.opened` inserts the `disputes` row
and posts a forced `DISPUTE_DEBIT` — Dr `merchant_balance` amount + the merchant's
`dispute_fee_minor` / Cr `processor_receivable` amount / Cr `fee_revenue` fee — and moves the
intent to `disputed` with `status_before_dispute` kept; the transition reason records it when the
forced debit overdraws the merchant. `dispute.won` posts the `DISPUTE_REVERSAL` (Dr
`processor_receivable` amount / Cr `merchant_balance` amount; the fee is kept) and returns the
intent to its prior state. `dispute.lost` posts nothing and makes the debit permanent with the
intent terminal at `dispute_lost`.

## Key decisions and reasoning

- **The transition API is the cross-workstream seam (K29).** Intents are the only aggregate every
  payments workstream touches, so `PaymentIntents.transition` is the single writer: it records
  the transition, updates the row under optimistic concurrency and publishes the event in the
  caller's transaction. Disputes, refunds and the confirm flow all move intents through it
  instead of writing the table, which is what keeps the timeline and the webhook feed complete.
- **The capture is PENDING, and so is a refund (K31).** Funds become available only when the
  settlement file confirms them (Epic 05), which is how real acquiring works. Balances therefore
  separate pending from posted, `available = posted − |encumbered|` never includes PENDING money,
  and a payout run cannot pay out unsettled funds by construction.
- **Refund statuses follow the rail (K38).** A refund is created `pending`; the processor's answer
  decides `succeeded` or `failed` (with its `failure_code`), and only an unknown outcome stays
  `pending` until it is resolved. The PENDING ledger entry is independent of that word:
  reconciliation moves it to POSTED and keeps the status, so matching a refund never depends on the
  status value.
- **A hold, not a column, reserves a payout's money.** The encumbrance lives in the journal as an
  ENCUMBERED entry against `holds_contra`; the `hold_id` on the payout is only the link. Releasing
  or capturing it is the same lifecycle the hold endpoints use, so a payout cannot lose funds
  outside the books, and a failed payout releases exactly what it encumbered.
- **Advisory lock plus unique index.** The lock serializes the check-compute-hold-insert sequence
  for one (merchant, currency) so the loser sees a clean `422 invalid_request`; the unique
  `(merchant_id, currency, payout_date)` index is the database-level backstop. Both are needed:
  the lock prevents wasted holds and confusing failures, the index makes "one payout per UTC day"
  a data rule rather than an application convention.
- **The rail call is outside every transaction and keyed deterministically (FR-1.19, K24).** The
  processor call happens after the creation commit and before the final transaction, with the key
  derived from the payout id, so a crash, a retry or a second caller can re-submit safely and the
  recovery pass never mints a new key. The payout sits `in_transit` until the feed resolves it.
- **Payouts resolve on the feed, not on a blocking call.** The simulator's bank rail accepts an
  instruction and resolves it on the injected clock; mapping `Unknown("pending")` to `in_transit`
  keeps the HTTP path non-blocking and gives the event consumer the single place where paid and
  failed are decided.
- **One consumer, cursor in the database, effects and cursor in one transaction.** The cursor
  advances only when every event of the page was applied, so a crash re-delivers the page and the
  per-event idempotency absorbs it; that is the same "effect and marker commit together"
  discipline the outbox relay uses.
- **Disputes are forced debits (FR-1.6, K31).** A chargeback takes the money back whether or not
  the merchant has it; `DISPUTE_DEBIT` is a forced entry type, so the funds guard is skipped and
  the overdraw is flagged instead. The won reversal runs through the ledger's unguarded path for
  the same reason a hold release does: the only legal path back must not be rejectable. The fee
  is never reversed.
- **The payout entry is posted unguarded after the release.** The money is already encumbered
  when the rail resolves, so the POSTED entry moves funds the merchant is entitled to; using the
  unguarded path mirrors hold release/capture and keeps a concurrent forced debit from stranding
  the payout.
- **The demo clock outlives the process it belongs to (K45).** Epic 08 persists the simulated
  clock's offset and instant on every `/sim-control/clock/advance` and restores them at startup, so
  a restart never moves business time backwards; that is what lets the recovery worker see an
  attempt that was due before the restart instead of one a month in the future.

## Interfaces for future epics

| Interface / type | Package | Purpose |
|---|---|---|
| `PaymentIntents#transition(id, action, actor, reason)` | `dev.ledgerline.api.payments` | The one writer of intent state; records the transition and publishes the event in the caller's transaction. |
| `PaymentConfirmations#begin/finish` | `dev.ledgerline.api.payments` | The two-transaction charge flow with the outside call in between; reused by the recovery worker. |
| `GET /v1/balances` | `api/…/web/balances` | Merchant pending/posted/available per currency with `as_of`; the dashboard's balances page reads it. |
| `Payouts#create/submit/submitPending`, `PayoutScheduler#runDue` | `dev.ledgerline.api.payouts` | Manual and scheduled payout runs, the rail submission and the crash-recovery pass. |
| `ProcessorEventConsumer`, `ProcessorEventListener` | `dev.ledgerline.api.processor.events` | The single feed consumer and the extension point for new event types (disputes, payouts; a future chargeback-evidence event would add one listener). |
| `PayoutEventListener`, `DisputeEventListener` | `api/…/processor/events`, `api/…/disputes` | Per-event idempotent effects for `payout.*` and `dispute.*`. |
| `worker_cursors.processor_events` | `db` | The feed cursor: one row, advanced only with the effects of the page it covers. |
| PENDING-layer entries for captures and refunds | `ledger-core` / `db` | Epic 05 matches them against settlement records and posts the POSTED settlement entries. |

## Deviations from the plan

- **Payouts are asynchronous (K24).** The frozen `PayoutOutcome` has no pending variant, so the
  adapters map the simulator's `PENDING` to `Unknown("pending")`; the payout learns `paid`/`failed`
  from the event feed, which is where FR-1.16 puts the bank rail's outcome.
- **Disputes have no HTTP surface.** The contract documents no `/v1/disputes` endpoints, so the
  feed consumer is the only path and the `disputes` row plus the intent timeline are the read
  surface. A dashboard view would be additive.
- **The dispute debit and the won reversal post through the ledger's unguarded path.** The debit
  is a forced entry (it may overdraw) and the reversal returns funds the forced debit took; both
  are legal-state transitions, so they use the paths the ledger provides for exactly that.
- **The payout entry is posted unguarded after the hold release**, for the reason above.
- **Recovery of never-submitted payouts lives in the payout worker.** The processor attempts for
  payouts record the deterministic key; the worker re-submits any `pending` payout, which is a
  no-op at the rail for an instruction it already holds.
- **`PUT /v1/payout_schedule` accepts but does not consume `Idempotency-Key`.** The idempotency
  filter owns mutating `POST` and `PATCH`; the operation is an upsert, so an identical body is
  naturally idempotent. The header stays declared so clients and the contract validator see it.
- **A dispute fee of zero produces a two-posting entry.** The `fee_revenue` posting is omitted
  when the merchant's `dispute_fee_minor` is 0, because both the entry validator and the database
  reject a zero posting.
- **`payout_schedules` is the schedule.** V1's `merchants.payout_mode` column is not read; the
  provisioning listener writes the `payout_schedules` row in the merchant's creation transaction.

## Known limitations and deferred items

- **Settlement is Epic 05.** A capture and a refund stay PENDING (and unavailable) until the
  reconciliation run matches their settlement records and posts the POSTED settlement entries and
  processor fees; the end-to-end test therefore funds the merchant's available balance with a
  manual POSTED entry before exercising a refund and a payout.
- **The daily scheduler and the recovery pass are in-process.** They are safe with several
  instances (the advisory lock, the guarded transitions and `SKIP LOCKED` cooperate), but no
  external job runner drives them; compose and the hosted demo run the API's own schedulers.
- **The feed is a simulation aid, not a transactional log.** A clock advance that reveals an event
  whose `occurred_at` ties a paged event's can be skipped by a concurrent reader (documented in
  Epic 02); the consumer clears and re-reads when the processor no longer knows its cursor.
- **Dispute outcomes are final and rail-driven.** There is no operator override before Phase 2, and
  a lost dispute is terminal: the intent is `dispute_lost` and the debit stays.
- **Refunds do not reverse disputes and a disputed intent is not refundable.** Phase 1 leaves
  chargeback-plus-refund policy to later work, as the simulator's own documentation notes.
- **The charge's platform fee is not reversed by a dispute.** The dispute fee is a separate flat
  chargeback fee; the original processing fee follows the settlement record at reconciliation.
- **A payout's `processor_ref` is known from the feed, not from submission.** The simulator answers
  `pending` without a reference, so the payout row only carries one after `payout.paid|failed`.
- **Balances beyond the merchant balance are not presented by the API.** `GET /v1/balances` covers
  `merchant_balance`; the other chart accounts are visible through the ledger endpoints.
