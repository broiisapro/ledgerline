# Ledgerline architecture

## 1. What it is

Ledgerline is a double-entry ledger and payments API with a merchant dashboard, built entirely as a simulation: test cards only, no real card data, no real money, no PCI scope. Its central claim is that the books cannot be unbalanced, and every invariant behind that claim is enforced in at least one place and proven by a named test.

**Compliance boundary.** Ledgerline is a simulation. It never touches real card data, real money, or a real payment network. It accepts only a fixed allowlist of documented test card numbers and test payment-method tokens; any other card number gets `400 test_mode_only`. Card numbers are never persisted or logged, only brand and last four digits. Nothing here is in PCI DSS scope, and the project makes no claim of PCI compliance.

## 2. Modules

| Module | Responsibility | Depends on |
|---|---|---|
| `build-logic` | Convention plugins `ll.java`, `ll.spring-app`, `ll.integration-test`, `ll.property-test` (toolchain 25, locking, test source sets) | Gradle |
| `ledger-core` | Pure Java domain: `Money`, `CurrencyCode` + exponent table, `AccountType`/`NormalSide`, `Layer`, `EntryType`, `EntryRequest`/`PostingRequest`, `EntryValidator`, `BalanceMath`, `FeeCalculator`, `FxMath`, `PaymentIntentStateMachine`, the `LedgerService` port, `InMemoryLedger` reference model, test fixtures | JDK only |
| `db` | Flyway SQL migrations, roles, grants, triggers; committed jOOQ classes (`dev.ledgerline.db.jooq`); `jooqCodegen` task (Testcontainers + Flyway) | Flyway, jOOQ |
| `processor-sim` | `ProcessorEngine` (charges, refunds, disputes, payouts, deterministic fault injection, settlement CSV); the simulated bank rail for money requests in `dev.ledgerline.sim.rail`; `SimHttpApp` on port 8081; `test-cards.yaml` | `ledger-core` (Money, CurrencyCode) |
| `api` | Spring Boot app: HTTP, persistence, workers, seed. Packages `dev.ledgerline.api.{ledger,payments,payouts,disputes,processor,rails,iso20022,risk,idempotency,outbox,streaming,readmodels,webhooks,recon,versioning,auth,web,sim,seed,common}`; the demo clock lives in `dev.ledgerline.api.sim` (`SimControlService`, `SimulatorControlClient`, `WebhookSinkClockClient`, `DemoClockStore`, `DemoClockRestorer`) | `ledger-core`, `db`, `processor-sim` (embedded mode) |
| `loadtest` | Gatling simulations, feeders, `summary.json` writer | HTTP only |
| `openapi/ledgerline.yaml` | Design-first OpenAPI 3.0.3 contract; source of truth for controllers, contract tests, Schemathesis and dashboard types | — |
| `dashboard` | React SPA; types produced from the spec by `openapi-typescript`; MSW mocks from spec examples | spec |
| `tools/webhook-sink` | Node reference webhook consumer using the `standardwebhooks` library | — |

## 3. Request lifecycle (payment happy path)

