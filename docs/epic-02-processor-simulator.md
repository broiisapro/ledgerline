# Epic 02 — Processor simulator

## Goal

Epic 02 builds `processor-sim`: the simulated card processor and bank rail that every payment in
Ledgerline flows through. It has to be deterministic — the same seed and the same script produce the
same outcomes, the same events and the same settlement file, every run and in any order — because
the rest of the project depends on it for repeatable tests, reproducible demo breaks and
reconciliation that can be reasoned about. It has to be a plain library so the API can embed it, and
it has to be an HTTP service so compose can run it as its own process. And it has to behave like a
rail: charges and refunds that are idempotent on the caller's key, a timeout that still charges the
card, a dispute feed, payouts that settle after a delay, and a settlement CSV per UTC business day
that reconciliation can disagree with on purpose.

The compliance boundary applies here first: only the documented test cards and tokens are accepted,
card data is reduced to brand, last four digits and expiry immediately, and a PAN or CVC never
reaches a stored record or a log line.

## How it works

**Engine.** `ProcessorEngine` is the simulator's own vocabulary; `SimulatedProcessorEngine` is the
only implementation. It keeps one record per idempotency key (`ConcurrentHashMap`), so the first
call with a key decides the outcome and every later call returns the recorded answer — a replay
never creates a second charge, refund or payout. Every random draw is a `SplittableRandom` seeded
from `SHA-256(seed, prefix, key, purpose)` (`DeterministicRandom`), which makes outcomes independent
of call order and stable across restarts. All time comes from the injected `Clock`; nothing in the
module reads the system clock except the sim app's `TimeConfig`.

**Test cards.** `TestCardAllowlist` parses `test-cards.yaml` once per engine. It accepts the five
`pm_test_*` tokens and the five documented PANs, with optional grouping spaces or dashes and an
optional `|MM|YYYY|CVC` (or `|MM|YY|CVC`) suffix, and reduces every match to a `Card` record
(brand, last4, expiry, behaviour, decline code). Anything else is a `test_mode_only` rejection, and
the input string is discarded: the engine stores and returns only the reduced form.

**Operations.** A charge on a success card draws one uniform per key to choose between a random
decline (`do_not_honor`), a timeout, a 5xx and a clean approval; decline cards always decline with
their documented code; the timeout card always approves while telling the caller it timed out; the
dispute card always approves and schedules a dispute. Refunds are partial or full, bounded by the
charge's remaining amount, and declined for an unknown or unapproved charge, a currency mismatch or
an amount over the remainder. Payouts are accepted immediately and resolve once the clock passes
`resolvesAt = createdAt + payout delay`, to `paid` or `failed` by a seeded draw.

**Response faults.** A fault-injected timeout or 5xx is about the response, never about the
operation: the engine records the true outcome and the first response carries a `Delivery` marker
(`TIMED_OUT`, `SERVER_ERROR`), while `lookup(key)` and any later replay return the recorded answer.
That is exactly what FR-1.14's recovery path needs: the caller sees an unknown outcome, then
resolves it by lookup, and never charges again with a new key.

**Events.** The feed is derived from the recorded operations and the clock, so nothing has to be
emitted at the right moment: a dispute is visible as `dispute.opened` once the clock passes its
`openedAt` and as `dispute.won|lost` once it passes `resolvedAt`, and a payout appears as
`payout.paid|failed` at `resolvesAt`. Events are ordered by occurrence then id; the cursor is the
event id, and ids are seed-derived so a replay produces the same feed.

**Settlement.** `settlementCsv(LocalDate)` collects the settled records of one UTC business date
(approved charges and refunds, opened disputes, won-dispute reversals, paid payouts), filters them
to the date of their `occurredAt`, sorts them by occurrence and processor reference, applies the
deterministic corruption and renders the FR-1.23 CSV: exact header, UTF-8, RFC 4180 quoting with
CRLF, RFC 3339 UTC timestamps, `net = gross − fee` computed once when the row is built.

**Corruption.** With the settlement knobs on, records are dropped and duplicated by a draw derived
from the master seed, the business date and the record's own reference, and exactly one record per
date has its gross amount skewed by `settlement-amount-skew-minor` in a seeded direction (its net is
recomputed, so the file stays internally consistent but disagrees with the ledger — the
`AMOUNT_MISMATCH` break the demo injects).

