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
| `processor-sim` | `ProcessorEngine` (charges, refunds, disputes, payouts, deterministic fault injection, settlement CSV); `SimHttpApp` on port 8081; `test-cards.yaml` | `ledger-core` (Money, CurrencyCode) |
| `api` | Spring Boot app: HTTP, persistence, workers. Packages `dev.ledgerline.api.{ledger,payments,payouts,processor,idempotency,outbox,webhooks,recon,versioning,auth,web,sim,common}` | `ledger-core`, `db`, `processor-sim` (embedded mode) |
| `loadtest` | Gatling simulations, feeders, `summary.json` writer | HTTP only |
| `openapi/ledgerline.yaml` | Design-first OpenAPI 3.0.3 contract; source of truth for controllers, contract tests, Schemathesis and dashboard types | — |
| `dashboard` | React SPA; types produced from the spec by `openapi-typescript`; MSW mocks from spec examples | spec |
| `tools/webhook-sink` | Node reference webhook consumer using the `standardwebhooks` library | — |

## 3. Request lifecycle (payment happy path)

1. `POST /v1/payment_intents/{id}/confirm` with `Idempotency-Key`. Authentication resolves the merchant from the bearer key.
2. **Idempotency filter** claims `(merchant, key)` in a short transaction: `INSERT … ON CONFLICT DO NOTHING` with lease `locked_until`. Outcomes: `New`, `Replay(stored response)`, `InProgress` (409), `Mismatch` (422).
3. **tx1:** intent → `processing`; `processor_attempts` row with deterministic processor key `pi_…:attempt_1`, outcome `pending`.
4. `ProcessorClient.charge(…)` **outside any transaction** (embedded engine or HTTP to `processor-sim`).
5. **tx2:** record outcome; intent → `succeeded` (or `failed`); `LedgerService.post` writes the PENDING-layer capture entry; `EventPublisher.publish(payment_intent.succeeded)` writes an `outbox_events` row; `IdempotencyStore.complete` stores the byte-exact response. One commit.
6. On timeout/5xx the attempt is left `processor_outcome=unknown`; the **recovery worker** looks up by processor idempotency key with capped exponential backoff and finishes tx2 from the processor's answer. It never re-charges with a new key.
7. **Outbox relay** claims events with `FOR UPDATE SKIP LOCKED`, fans out to `webhook_deliveries`, marks relayed.
8. **Webhook dispatcher** renders the event at the endpoint's API version, signs it (Standard Webhooks), sends it outside any transaction, logs every attempt, retries on the schedule.
9. **Reconciliation** (daily 06:00 UTC on the simulated clock) fetches the settlement CSV, matches by `processor_ref` then idempotency key, posts PENDING → POSTED settlement entries plus processor fees, and writes a breaks report.
10. **Payout run** encumbers `available` funds, calls the simulated bank rail, and on `paid` posts Dr `merchant_balance` / Cr `payout_clearing` and releases the hold.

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
| Webhook authenticity | HMAC-SHA256 per Standard Webhooks, constant-time compare, 5-minute tolerance, cross-verified with the reference library | `WebhookSignatureTest`, `tools/webhook-sink` tests |
| No secrets in logs | Card data reduced to brand/last4 before persistence or logging; keys stored as peppered HMAC | `NoSecretsInLogsIT` |
| Contract fidelity | Every MockMvc request/response validated against the spec; Schemathesis fuzzing; dashboard type drift check | contract suite, `schemathesis.sh`, CI `openapi` job |

## 5. Key decisions and alternatives considered

**Concurrency control — optimistic versioning on a balance projection.** Alternatives: `SELECT … FOR UPDATE` in ascending id order (pessimistic), and `SERIALIZABLE` isolation with retries. Optimistic versioning keeps the hot path to plain inserts plus one conditional update per touched account, makes the classic lost-update bug testable by removing one predicate, and does not hold row locks across the validation step. Its weakness is retry thrash on hot accounts; bounded full-jitter retries cap it, the race tests assert invariants rather than success counts, and Phase 2 benchmarks all three strategies on the same invariant suite.

**Database-level balance enforcement — deferred row-level constraint trigger.** PostgreSQL constraint triggers can only be `FOR EACH ROW`, and transition tables are not allowed on them, so a statement-level check cannot be deferred to commit. The trigger function therefore re-checks the whole entry (indexed on `postings(entry_id)`); with two postings per transfer this is two cheap indexed sums per commit. A second deferred constraint trigger on `journal_entries` rejects entries with fewer than two postings. Alternative considered: an `entries_complete` marker row written last and checked by an immediate trigger; kept as the fallback if load tests show the deferred trigger is a bottleneck.