1. `POST /v1/payment_intents/{id}/confirm` with `Idempotency-Key`. Authentication resolves the merchant from the bearer key.
2. **Idempotency filter** claims `(merchant, key)` in a short transaction: `INSERT … ON CONFLICT DO NOTHING` with lease `locked_until`. Outcomes: `New`, `Replay(stored response)`, `InProgress` (409), `Mismatch` (422).
3. **Risk check** in a transaction of its own: collect the facts, evaluate the rules, store the decision. `ALLOW` continues, `REVIEW` waits for a person, `BLOCK` fails the payment; neither of the last two reaches the processor.
4. **tx1:** intent → `processing`; `processor_attempts` row with deterministic processor key `pi_…:attempt_1`, outcome `pending`.
5. `ProcessorClient.charge(…)` **outside any transaction** (embedded engine or HTTP to `processor-sim`).
6. **tx2:** record outcome; intent → `succeeded` (or `failed`); `LedgerService.post` writes the PENDING-layer capture entry; `EventPublisher.publish(payment_intent.succeeded)` writes an `outbox_events` row; `IdempotencyStore.complete` stores the byte-exact response. One commit.
7. On timeout/5xx the attempt is left `processor_outcome=unknown`; the **recovery worker** looks up by processor idempotency key with capped exponential backoff and finishes tx2 from the processor's answer. It never re-charges with a new key.
8. **Outbox relay** claims events with `FOR UPDATE SKIP LOCKED`, fans out to `webhook_deliveries`, marks relayed.
9. **Webhook dispatcher** renders the event at the endpoint's API version, signs it (Standard Webhooks), sends it outside any transaction, logs every attempt, retries on the schedule.
10. **Reconciliation** (daily 06:00 UTC on the simulated clock) fetches the settlement CSV, matches by `processor_ref` then idempotency key, posts PENDING → POSTED settlement entries plus processor fees, and writes a breaks report.
11. **Payout run** encumbers `available` funds, calls the simulated bank rail, and on `paid` posts Dr `merchant_balance` / Cr `payout_clearing` and releases the hold.

**Workers and schedules.** Every background worker is a poller on the injected `Clock`, so a demo
clock advance moves the whole system and tests drive the same code directly. The outbox relay
claims events with `FOR UPDATE SKIP LOCKED`; the webhook dispatcher leases due deliveries, sends
outside any transaction and records the attempt; payment recovery resolves unknown processor
outcomes by lookup; the processor event consumer reads the processor feed (the in-process engine in
embedded mode, `/sim/v1/events` in HTTP mode) with a cursor stored in `worker_cursors` and applies
`dispute.*` and `payout.*` idempotently; the hold-expiry scheduler
releases expired holds under the same claim pattern; the payout scheduler runs each enrolled
merchant's daily payout; and the reconciliation scheduler reconciles the previous UTC business date
once per simulated day after 06:00.

**Payment event log.** `payment_intent_events` holds every change of a payment as a numbered event, and the
`payment_intents` row is what those events give. `PaymentEvents` is the only code that writes the row: in one
transaction it locks the row, computes the state from the events, adds the next event and updates the row.
Queries keep reading the row. `EventSourcedRebuild` replays all events and reports every row that differs; it
changes rows only with `--write`. [Epic 10](epic-10-event-sourcing-rotation-rate-limits.md) shows the events
and the command, and describes the rotation of webhook secrets and the request limits.

**Risk check.** `RiskEngine` takes a lock per merchant and card first, so the attempts of a burst are judged
one after another and each one counts those before it. It always runs at `READ COMMITTED`, whatever the
ledger's strategy is, because an attempt that waited has to see the decision it waited for. `risk_decisions`
keeps the inputs and limits of every rule. A backtest judges past payments again with other rules and writes
nothing outside the risk tables. [Epic 12](epic-12-risk-engine.md) lists the rules.

**Bank rail.** A money request goes `requested` → `accepted`, `declined`, `expired` or `cancelled`, and the
rail decides which. `MoneyRequestWorker` asks the rail about open requests; the status, the `PENDING` entry and
the event are written in one transaction that locks the request first, so an answer that arrives twice is
booked once. The rail has its own daily settlement file, which a reconciliation run of type `rail` matches to
move the money to `POSTED`. `iso20022` writes payouts as `pain.001` and accepted requests as `pacs.008`, both
from stored fields only, so the same message has the same bytes each time. [Epic 11](epic-11-canadian-rails.md)
has every field.

**Broker and read models (optional).** `LEDGERLINE_OUTBOX_MODE` sends events to webhooks (the default), to a
Kafka-compatible broker, or to both.

```
outbox_events ───► BrokerRelay ───► ledgerline.payments.v1, ledgerline.payouts.v1 ───► EventConsumer ───► read models
journal_entries ─► LedgerRelay ───► ledgerline.ledger.v1
```

- A relay records an event as sent only after the broker has confirmed it. A crash in between sends it
  again, so events arrive at least once.
- A batch goes out in rounds with at most one event per key, so a new event never overtakes an older one of
  the same payment.