**HTTP app.** `SimHttpApp` serves the engine under `/sim/v1` with snake_case JSON: idempotent
`POST`s (the `Idempotency-Key` header is required), lookups by reference and by key, the event feed,
settlement CSVs (`text/csv;charset=UTF-8`), runtime fault controls, a clock read and a clock advance. A
timeout-injected call holds the response for `delays.timeout-hold-ms` on a virtual thread and then
answers with the true outcome; an injected 5xx answers `500` immediately. Both leave the operation
recorded and resolvable.

**Adapters.** The API reaches the simulator through the frozen `ProcessorClient` port. Embedded mode
runs the engine in-process with the API's injected clock and the `processor-sim.*` settings; HTTP
mode calls `/sim/v1` with the JDK `HttpClient` and configurable connect/read timeouts. Both adapters
share one RFC 4180 settlement parser and one rule: no processor call ever runs inside a database
transaction.

## Key decisions and reasoning

- **Per-key draws instead of one stream.** A single global RNG would make an operation's outcome
  depend on how many other calls happened first, which breaks replay after a restart and makes tests
  order-dependent. Deriving every draw from the seed and the key costs one SHA-256 per decision and
  makes outcomes order-independent.
- **Delivery faults are response metadata.** The alternative — failing the operation — would make
  FR-1.14's recovery meaningless, because there would be nothing to resolve. The engine therefore
  always records the truth first and marks how the first response was (not) delivered.
- **Payouts resolve on the clock, not on a blocking call.** Sleeping inside the request would tie up
  the rail and make tests depend on wall time. Instead the payout stores when it resolves and who
  wins, and both `lookup` and the feed derive the state from the clock; the demo advances the clock
  to make it happen.
- **Fees are flat minor-unit amounts, never percentages** (decision A3). `charge-minor`,
  `refund-minor`, `dispute-minor` and `payout-minor` are configuration; the defaults are 30, 0, 1500
  and 0.
- **Probability fields are named `*Probability`.** The ArchUnit rule that keeps money away from
  floating point matches any `double` field whose name contains `rate`, so the Java components avoid
  that substring while the property keys and the JSON wire names keep the contract's `*_rate`
  spelling via `@Name`/`@JsonProperty`.
- **RFC 4180 means CRLF.** The writer ends every line with CRLF and quotes any field containing a
  comma, a quote or a line break; the API-side parser accepts CRLF and LF so hand-edited files still
  read.
