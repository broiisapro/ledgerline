![The Ledgerline dashboard: a payment from intent to settled payout](assets/readme/ledgerline-demo.gif)

The [proof clip](assets/readme/ledgerline-proof.gif) shows the million-operation property tier printing its `PROPERTY RUN` line and the `TransferRaceIT` race suite passing against PostgreSQL.

# Ledgerline

Ledgerline is a double-entry ledger and payments API built the way fintech infrastructure teams
build them: every money movement is an immutable, balanced journal entry; every `POST` is
idempotent; concurrent transfers can't double-spend; events leave through a transactional outbox as
signed, retried webhooks; and a nightly job reconciles a processor's settlement file against the
books. The claim "the books always balance" is tested, not asserted: Postgres rejects unbalanced
entries at commit, and stateful property-based tests ran **1,006,498 random operations against the
in-memory model and 1,000,999 against the real database** on 2026-10-23 (nightly run
[39906543010](https://github.com/broiisapro/ledgerline/actions/runs/39906543010)), all with zero
violations. It's a simulation: no real card data, test cards only, no PCI scope. Run
`docker compose up` and `./scripts/smoke.sh` to see a payment go from intent to settled payout in
under a minute.

> **Compliance boundary.** Ledgerline is a simulation. It never touches real card data, real money,
> or a real payment network. It accepts only a fixed allowlist of documented test card numbers and
> test payment-method tokens. Any other card number gets a `400` with error code `test_mode_only`.
> Card numbers are never persisted or logged, only brand and last four digits. Nothing in this
> project is in PCI DSS scope, and the project makes no claim of PCI compliance.

## Quickstart

Prerequisites, installed once:

- Docker Desktop, running, with **Settings → Advanced → "Allow the default Docker socket to be
  used"** enabled: the Gradle tests start PostgreSQL 17 through Testcontainers.
- Java 25: `brew install --cask temurin@25`.
- Node 22 via fnm and gitleaks: `brew install fnm gitleaks`.
- `jq` for the curl examples below: `brew install jq`.

From a fresh clone, on the build machine:

```bash
git clone https://github.com/broiisapro/ledgerline.git && cd ledgerline
eval "$(fnm env)" && fnm install && fnm use   # Node 22.23.3, from .node-version
corepack enable                               # pnpm 12.11.2, from packageManager
cp .env.example .env                          # the local defaults need no edits

./gradlew --version                           # Gradle 9.8.1, toolchain 25
./gradlew check                               # unit + integration + PR-tier property + contract
# expect BUILD SUCCESSFUL and a "PROPERTY RUN: … violations=0" line

pnpm install --frozen-lockfile
pnpm -r lint && pnpm -r typecheck && pnpm -r test
pnpm openapi:lint
pnpm openapi:types && git diff --exit-code dashboard/src/api/schema.d.ts

docker compose up -d --build --wait           # postgres, api, processor-sim, webhook-sink, seed
curl -fsS localhost:8080/actuator/health      # {"status":"UP",…}
./scripts/smoke.sh
./scripts/smoke.sh --inject-breaks
# both end with: SMOKE OK
```

Open <http://localhost:8080/> and sign in as `demo@ledgerline.test` with the local password
`demo-password`. The seeded merchant has 30 simulated business days of payments, refunds, two
disputes, reconciled settlements and payouts; the one corrupted day has one break of each kind.
The Simulator console advances the simulated clock, so you can watch a payment move from PENDING to
POSTED.

The rest of the definition of done:

```bash
./scripts/schemathesis.sh                     # fuzz the running API against the committed spec
./gradlew :api:propertyTestNightly -Pledgerline.prop.ops=1000000   # 1M+ operations, both tiers
./gradlew :loadtest:gatlingRun --simulation=dev.ledgerline.load.TransferSimulation
pnpm -C dashboard exec playwright install chromium   # once, before the first e2e run
pnpm -C dashboard test:e2e                    # Playwright against the compose stack
docker compose down -v
gitleaks detect --source . --log-opts="--all" # expect "no leaks found"
```

`./scripts/verify-dod.sh 1` runs all of these commands with their own settings, ports and compose
project, checks the text each one has to print, and reports PASS or FAIL line by line. Add `--no-load`
to leave out the load test, whose floors need an idle machine. `./scripts/verify-dod.sh 2`, `3`, `4` and
`5` do the same for the event log, the event stream and the three concurrency strategies, the bank rail, the
risk check, and the failover drill.

Every command above is part of the definition of done, and the CI workflows (`ci.yml`, `nightly.yml`
and `load.yml`) run all of them except the last: CI scans only the new commits for secrets, and the
scan of the full history is a release step. `./gradlew check` runs the Testcontainers PostgreSQL suite
and therefore needs Docker; nothing else needs a paid service or an API key.

## Architecture

```mermaid
flowchart LR
  subgraph clients["Clients"]
    dashboard["Merchant dashboard<br/>React 19 · TypeScript · TanStack"]
    apiClient["API clients<br/>sk_test_ bearer keys"]
  end

  subgraph app["api — Spring Boot 4, one process"]
    web["/v1 and /auth controllers<br/>idempotency filter · version rendering"]
    workers["Workers<br/>outbox relay · webhook dispatcher<br/>payment recovery · processor event consumer<br/>reconciliation and payout schedulers"]
    core["ledger-core<br/>LedgerService · InMemoryLedger"]
  end

  subgraph infra["Data and simulation"]
    pg[("PostgreSQL 17<br/>append-only journal · balances<br/>outbox · deliveries · reconciliation")]
    sim["processor-sim<br/>charges · refunds · disputes · payouts<br/>settlement CSVs · event feed"]
    sink["webhook-sink<br/>reference Standard Webhooks verifier"]
  end

  seed["one-shot seed<br/>compose service"]

  dashboard -->|session cookie + CSRF, same origin| web
  apiClient -->|bearer key| web
  web --> core
  workers --> core
  web --> pg
  core --> pg
  workers -->|/sim/v1 in HTTP mode, in-process when embedded| sim
  workers -->|signed deliveries, outside any transaction| sink
  seed -->|public HTTP API only| web
  seed -->|registers whsec_ and verification clock| sink
```

`ledger-core` is pure Java: the domain types, the `LedgerService` port, the payment intent state
machine and an in-memory reference implementation. `db` holds Flyway migrations and the committed
jOOQ classes, `processor-sim` is the simulated card processor and bank rail, `api` is the Spring
Boot application, and `dashboard` plus `tools/webhook-sink` are the pnpm workspace. The design-first
contract is `openapi/ledgerline.yaml`; `docs/architecture.md` describes the request lifecycle, the
data model and the decisions behind them.

## How correctness is enforced

Every invariant below is enforced in at least one place in the code or the database, and each row
names the test that fails if it is broken. All of them run in `./gradlew check` except where noted.

| Invariant | Enforced in | Proven by |
|---|---|---|
| Every journal entry balances per currency per layer at commit | `EntryValidator` in the application and the deferred constraint trigger `postings_balanced_ct` in PostgreSQL (SQLSTATE `23514`) | `UnbalancedInsertRejectedIT` (as both `ledgerline_app` and `ledgerline_owner`) |
| The journal is append-only | `forbid_mutation` triggers for every role; the app role has only `SELECT` and `INSERT`; an ArchUnit rule allows only `LedgerWriter` to reference the journal tables | `JournalImmutableIT`, `ArchitectureTest` |
| Concurrent transfers cannot lose an update or double-spend | Optimistic `UPDATE account_balances … WHERE version = ?` in ascending account order, with the shared retry policy | `TransferRaceIT.hundredThreadsConserveMoneyAndNeverOverdraw` (100 threads, 20,000 transfers) |
| One hundred concurrent requests with one idempotency key have exactly one effect | Unique `(merchant_id, key)` claim; the response commits in the business transaction | `IdempotencyRaceIT.hundredConcurrentSameKeyPostsExactlyOnce` |
| An effect never exists without its stored response | `IdempotencyStore.complete` runs in the same transaction as the effect; confirm uses managed mode around the external processor call | `IdempotencyAtomicityIT.crashAfterEffectBeforeResponseIsImpossible` |
| An unknown processor outcome never charges twice | Deterministic processor key `<intent>:attempt_n`; recovery resolves it by lookup, never by a new charge | `PaymentRecoveryIT.timeoutThenRestartChargesExactlyOnce` |
| Fees and splits never leak a penny | `net = gross − fee`, one `HALF_EVEN` rounding per operation, integer minor units | `FeeSplitPropertyTest.netPlusFeeEqualsGross` (random amounts and fee configs, including JPY) |
| JPY is not divided by 100 | The currency exponent table (`CAD/USD/EUR = 2`, `JPY = 0`) | `CurrencyExponentTest.jpyIsNotDividedBy100` |
| A refund debits the merchant and can never exceed the capture | Refund amount checks against captured minus already refunded; the PENDING entry debits `merchant_balance` | `RefundSignAndLimitTest` (full and cumulative partial refunds) |
| A point-in-time read includes an entry exactly at `as_of` | Monotone `effective_at` and an inclusive `effective_at <= as_of` query | `PointInTimeBoundaryTest.asOfIsInclusive` |
| Business days are UTC, not the operator's local day | Injected `Clock` and UTC `LocalDate` throughout reconciliation | `SettlementCutoffTest.utcBusinessDayNotLocalDay` (23:30 Toronto belongs to the next UTC day) |
| Re-running a settlement date posts nothing new | Unique `recon_runs (settlement_date, run_type)` claim, unique `settlement_records (run_id, record_no)`, and conditional settled-entry updates | `ReconciliationRerunIdempotentIT` (including two racing runs) |
| A rollback loses no event and a commit loses none | The outbox row is written in the business transaction; the relay claims with `FOR UPDATE SKIP LOCKED` | `OutboxAtomicityIT.rollbackLeavesNoEventAndCommitLosesNone` |
| Webhook deliveries are authentic and fresh | Standard Webhooks HMAC-SHA256, constant-time compare, five-minute tolerance, cross-verified against the reference library | `WebhookSignatureTest` and `tools/webhook-sink/test/verify.test.ts` (Java-signed fixtures) |
| Projections equal the raw postings after every step | Same-transaction projection update; `GET /v1/ledger/integrity` recomputes from postings | `ProjectionConsistencyPropertyTest` |
| No PAN or full API key ever reaches a log line | Card data reduced to brand/last4 before persistence or logging; API keys stored as peppered HMACs | `NoSecretsInLogsIT` (greps every integration-test log line) |
| The HTTP surface matches the published contract | `ContractValidation` validates every request and response in every controller IT; `ContractCoverage` records the operations exercised; Schemathesis fuzzes the running API | The contract suite's `CONTRACT COVERAGE` line, `./scripts/schemathesis.sh` |

The stateful property tiers push random command sequences through the same code paths: every
outcome is compared with a model, every entry is re-read and re-summed from the raw postings, and
the trial balance must net to zero after every step. The PR tier runs 100,000+ operations against
the in-memory model and 10,000+ against PostgreSQL as part of `./gradlew check`; the nightly tier
does a million of each.

## Three ways to stop a double-spend

`LEDGERLINE_CONCURRENCY` picks how the ledger protects a balance from two simultaneous writers. All
three run the same test suite; `./scripts/bench-concurrency.sh` measures what each one costs.

| Strategy | How it works | Even traffic, 1,000 accounts | Hot traffic, 2 accounts |
|---|---|---|---|
| `optimistic` (default) | version check, retry on conflict | 1,327/s, p99 154 ms, 0.00 % failed | 457/s, p99 277 ms, 3.68 % failed |
| `serializable` | `SERIALIZABLE` transactions, retry on conflict | 858/s, p99 291 ms, 0.24 % failed | 288/s, p99 312 ms, 7.65 % failed |
| `pessimistic` | row locks in account order | 1,144/s, p99 187 ms, 0.00 % failed | 588/s, p99 406 ms, 0.00 % failed |

Medians of three rounds on a laptop that was also doing other work, so they compare the strategies and
do not show how fast the ledger can be. A failed transfer lost all 8 attempts, got a `503`, and wrote
nothing. [The comparison](docs/benchmarks/concurrency-comparison.md) has every run, how it was measured
and which strategy fits which traffic.

## Every change of a payment is an event

`payment_intent_events` keeps every change of a payment as a numbered event that nobody can edit or delete,
and the payment's row is what those events give. This command replays them all and reports each row that
differs:

```bash
docker compose exec api java -Dloader.main=dev.ledgerline.api.payments.EventSourcedRebuild \
  -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher
# REBUILD OK: 500 payments replayed, 0 rows differ, 0 without events
```

With `--write` it also repairs the rows. `EventSourcedRebuildIT` damages 10,000 random payments, rebuilds them
and compares every column with a separate model. Details are in
[Epic 10](docs/epic-10-event-sourcing-rotation-rate-limits.md).

## Event stream and read models

With the `streaming` profile every committed event also goes to a Kafka-compatible broker. The relay
records an event as sent only after the broker has confirmed it, so a crash can repeat a message but not
lose one, and the consumers skip a repeated id. `BrokerKillMidBatchIT` kills the broker in the middle of
batches: no event is lost or out of order, while a version that does not wait for the confirmation loses
some.

The payments list and the daily summary can be answered from tables that are built from those events.
The tests compare both answers byte for byte with those from the source tables, and
`ReadModelRebuildIT` throws the tables away and gets identical rows back from the first message on. Both
features are off by default.

```bash
LEDGERLINE_OUTBOX_MODE=both LEDGERLINE_READ_MODELS=on \
  docker compose --profile streaming up -d --build --wait
./scripts/smoke.sh --streaming
# [smoke] daily summary payments=20 gross=… net=…
# [smoke] read model lag_ms=… (< 2000)
```

In ten runs on a busy laptop the read models were at most 711 ms behind.
[Epic 09](docs/epic-09-streaming-and-read-models.md) describes the topics, the order guarantee and the
rebuild.

## Bank rail and ISO 20022 messages

A merchant can ask somebody for Canadian dollars. The payer's bank, which is simulated, answers; an
accepted request is booked as `PENDING` and becomes `POSTED` when the rail's own settlement file
matches it. An answer that arrives twice is still booked once.

Payouts and accepted requests can be exported as bank messages, which the tests check against the
official schemas:

| Field | Payout, `pain.001.001.13`<br/>`GET /v1/payouts/{id}/pain001` | Accepted request, `pacs.008.001.14`<br/>`GET /v1/money_requests/{id}/pacs008` |
|---|---|---|
| Message id | `GrpHdr/MsgId` ← payout `id` | `GrpHdr/MsgId` ← request `id` |
| Amount, in major units | `InstdAmt` ← `amount_minor` | `IntrBkSttlmAmt` ← `amount_minor` |
| Date | `ReqdExctnDt` ← `payout_date` | `IntrBkSttlmDt` ← UTC day of `resolved_at` |
| Payer | `Dbtr/Nm`, always `Ledgerline` | `Dbtr/Nm` ← `payer_handle` |
| Payee | `Cdtr/Nm` ← merchant's name | `Cdtr/Nm` ← merchant's name |
| Reference | `EndToEndId` ← payout `id` | `TxId` ← `rail_ref` |

[Epic 11](docs/epic-11-canadian-rails.md) lists every field with its full path.

```bash
./scripts/smoke.sh --rails   # needs xmllint
# [smoke] money request mr_… accepted; pain.001 valid against XSD
```

## Risk check before every charge

Each confirmation is judged before the processor is called. The rules are in
[`rules.yaml`](api/src/main/resources/risk/rules.yaml); the weights of the rules that fire add up to a
score, 50 holds the payment for a person and 100 blocks it.

| Rule | Fires when | Weight |
|---|---|---|
| `velocity_card_fingerprint` | a card was tried more than 30 times in 60 seconds at one merchant | 100 |
| `amount_zscore` | the amount is far above the merchant's 30-day average | 50 |
| `country_mismatch` | the card was issued in one country and used from another | 50 |
| `refund_rate` | more than a quarter of the last 30 days' payments were refunded | 30 |
| `new_merchant_large_ticket` | a merchant younger than 7 days takes an unusually large payment | 50 |

Every decision is stored with the inputs and limits of each rule, and the payment page shows them. A
backtest runs edited rules on past payments and reports what would change, with precision and recall,
without writing outside the risk tables (`RiskBacktestSideEffectFreeIT`).

```bash
./scripts/smoke.sh --risk
# [smoke] risk BLOCK reasons=[velocity_card_fingerprint]
# [smoke] backtest changed=… precision=… recall=…
```

## Failover drill

A `201` has to survive the loss of the database server. `./scripts/failover-drill.sh` starts a primary
and a standby PostgreSQL with two API instances, sends transfers, kills the primary with `SIGKILL`,
promotes the standby, and looks up every confirmed transfer in the new primary.

| Drill | Confirmed transfers | Lost | Recovery time |
|---|---|---|---|
| 1 | 3,172 | 0 | 2.4 s |
| 2 | 2,612 | 0 | 2.8 s |
| 3 | 3,683 | 0 | 2.4 s |

The drill promotes the standby itself, right after the kill. A real installation adds the time its
monitoring needs to notice. `AcknowledgedWriteSurvivesFailoverIT` checks the same promise in the test
suite, and shows that hundreds of confirmed transfers are lost in the same situation when a commit does
not wait for the standby. Details are in [Epic 14](docs/epic-14-failover-drill.md).

## API tour

The examples run against the compose stack from the quickstart; the seed prints the demo merchant's
bearer key once, and the load-test merchant's key and 1,000 account ids are written to
`loadtest/build/seed/`.

```bash
BASE=http://localhost:8080
KEY=$(docker compose logs seed 2>/dev/null | sed -n 's/.*SEED DEMO API KEY: //p' | tail -1)
```

Create a payment intent and confirm it with a documented test card. Both POSTs carry an
`Idempotency-Key`:

```bash
curl -sS -X POST "$BASE/v1/payment_intents" \
  -H "Authorization: Bearer $KEY" \
  -H "Idempotency-Key: ik_readme_create" \
  -H 'Content-Type: application/json' \
  -d '{"amount_minor":10000,"currency":"CAD","description":"README tour"}'

PI=pi_…   # the id from the response above
curl -sS -D /tmp/ll-headers -X POST "$BASE/v1/payment_intents/$PI/confirm" \
  -H "Authorization: Bearer $KEY" \
  -H "Idempotency-Key: ik_readme_confirm" \
  -H 'Content-Type: application/json' \
  -d '{"payment_method":"pm_test_visa"}'
```

The same confirm request again returns the byte-identical response and the replay header, without
charging the card a second time:

```bash
curl -sS -D - -o /tmp/ll-replay -X POST "$BASE/v1/payment_intents/$PI/confirm" \
  -H "Authorization: Bearer $KEY" \
  -H "Idempotency-Key: ik_readme_confirm" \
  -H 'Content-Type: application/json' \
  -d '{"payment_method":"pm_test_visa"}'
# HTTP/1.1 200
# Idempotent-Replayed: true
# ... and /tmp/ll-replay is byte-identical to the first response
```

A transfer is one balanced two-posting entry; the response is the journal entry with both postings:

```bash
LOAD_KEY=$(cat loadtest/build/seed/api-key.txt)
FROM=$(sed -n '1p' loadtest/build/seed/accounts.csv)
TO=$(sed -n '2p' loadtest/build/seed/accounts.csv)
curl -sS -X POST "$BASE/v1/ledger/transfers" \
  -H "Authorization: Bearer $LOAD_KEY" \
  -H "Idempotency-Key: ik_readme_transfer" \
  -H 'Content-Type: application/json' \
  -d "{\"from_account\":\"$FROM\",\"to_account\":\"$TO\",\"amount_minor\":2500,\"currency\":\"CAD\",\"description\":\"README tour\"}"
```

Webhook signatures are verified by the reference sink, which records a delivery only after the
Standard Webhooks signature checks out with the endpoint's `whsec_` secret (the seed registers that
secret through the sink's local `PUT /config/secret`):

```bash
curl -sS "$BASE/v1/webhook_endpoints" -H "Authorization: Bearer $KEY" \
  | jq '.data[0] | {id, url, enabled_events}'
curl -sS http://localhost:8090/received \
  | jq '[.deliveries[] | select(.event.type == "payment_intent.succeeded")] | last | {id, deliveries, type: .event.type}'
```

The second call lists a delivery whose signature verified; a tampered body, a stale timestamp or a
wrong secret is answered `400 invalid_signature` and never recorded. The same signature scheme is
cross-checked in `tools/webhook-sink/test/verify.test.ts` against Java-signed fixtures.

## Numbers

Measured on the build machine: MacBook Pro, Apple M5, 32 GB, macOS on arm64, PostgreSQL 17 in
Docker. Numbers are taken from the run's own artefacts and are never rounded up.

| Measurement | Result | Source |
|---|---|---|
| Stateful property tests, in-memory model | 1,006,498 operations, 60,000 sequences, 0 violations | nightly run [39906543010](https://github.com/broiisapro/ledgerline/actions/runs/39906543010) |
| Stateful property tests, PostgreSQL | 1,000,999 operations, 59,750 sequences, 0 violations | nightly run [39906543010](https://github.com/broiisapro/ledgerline/actions/runs/39906543010) |
| Transfers per second, p99 latency, error rate at 64 concurrent users | measured at release | `loadtest/build/reports/summary.json` |

The property numbers come from
`./gradlew :api:propertyTestNightly -Pledgerline.prop.ops=1000000`, which prints one
`PROPERTY RUN: … violations=0` line per tier. The load and latency numbers come from
`./gradlew :loadtest:gatlingRun --simulation=dev.ledgerline.load.TransferSimulation` against a
seeded compose stack; the Gatling assertions are the FR-1.28 floors (at least 300 transfers/s, p99
below 250 ms, error rate below 0.5 %) and `summary.json` is written from the same run the
assertions read.

## Design decisions

Written by the author; added at release.

## License

MIT. See [LICENSE](LICENSE).

The two ISO 20022 schemas in `api/src/test/resources/iso20022/` are not covered by it. They belong to the
organisations that submitted them; their terms are in [NOTICE.md](api/src/test/resources/iso20022/NOTICE.md).