- A consumer writes its rows, the ids of the events and its position in one transaction. A repeated event
  therefore changes nothing, and a crash continues where the last commit ended.

With `LEDGERLINE_READ_MODELS` on, the payments list and the daily summary are answered from
`rm_payments_list` and `rm_merchant_daily_summary` instead of from the source tables, with the same bytes.
`GET /v1/read_models/status` says how far a read model is behind, and `ReadModelRebuild` empties the tables
and builds them again from the first message. [Epic 09](epic-09-streaming-and-read-models.md) has the details.

**Failover.** With the `failover` profile the API knows two PostgreSQL servers and connects only to the one
that accepts writes. The primary confirms a commit after the standby has it on disk, so a `201` survives the
loss of the primary. Promoting the standby is a manual step; `./scripts/failover-drill.sh` does it and
measures the result. [Epic 14](epic-14-failover-drill.md) describes the settings.

**Seed and demo data (issue #126).** The compose `seed` service runs the API image with the seed
entry point, so it provisions the demo merchant through `MerchantProvisioner` and then drives only
the public HTTP API: the clock through `/sim-control/*`, payment intents and confirms with the
documented test tokens, refunds, a webhook endpoint (whose one-time `whsec_` it registers with the
compose sink), the 1,000 load-test accounts (owned by a separate load-test merchant), 30 simulated
UTC days of payments, daily reconciliation and daily payouts, and one deliberately corrupted day
with a phantom record, duplicates and a skewed amount. It asserts the books are balanced before it
writes `seed.done`, which is the health signal `docker compose up --wait` waits for. The plan is
deterministic from `LEDGERLINE_SEED`, and a completed seed is a no-op on a second run. Because the
seed uses the product's own endpoints, the demo data cannot bypass a single invariant.

**Demo mode.** `LEDGERLINE_DEMO_MODE=true` (the compose default) enables `/sim-control/*` and the
Simulator console. The controller is session-only and CSRF-protected; a clock advance moves the
API's `SimClock` and, in HTTP mode, the simulator's clock; with `LEDGERLINE_DEMO_WEBHOOK_SINK_URL`
set the API's own advance also forwards the instant to the sink's verification clock, and the seed
and smoke check forward it too, so the sink's five-minute signature tolerance is measured on the
simulated clock rather than on wall time. The same flag enables the per-IP mutating-request budget
and the demo epoch reset: a reset creates a new merchant with its own chart of accounts and
deterministic first payments, and retires the previous demo login to a `demo+retired-…` address,
because the journal is append-only and a reset can never delete a ledger row. Outside demo mode
every one of those paths is a `404`.

## 4. How correctness is enforced

| Invariant | Enforced in | Proven by |
|---|---|---|
| Every entry balances per currency per layer | `EntryValidator` (app) and deferred constraint trigger `postings_balanced_ct` (DB, SQLSTATE `23514`) | `UnbalancedInsertRejectedIT`, property suite |
| Journal is append-only | `forbid_mutation` triggers (all roles), app role grants SELECT/INSERT only, ArchUnit rule on `LedgerWriter` | `JournalImmutableIT`, ArchUnit test |
| No lost updates / double spend | Versioned `UPDATE account_balances … WHERE version = ?` in ascending account order, whole-transaction retry with full jitter, `40001`/`40P01` retry | `TransferRaceIT` |
| Exactly one effect per idempotency key | Unique `(merchant_id, key)` claim + response stored in the business transaction | `IdempotencyRaceIT`, `IdempotencyAtomicityIT` |
| No double charge on unknown outcome | Deterministic processor key, recovery by lookup only | `PaymentRecoveryIT` |
| No lost or phantom events | Outbox row in the business transaction; `SKIP LOCKED` relay | `OutboxAtomicityIT` |
| No penny leaks | `net = gross − fee`, one HALF_EVEN rounding per operation, exponent table | `FeeSplitPropertyTest`, `CurrencyExponentTest` |
| Projections equal raw postings | Same-transaction projection update; `GET /v1/ledger/integrity` | `ProjectionConsistencyPropertyTest` |
| Point-in-time correctness | Monotone server-assigned `effective_at`; inclusive `<=` query | `PointInTimeBoundaryTest` |
| UTC business days | `Clock` + UTC `LocalDate` everywhere | `SettlementCutoffTest` |
| A settlement date reconciles exactly once per run type (`card`, `rail`) | Unique `recon_runs (settlement_date, run_type)` claim; conditional `settlement_entry_id IS NULL` updates; replay returns the stored report | `ReconciliationRerunIdempotentIT`, `ReconciliationRunIT` |
| Webhook authenticity | HMAC-SHA256 per Standard Webhooks, constant-time compare, 5-minute tolerance, cross-verified with the reference library | `WebhookSignatureTest`, `tools/webhook-sink` tests |
| No confirmed event is lost or overtaken on its way to the broker | Recorded as sent only after the broker's confirmation; at most one event per key in flight | `BrokerKillMidBatchIT` (needs `-Pledgerline.streaming=true`) |
| A payment's row is what its events give | One writer, a row lock, `UNIQUE (intent_id, seq)`, append-only events | `EventSourcedRebuildIT` (10,000 random payments) |
| A payment that the risk check holds or blocks is not charged | The gate runs before the payment changes and before the processor is called | `RiskEngineIT` |
| A money request is booked once | Row lock on the request; a final status never changes | `MoneyRequestFlowIT` |
| A confirmed write survives the loss of the primary | Synchronous replication, `synchronous_commit=on` | `AcknowledgedWriteSurvivesFailoverIT` (needs `-Pledgerline.failover=true`) |
| No secrets in logs | Card data reduced to brand/last4 before persistence or logging; keys stored as peppered HMAC | `NoSecretsInLogsIT` |
| Contract fidelity | Every MockMvc request/response validated against the spec; Schemathesis fuzzing; dashboard type drift check | contract suite, `schemathesis.sh`, CI `openapi` job |

## 5. Key decisions and alternatives considered

**Concurrency control — optimistic versioning on a balance projection.** Alternatives: `SELECT … FOR UPDATE` in ascending id order (pessimistic), and `SERIALIZABLE` isolation with retries. Optimistic versioning keeps the hot path to plain inserts plus one conditional update per touched account, makes the classic lost-update bug testable by removing one predicate, and does not hold row locks across the validation step. Its weakness is retry thrash on hot accounts; bounded full-jitter retries cap it, the race tests assert invariants rather than success counts. All three strategies are built and pass the same invariant suite; [the benchmark](benchmarks/concurrency-comparison.md) compares what each one costs, and optimistic versioning stays the default.

**Database-level balance enforcement — deferred row-level constraint trigger.** PostgreSQL constraint triggers can only be `FOR EACH ROW`, and transition tables are not allowed on them, so a statement-level check cannot be deferred to commit. The trigger function therefore re-checks the whole entry (indexed on `postings(entry_id)`); with two postings per transfer this is two cheap indexed sums per commit. A second deferred constraint trigger on `journal_entries` rejects entries with fewer than two postings. Alternative considered: an `entries_complete` marker row written last and checked by an immediate trigger; kept as the fallback if load tests show the deferred trigger is a bottleneck.

**Persistence — jOOQ with committed generated code** over Spring Data JDBC and JPA. The critical paths are hand-shaped SQL (`UPDATE … WHERE version = ?`, `SKIP LOCKED`, `INSERT … ON CONFLICT DO NOTHING RETURNING`, window queries). jOOQ type-checks them against the real schema; an aggregate-oriented abstraction would hide exactly the SQL the project exists to show. Committing the generated code means compiling never needs Docker; CI fails on drift.

**Idempotency store — Postgres, claim in its own transaction, response stored in the business transaction.** Alternatives: claim inside the business transaction (concurrent duplicates block on the unique index instead of getting `409`, and the confirm flow spans two transactions plus an external call, so it does not fit), or Redis (a second datastore whose writes cannot be atomic with the ledger). The lease on the claim lets a crashed request's key be re-claimed after it expires.

**Outbox relay — polling with `SKIP LOCKED`** over change-data-capture (Debezium) or `LISTEN/NOTIFY`. Polling needs no extra infrastructure, works identically on the hosted free tier, and multiple relay instances cooperate without coordination. An optional second relay sends the same events to a broker.

**Contract — design-first OpenAPI 3.0.3** over code-first generation. One committed spec lets backend, dashboard and tests proceed in parallel and makes drift a CI failure. 3.0.3 rather than 3.1 for validator compatibility.

**Property testing — jetCheck 0.3.0** over jqwik. jqwik 1.10+ adds license-level usage restrictions, is in maintenance mode, and runs on JUnit Platform 1.x while Spring Boot 4 manages JUnit 6. If jetCheck's stateful API is awkward at a million operations, a small in-repo seeded `OpSequenceRunner` keeps jetCheck for generators and shrinking.

**IDs — prefixed UUIDv7 in Crockford base32** (e.g. `pi_01jb…`) over database sequences or random UUIDv4. Time-ordered for index locality and cursor pagination, generated from the injected `Clock` so tests are deterministic, and prefixed so a misplaced id is obvious in logs.

**Dashboard delivery — static build bundled into the API jar** over a separate web server or Next.js. The dashboard is a pure API client; same-origin serving avoids cross-site cookie and CSRF complications on the free hosting tier.

**Processor integration — one `ProcessorEngine`, two adapters (embedded, HTTP).** HTTP mode exercises real timeouts and restarts in compose; embedded mode lets the hosted demo run as a single free-tier service.

**Settlement model — PENDING on capture, POSTED on reconciliation match.** Funds become available only after the processor's settlement file confirms them, which is how real acquiring works and gives reconciliation a real job.

**Demo data — the seed drives the public API, never the tables.** Writing demo rows directly would let the seed insert ledger state no endpoint could produce, so the one artefact that shows the product working could hide a broken endpoint. The seed provisions its merchant through `MerchantProvisioner` and then creates intents, confirmations, refunds, payouts, reconciliation runs and webhook endpoints over HTTP. Its determinism comes from a pinned plan and the simulator seed, not from fixed ids, so the same seed produces the same amounts and outcomes on any run.

**Demo resets — a new merchant epoch, never a delete.** The journal is append-only for every role and `TRUNCATE` is forbidden, so "reset demo data" cannot be an `UPDATE`/`DELETE`. A reset provisions a fresh merchant with its own chart of accounts and a small deterministic first day, then retires the old demo login to a `demo+retired-…` address and points the canonical address at the new user. Every older epoch remains queryable evidence.

**Demo clock — one simulated instant for every component.** Business time is an injected `Clock`, so the demo's month of history is produced by advancing a `SimClock` rather than by writing backdated rows. In HTTP mode an advance moves the API's clock and the simulator's clock, and with `LEDGERLINE_DEMO_WEBHOOK_SINK_URL` set the API's own advance also moves the sink's verification clock (`WebhookSinkClockClient` calls `PUT /config/clock`), because otherwise the sink's five-minute tolerance would compare a month-old simulated timestamp against wall time and reject every signature; the seed and smoke check forward the same instant as well. The clock only ever moves forward: `DemoClockStore` persists the offset and the simulated instant in the single-row `demo_clock` table (`V301__demo_clock.sql`), and `DemoClockRestorer` restores it before any worker starts, keeping the stored instant as a floor so a restart can never rewind business time.

## 6. Data model

`merchants`, `users`, `api_keys`, `accounts (UNIQUE(id, currency))`, `journal_entries (reverses_entry_id UNIQUE NULL)`, `postings (amount_minor <> 0, FK (account_id, currency) → accounts(id, currency))`, `account_balances (account_id PK, posted, pending_delta, encumbered, version, last_effective_at)`, `holds`, `payment_intents (review_status, V530)`, `payment_intent_transitions`, `processor_attempts`, `refunds`, `disputes`, `payouts`, `payout_schedules`, `fx_quotes`, `idempotency_keys (PK(merchant_id, key))`, `outbox_events`, `webhook_endpoints`, `webhook_deliveries`, `webhook_attempts`, `recon_runs (UNIQUE(settlement_date, run_type), V581)`, `recon_breaks`, `settlement_records`, `worker_cursors`, `system_settings`, `demo_clock (one row, V301: simulated_at, offset_micros)`.

Added for the optional broker, the request limits, the event log, the bank rail and the risk check:

| Tables | Migration | Hold |
|---|---|---|
| `outbox_broker_offsets`, `ledger_broker_offsets` | V500 | Where the broker put each relayed event and journal entry; a row without a record still has to be sent |
| `consumer_dedupe (PK(consumer, event_id))`, `consumer_offsets (PK(consumer, topic, partition_no))` | V500 | Which events a consumer already has, and where it continues after a restart |
| `rm_payments_list`, `rm_merchant_daily_summary (PK(merchant_id, summary_date, currency))` | V501 | Read models built from the event stream, which can be emptied and built again |
| `webhook_endpoint_secrets` | V531 | An endpoint's previous signing secret, encrypted, until the time it stops being used |
| `api_keys.rate_limit_per_second`, `api_key_rate_buckets (PK(key_id))` | V532 | A key's own request limit, and one token bucket per key that all API instances share |
| `payment_intent_events (UNIQUE(intent_id, seq))` | V533 | Every change of a payment in order, numbered per payment. Append-only: a trigger stops every role, and the app role has only `SELECT` and `INSERT`. V534 imports older payments |
| `money_requests (rail_ref UNIQUE)` | V580 | A merchant's requests for money over the bank rail |
| `risk_decisions` | V600 | Every answer of the risk check with its reasons; the card only as a fingerprint |
| `risk_labels` | V601 | What a simulated payment really was, for backtests |

Roles: `ledgerline_owner` (migrations), `ledgerline_app` (DML; no UPDATE/DELETE/TRUNCATE on journal tables). Later migrations use reserved ranges: ledger V100–199, correctness infrastructure V200–299, payments V300–399, reconciliation V400–499, Phase 2+ V500+.

## 7. Deployment

- **Local / CI:** `docker compose up -d --build --wait` runs Postgres 17, the API (dashboard bundled), `processor-sim`, `webhook-sink`, and a one-shot `seed`, all pinned by tag and index digest. Memory limits: API 768 MB, Postgres 512 MB, simulator 384 MB, sink 128 MB, seed 512 MB. Host ports are `LEDGERLINE_*_PORT` overrides, so several stacks coexist on one machine; every reset is `down -v` with the stack's own compose project name.
- **Broker:** `docker compose --profile streaming up -d --build --wait` adds one Redpanda node with a 512 MB limit. Its messages live in the container: `docker compose down` deletes them, and the read models then go on but can no longer be rebuilt.
- **Failover stack:** `compose.failover.yaml` is separate and runs a primary and a standby PostgreSQL, a proxy between them, two API instances and the simulator.
- **Demo mode:** the compose default turns `LEDGERLINE_DEMO_MODE` on, which makes `/sim-control/*`, the Simulator console, the demo epoch reset and the per-IP mutating-request budget available; `./scripts/smoke.sh` and the e2e job rely on it to move the clock. The same build with demo mode off has all of those paths answer `404`.
- **Hosted demo (ship):** Render free web service (API + dashboard + embedded simulator and embedded webhook sink, `LEDGERLINE_DEMO_MODE=true`, `LEDGERLINE_DEMO_AUTO_SEED=true`) and Neon Free Postgres 17. $0. The embedded sink accepts deliveries at `/demo/webhook-sink` and lists them for the session at `/demo/webhook-sink/received`; demo resets create a new merchant epoch instead of deleting journal rows. The 512 MB service runs the documented `-XX:MaxRAMPercentage=70` JVM flags from `docker/Dockerfile.api`.

## 8. Design notes

*(Human-authored. Committed verbatim in a dedicated PR at ship time.)*