- **Signs are documented, not inferred.** A `CHARGE` is positive, a `REFUND`, `DISPUTE` and `PAYOUT`
  are negative (money leaving the merchant's balance), and a won `DISPUTE_REVERSAL` is positive. The
  dispute's own fee is never reversed.
- **Corruption keys off the record, not its position.** Drop and duplicate decisions are derived from
  the record's reference, so adding another charge to the same date cannot change an earlier
  record's fate; the skew picks exactly one row per date.
- **One settlement parser.** The embedded adapter hashes the generated bytes and the HTTP adapter
  hashes the received bytes through the same parser, so both modes agree on the SHA-256 that
  reconciliation records, and a malformed file fails loudly.
- **The HTTP adapter never retries.** Every call carries the caller's deterministic idempotency key;
  a retry with the same key is safe, a retry with a new key is forbidden, and the recovery worker
  owns the resolution of unknown outcomes.
- **The sim app has its own `TimeConfig`.** The ArchUnit rule that keeps `Clock.systemUTC()` in a
  class named `TimeConfig` exempts it by simple name; the simulator is a second Spring application,
  so it gets its own single touch point rather than reaching into the API's.

## Interfaces for future epics

**Engine API** (`dev.ledgerline.sim`, plain Java, no Spring):

| Method | Notes |
|---|---|
| `Result charge(ChargeRequest)` | first call records; `TIMED_OUT`/`SERVER_ERROR` deliveries still approve |
| `Result refund(RefundRequest)` | partial refunds bounded by the charge; declines carry a code |
| `Result payout(PayoutRequest)` | `PENDING` until the clock passes `resolvesAt`, then `APPROVED`/`FAILED` |
| `Optional<Result> lookup(String key)` | the recorded answer for any operation kind |
| `Optional<Charge> chargeByRef(String ref)` / `chargeByIdempotencyKey(String key)` | full charge record incl. reduced card and dispute |
| `List<Event> events(String afterCursor, int limit)` | ordered feed, opaque cursor, unknown cursor throws |
| `String settlementCsv(LocalDate date)` | FR-1.23 CSV with corruption applied |
| `long simulatedLatencyMillis(String key)` | the sleep the engine applies inside operations |
| `FaultInjection faults()` / `void updateFaults(FaultInjection)` | runtime fault controls |

Decline and failure codes: `test_mode_only`, `do_not_honor`, `charge_not_found`,
`charge_not_approved`, `currency_mismatch`, `refund_exceeds_charge`, `bank_rejected`,
`account_closed`.

**`/sim/v1` endpoints** (internal; not in `openapi/ledgerline.yaml`):

| Endpoint | Shape |
|---|---|
| `POST /sim/v1/charges` | body `{amount_minor, currency, payment_method, object_id?, merchant_ref?, description?}`; `Idempotency-Key` required; answers `{processor_ref, outcome, processor_fee_minor, decline_code, delivery}` |
| `POST /sim/v1/refunds` | body `{amount_minor, currency, charge_ref, object_id?, merchant_ref?}` |
| `POST /sim/v1/payouts` | body `{amount_minor, currency, destination_ref, object_id?, merchant_ref?}` |
| `GET /sim/v1/charges/{ref}` | the stored charge incl. `card {brand, last4, exp_month, exp_year}` and `dispute` |
| `GET /sim/v1/charges?idempotency_key=` | same by idempotency key; `404` when unknown |
| `GET /sim/v1/events?after=&limit=` | `{events: [{id, type, occurred_at, data}], next_cursor}` |
| `GET /sim/v1/settlements/{yyyy-mm-dd}.csv` | `text/csv;charset=UTF-8` |
| `GET/PUT /sim/v1/faults` | the contract's `FaultInjection` shape plus `payout_failure_rate` |
| `GET /sim/v1/clock` | `{now}`; the API reads it at startup to bring the simulator forward to the restored demo instant (never backwards) |
| `POST /sim/v1/clock/advance` | body `{duration_seconds}` (1..31536000); answers `{now, advanced_seconds}` |

Event types: `dispute.opened`, `dispute.won`, `dispute.lost`, `payout.paid`, `payout.failed`.
Outcomes: `approved`, `declined`, `pending`, `failed`. Deliveries: `delivered`, `timed_out`,
`server_error`. Errors are `{code, detail}` with `400`, `404` or `500`.

**Fault configuration keys** (`processor-sim.*`, identical in the sim app and in the API's embedded
configuration; environment overrides in parentheses):

| Key | Default | Meaning |
|---|---|---|
| `seed` (`PROCESSOR_SIM_SEED`) | 20261017 | master seed for every draw |
| `injection.decline-rate` | 0 | probability a success-card charge randomly declines |
| `injection.timeout-rate` | 0 | probability a response is withheld past the caller's timeout |
| `injection.error-rate` | 0 | probability a response is a 5xx |
| `injection.latency-p50-ms` / `latency-p99-ms` | 0 / 0 | simulated call latency anchors (0 disables the sleep) |
| `injection.payout-failure-rate` | 0 | probability the bank rail fails a payout |
| `injection.settlement.drop-rate` | 0 | fraction of settlement records dropped |
| `injection.settlement.duplicate-rate` | 0 | fraction of settlement records duplicated |
| `injection.settlement.amount-skew-minor` | 0 | skew applied to one settlement record per date |
| `fees.charge-minor` / `refund-minor` / `dispute-minor` / `payout-minor` | 30 / 0 / 1500 / 0 | flat per-operation fees |
| `delays.dispute-open-ms` / `dispute-resolve-ms` / `payout-ms` | 2000 / 10000 / 2000 | when disputes and payouts become due |
| `delays.timeout-hold-ms` | 30000 | how long the HTTP app holds a timeout-injected response |
| `clock-start` | unset | pins the sim app's starting instant (tests, deterministic demos) |

**Settlement CSV format** (FR-1.23):

```
settlement_date,record_type,processor_ref,idempotency_key,ledgerline_object_id,merchant_ref,currency,gross_minor,processor_fee_minor,net_minor,occurred_at
```

- `record_type ∈ {CHARGE, REFUND, DISPUTE, DISPUTE_REVERSAL, PAYOUT}`.
- Signs: `CHARGE` positive; `REFUND`, `DISPUTE`, `PAYOUT` negative; `DISPUTE_REVERSAL` positive.
- `net_minor = gross_minor − processor_fee_minor`, except on a deliberately skewed row.
- `occurred_at` is RFC 3339 UTC; `settlement_date` is the UTC date of `occurred_at` (00:00–24:00 UTC).
- Fields containing a comma, a quote or a line break are quoted, embedded quotes doubled; lines end
  with CRLF; a date with no activity is the header alone.

**Adapter selection** (`ledgerline.processor.*` in `application-payments.yaml`):

| Key | Default | Meaning |
|---|---|---|
| `mode` (`LEDGERLINE_PROCESSOR_MODE`) | `embedded` | `embedded` runs the engine in-process; `http` calls `/sim/v1` |
| `base-url` (`PROCESSOR_SIM_BASE_URL`) | `http://localhost:8081` | simulator URL in HTTP mode |
| `connect-timeout` / `read-timeout` | 2s / 10s | JDK `HttpClient` timeouts |

Port mapping: approved → `Approved(ref, fee)`; declined → `Declined(code)`; timeout, connection
error or 5xx → `Unknown(errorClass)`; pending payout → `Unknown("pending")`; lookup, events and
settlement failures throw `ProcessorClientException`. `merchant_ref` travels in the charge request's
`metadata`; a payout's `payoutId` is the simulator object id and its `merchantRef` is the simulated
bank destination.

## Deviations from the plan

- **Payouts are asynchronous.** The frozen `PayoutOutcome` has no pending variant, so the adapters
  map the simulator's `PENDING` to `Unknown("pending")`; Epic 04's payout flow learns `paid`/`failed`
  from the event feed, which is where FR-1.16 puts the bank rail's outcome.
- **Refund settlement rows leave `ledgerline_object_id` and `merchant_ref` empty.** The frozen
  `refund` signature carries neither, so refunds are matched by processor reference and idempotency
  key instead.
- **A payout's `destination_ref` is its `merchantRef`.** The frozen `PayoutRequest` has no
  destination field; the simulator needs one for the settlement row.
- **`/sim/v1/faults` carries `payout_failure_rate` beyond the contract's `FaultInjection` schema.**
  The sim is internal and the schema has no `additionalProperties: false`; the API's demo control can
  ignore the field or pass it through.
- **A non-allowlisted card is a `declined` answer with `decline_code=test_mode_only` over
  `/sim/v1`.** FR-1.11's `400 test_mode_only` belongs to the API's confirm endpoint, which validates
  the card before calling the processor; the sim's own HTTP surface stays a plain outcome.
- **Test-card tokens gained `brand` and `last4`** in `test-cards.yaml` (the values their equivalent
  PANs present), so a token payment has a reduced card just like a PAN payment.
- **The simulator's Spring app has a second `TimeConfig` class.** The ArchUnit rule exempts that
  simple name; the sim is a second application and gets its own single system-clock touch point.

## Known limitations and deferred items

- **State is in memory.** A restart forgets every charge, refund and payout, so a key from before the
  restart is processed as new. Determinism is about replaying the same script from the same start,
  not about persistence; the settlement files of past dates are gone after a restart too.
- **No settlement archive.** `settlementCsv(date)` derives the file from live state; reconciliation
  in compose therefore reads it before the sim restarts, and Epic 08's demo seed keeps that window
  wide.
- **Latency is a real sleep inside the engine.** It is bounded by configuration and off by default;
  a misconfigured p99 (seconds) slows embedded API calls by that much on purpose.
- **Cursor stability under clock advances.** A new event whose `occurredAt` equals a paged event's
  and whose id sorts before the cursor can be skipped by a concurrent reader; the feed is a
  simulation aid, not a transactional log.
- **Refunds do not reverse disputes, and a dispute does not block refunds**; Phase 1's payments flow
  owns that policy.
- **The HTTP adapter maps a 4xx to `Declined`** for charges and refunds. The adapters cannot produce
  one (they always send the key and valid bodies), so it is defensive only; a future caller that
  breaks the contract sees a decline rather than an exception.
- **`/sim/v1` has no authentication.** It is an internal service on the compose network and in the
  hosted demo runs embedded; exposing it would require a gateway.
- **No `/sim/v1` property, race or contract suite.** The engine's unit tests, the endpoint tests and
  the two-adapter contract suite cover the simulator; a Schemathesis run would need a spec, and the
  sim is deliberately outside `openapi/ledgerline.yaml`.