**Persistence — jOOQ with committed generated code** over Spring Data JDBC and JPA. The critical paths are hand-shaped SQL (`UPDATE … WHERE version = ?`, `SKIP LOCKED`, `INSERT … ON CONFLICT DO NOTHING RETURNING`, window queries). jOOQ type-checks them against the real schema; an aggregate-oriented abstraction would hide exactly the SQL the project exists to show. Committing the generated code means compiling never needs Docker; CI fails on drift.

**Idempotency store — Postgres, claim in its own transaction, response stored in the business transaction.** Alternatives: claim inside the business transaction (concurrent duplicates block on the unique index instead of getting `409`, and the confirm flow spans two transactions plus an external call, so it does not fit), or Redis (a second datastore whose writes cannot be atomic with the ledger). The lease on the claim lets a crashed request's key be re-claimed after it expires.

**Outbox relay — polling with `SKIP LOCKED`** over change-data-capture (Debezium) or `LISTEN/NOTIFY`. Polling needs no extra infrastructure, works identically on the hosted free tier, and multiple relay instances cooperate without coordination. Phase 2 adds a broker relay mode.

**Contract — design-first OpenAPI 3.0.3** over code-first generation. One committed spec lets backend, dashboard and tests proceed in parallel and makes drift a CI failure. 3.0.3 rather than 3.1 for validator compatibility.

**Property testing — jetCheck 0.3.0** over jqwik. jqwik 1.10+ adds license-level usage restrictions, is in maintenance mode, and runs on JUnit Platform 1.x while Spring Boot 4 manages JUnit 6. If jetCheck's stateful API is awkward at a million operations, a small in-repo seeded `OpSequenceRunner` keeps jetCheck for generators and shrinking.

**IDs — prefixed UUIDv7 in Crockford base32** (e.g. `pi_01jb…`) over database sequences or random UUIDv4. Time-ordered for index locality and cursor pagination, generated from the injected `Clock` so tests are deterministic, and prefixed so a misplaced id is obvious in logs.

**Dashboard delivery — static build bundled into the API jar** over a separate web server or Next.js. The dashboard is a pure API client; same-origin serving avoids cross-site cookie and CSRF complications on the free hosting tier.

**Processor integration — one `ProcessorEngine`, two adapters (embedded, HTTP).** HTTP mode exercises real timeouts and restarts in compose; embedded mode lets the hosted demo run as a single free-tier service.

**Settlement model — PENDING on capture, POSTED on reconciliation match.** Funds become available only after the processor's settlement file confirms them, which is how real acquiring works and gives reconciliation a real job.

## 6. Data model (V1)

`merchants`, `users`, `api_keys`, `accounts (UNIQUE(id, currency))`, `journal_entries (reverses_entry_id UNIQUE NULL)`, `postings (amount_minor <> 0, FK (account_id, currency) → accounts(id, currency))`, `account_balances (account_id PK, posted, pending_delta, encumbered, version, last_effective_at)`, `holds`, `payment_intents`, `payment_intent_transitions`, `processor_attempts`, `refunds`, `disputes`, `payouts`, `payout_schedules`, `fx_quotes`, `idempotency_keys (PK(merchant_id, key))`, `outbox_events`, `webhook_endpoints`, `webhook_deliveries`, `webhook_attempts`, `recon_runs`, `recon_breaks`, `settlement_records`. Roles: `ledgerline_owner` (migrations), `ledgerline_app` (DML; no UPDATE/DELETE/TRUNCATE on journal tables). Later migrations use reserved ranges: ledger V100–199, correctness infrastructure V200–299, payments V300–399, reconciliation V400–499, Phase 2+ V500+.

## 7. Deployment

- **Local / CI:** `docker compose up -d --build --wait` runs Postgres 17, the API (dashboard bundled), `processor-sim`, `webhook-sink`, and a one-shot `seed`. Memory limits: API 768 MB, Postgres 512 MB.
- **CI:** pull requests run on one single-core self-hosted runner, one job at a time; a `changes` job diffs the PR and skips any job whose area did not change (a skipped job satisfies a required check), so a documentation-only PR costs one small job.
- **Hosted demo (ship):** Render free web service (API + dashboard + embedded simulator and sink, `LEDGERLINE_DEMO_MODE=true`) and Neon Free Postgres 17. $0. Demo resets create a new merchant epoch instead of deleting journal rows.

## 8. Design notes

*(Human-authored. Committed verbatim in a dedicated PR at ship time.)*
