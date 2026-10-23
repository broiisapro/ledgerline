# Epic 06 — Proof suites

## Goal

Epic 06 is the evidence behind Ledgerline's central claim: the books always balance. It is not a
feature module — no endpoint or table exists because of it — but every other epic's guarantee is
only as good as the tests that would fail if the guarantee broke. The epic has two halves. The
property and race suites push random and concurrent workloads through the same code paths the API
uses and assert invariants after every step, so a subtle arithmetic, projection or locking bug
surfaces as a shrunk counterexample instead of a production incident. The contract, fuzz and load
tiers check the other direction: the HTTP surface matches its published OpenAPI document under
generated traffic, and the same surface sustains the throughput floor FR-1.28 promises.

The work was split by agent across waves: the in-memory property harness and race suites landed in
Wave 1, Epic 06's contract sweep, Schemathesis run and Gatling completion in Wave 3, and the
Postgres property tier and nightly workflow are Agent E's Wave 3 issues. This document describes
the merged proof machinery and marks the still-open pieces as pending.

| Area | Where | What proves it |
|---|---|---|
| Stateful property tiers (FR-1.25) | `ledger-core/src/test/**/property/**`, `ledger-core/src/testFixtures/**/gen/**`, `api/src/integrationTest/**/property/**` | every journal balances, projections equal the postings, replays never double-post |
| Race suites (FR-1.26) | `api/src/integrationTest/**/**RaceIT`, `IdempotencyAtomicityIT`, `HoldExpiryConcurrencyIT` | no lost update, no double spend, one effect per key, one payout per day |
| Contract validation (FR-1.27) | `api/src/integrationTest/**/support/ContractValidation`, `ContractCoverage`, controller ITs | request and response match `openapi/ledgerline.yaml`; every operation is exercised |
| Schemathesis (FR-1.27) | `scripts/schemathesis.sh`, `scripts/schemathesis/**`, `nightly.yml` | generated traffic finds no 5xx and no schema violation |
| Load test (FR-1.28) | `loadtest/**`, `load.yml` | 64 concurrent users sustain the throughput, p99 and error-rate floors |
| Workflows | `.github/workflows/ci.yml`, `nightly.yml`, `load.yml` | the tiers run where they belong: PR, nightly and dispatch |

## How it works

**Stateful property tiers (FR-1.25).** `LedgerPropertyRunner` drives jetCheck `ImperativeCommand`
scenarios against a `LedgerUnderTest`. Each scenario builds a chart of accounts for every currency
(including JPY) and then runs 4–16 weighted commands: create account, transfer, balanced post of 2
to 100 postings, mixed-layer post, forced debit, hold, release, four-posting FX conversion, reversal,
reversal-by-post, and the deliberately faulty entries that must be rejected (`unbalanced`,
`currency_mismatch`, `zero_amount`, `unknown_account`, and `insufficient_funds`). Commands draw every
choice through `ImperativeCommand.Environment`, so jetCheck can shrink a failing sequence by removing
commands and reducing generated values; the top-level scenario gets a fresh session per iteration,
which is what makes shrinking sound. After every step, `Invariants` recomputes everything from the
raw postings rather than trusting the implementation: the outcome is exactly the predicted result or
the predicted `RejectionCode`, a rejected request changed nothing, every stored entry balances per
currency and layer with 2–100 non-zero postings, the trial balance nets to zero, each account's
projection equals the sums recomputed from the postings, no account sits below its overdraft limit
outside an entry a forced type drove there, `verifyIntegrity()` still holds, the forced flag on the
result matches the balance effect, and — when the under-test exposes a reference implementation —
the two agree on every balance, the trial balance and every entry.

The runner batches 1,000 jetCheck scenarios per call (250 for the Postgres tier, where each
operation is a round trip), derives each batch's seed from `-Pledgerline.prop.seed`, counts
operations as they execute and prints the FR-1.25 line
`PROPERTY RUN: <n> operations, <s> sequences, seed=<seed>, violations=0`. A failure stops the run
without printing it and throws the shrunk minimal sequence plus jetCheck's `rechecking` string, so a
CI failure reproduces locally with the same seed.

The **in-memory PR tier** is `./gradlew :ledger-core:propertyTest` (at least 100,000 operations) and
is wired into `./gradlew check`. `InMemoryLedgerPropertyTest` runs the shared stateful harness against
`InMemoryLedger`; `ProjectionConsistencyPropertyTest` runs 10,000 operations with the projection
recomputed after every step. The algebraic properties sit beside them: `FeeSplitPropertyTest`
asserts `net + fee == gross` and one HALF_EVEN rounding for random gross, rate and fixed fee across
every currency; `BalanceMathPropertyTest` covers the balance arithmetic; `FxPropertyTest` covers the
`BigDecimal` conversion and its single rounding place. The **nightly tier** is
`./gradlew :ledger-core:propertyTestNightly` (at least 1,000,000 operations), same code and a larger
budget.

The **Postgres tier** runs the same command sequences against the real database. `PostgresLedgerPropertyTest`
uses `JooqLedgerUnderTest`: one fresh merchant per scenario (its row inserted directly, since the
scenario creates every account it uses), a `JooqLedgerService` bound to it, and an `InMemoryLedger`
as the reference after every step. The differential check therefore compares the two implementations
on every balance, the trial balance and every entry, mapped through the session's account and entry
indexes. The budget comes from `-Pledgerline.prop.postgres.ops` (10,000 in the PR tier, 1,000,000 in
the nightly tier; an explicit `-Pledgerline.prop.ops` overrides both tiers). A Postgres operation is a
round trip, so that tier batches 250 scenarios instead of 1,000 and still stops only at a batch
boundary. `IdempotentReplayPropertyTest` adds the replay tier over the real HTTP stack on a random
port: at least 1,000 randomized transfers, each sent once (201), replayed with the same key and a
byte-identical body (201, `Idempotent-Replayed: true`, byte-identical response, no second effect),
then reused with a mutated body (422 `idempotency_key_reused`). The Postgres tests live in the
integration-test source set because they start Testcontainers, so `:api:integrationTest` excludes the
`property` tag and the property tasks add that source set to their classpath instead; the nightly
command `./gradlew :api:propertyTestNightly -Pledgerline.prop.ops=1000000` delegates to
`:ledger-core:propertyTestNightly`, so one invocation prints both the in-memory and the Postgres
`PROPERTY RUN` lines.

**Race suites (FR-1.26).** `TransferRaceIT.hundredThreadsConserveMoneyAndNeverOverdraw` is the
lost-update proof: 100 threads run 200 transfers each among 10 accounts, two of them deliberately
hot, against real PostgreSQL. It asserts that money is conserved per currency, no account's
available balance ends below its limit, each successful response committed exactly one entry,
failures are only `insufficient_funds` or `concurrency_conflict`, and every `account_balances` row
equals the sums recomputed from the raw postings. Removing the `AND version = ?` predicate from the
projection update makes the stale reads count twice and fails the no-overdraw assertion — that is
the classic double-spend bug the test exists to catch.

`IdempotencyRaceIT.hundredConcurrentSameKeyPostsExactlyOnce` fires 100 concurrent identical requests
under one key with the handler held open so they genuinely overlap: exactly one effect commits, at
least one loser collides while the winner is in flight, and every response is either the identical
success body or `409 idempotency_request_in_progress`. The same class proves a reused key with a
different body answers `422` while the original still replays, and that a missing or malformed key
never reaches the handler. `IdempotencyAtomicityIT.crashAfterEffectBeforeResponseIsImpossible` injects
a failure after the ledger write and proves the stored response and the effect commit or roll back
together; it also drives managed mode across tx1 → external gap → tx2 and the conflict retry.

`PayoutRaceIT.twoConcurrentRunsProduceExactlyOnePayoutAndOneHold` overlaps two payout runs for the
same merchant, currency and day over real HTTP: the advisory lock serializes the check-compute-hold
insert and the unique `(merchant_id, currency, payout_date)` index is the database backstop, so
exactly one payout and one hold exist; a later run is a clean `422`, and the class also proves the
unique index rejects a raw second insert. `HoldExpiryConcurrencyIT` races two hold-release runs over
the same expired holds and asserts the `FOR UPDATE SKIP LOCKED` claim partitions them, so every hold
is released once and the journal holds no second release entry. All of these use real HTTP on random
ports rather than MockMvc, because the retry and locking behaviour lives below the MVC chain
(decision G8 forbids fixed ports).

**Contract validation (FR-1.27).** `ContractValidation` wires the Atlassian OpenAPI validator into
MockMvc against the committed `openapi/ledgerline.yaml`. `ContractValidation.valid()` validates the
request *and* the response in one matcher: path, query, headers (including the required
`Idempotency-Key` on mutating requests), request body, documented status, response content type and
response schema. Every controller integration test ends with `.andExpect(ContractValidation.valid())`,
so a controller that drifts from the spec fails its own test rather than a downstream consumer.
`ContractValidationIT` proves the negative case: an exchange the spec does not describe fails the
matcher, and the report names the violation.

Coverage is checkable, not conventional. `ContractCoverage` wraps the validator: once an exchange is
accepted, it records the `METHOD /path` operation it hit by matching the request against the spec's
path templates. `ContractCoverageIT` runs last in the integration suite (JUnit's
`ClassOrderer.OrderAnnotation`, enabled by `api/src/integrationTest/resources/junit-platform.properties`,
with `@Order(MAX_VALUE)`) and parses the spec itself, so an operation added to the contract without a
contract-validated exchange fails the build. It prints the coverage table
`CONTRACT COVERAGE: <covered>/<total> operations, <n> validated exchanges` with a per-operation count,
and it fails if a validated exchange matches no documented operation, which keeps the registry and
the spec from silently diverging. The check reads what the suite actually did; a hand-maintained list
cannot go stale.

The same contract is checked at the edges of CI's `openapi` job: Redocly lints the document with zero
errors, `openapi-typescript` regenerates `dashboard/src/api/schema.d.ts` and a diff fails the job, and
`:db:jooqCodegen` must leave `db/` unchanged. The dashboard therefore consumes the same schema the
validator enforces.

**Schemathesis (FR-1.27).** `scripts/schemathesis.sh` starts the pinned image
`schemathesis/schemathesis:4.31.1@sha256:e6d34d7d…` against the running compose API (default
`http://host.docker.internal:${LEDGERLINE_API_PORT}`, so the container reaches the host-published
port). It authenticates with the seed merchant's bearer key, resolved from
`LEDGERLINE_SCHEMATHESIS_API_KEY`, then `loadtest/build/seed/api-key.txt`, then the seed service log,
and passes the committed spec and a `schemathesis.toml` into the container read-only. The checks are
exactly `not_a_server_error` and `response_schema_conformance`: any 5xx fails, and any response body
that does not match the operation's documented schema fails. A hook in
`scripts/schemathesis/hooks.py` runs `before_call` and attaches a fresh `ik_<32 hex>` idempotency key
to every mutating request (K32); reusing one key across generated bodies would turn the run into a
tour of `422 idempotency_key_reused` instead of exercising the handlers. The run writes a JSON and a
JUnit report under `loadtest/build/reports/schemathesis/` and exits non-zero on any failure.

The image sets `SCHEMATHESIS_COVERAGE=true`, and its tracecov report handler in 4.31.1 expects CLI
parameters this build does not register, crashing before the first request; the script disables that
plugin (`SCHEMATHESIS_COVERAGE=false`) because the coverage report is not part of FR-1.27. The
Schemathesis job in `nightly.yml` brings its own compose stack up (dedicated project name and host
ports), seeds it, runs the script, uploads both reports and tears the stack down.

**Load test (FR-1.28).** `loadtest` is a Gatling 3.16 Java-DSL module. `TransferSimulation` runs the
FR-1.28 profile: a 30-second warm-up ramp to 64 concurrent users, then 120 seconds of closed workload
at 64 users calling `POST /v1/ledger/transfers` among the seed's 1,000 accounts. `LoadAccounts` reads
`loadtest/build/seed/accounts.csv` (or `LEDGERLINE_LOAD_ACCOUNTS`), tolerates a header and either a
bare id per line or a CSV row, and falls back to 1,000 shape-valid synthetic ids so the simulation
compiles and can be exercised without the seed. Every request gets a fresh `ik_<32 hex>` key (K32)
and the seed merchant's bearer key (`LEDGERLINE_LOAD_API_KEY`, then `build/seed/api-key.txt`, then a
`sk_test_` value in the accounts file). The Gatling assertions are the FR-1.28 floors: failed
requests below 0.5 %, p99 below 250 ms, throughput at least 300 transfers/s.

`writeLoadSummary` is a finalizer of `gatlingRun`, so the numbers are recorded even when an assertion
fails. It reads the newest run's `simulation.log` through Gatling's own `LogFileReader` and writes
`loadtest/build/reports/summary.json` with the nine FR-1.28 fields —
`transfers_per_sec`, `p50_ms`, `p95_ms`, `p99_ms`, `error_rate`, `conflict_retries_per_sec`, `jvm`,
`cpu`, `git_sha` — and prints `LOAD RESULT: transfers/s=<x> p99_ms=<y> errors=<z>%`. Because the
summary comes from the same log the HTML report and the assertions use, the published numbers cannot
disagree with the run that decided the build. `-Dledgerline.load.duration=short` (forwarded by
`loadtest/build.gradle.kts` to the simulation JVM) runs a 20-second, 8-user development profile
without the floors.

`HotAccountSimulation` sends every transfer between the same two seeded accounts at 16 users for a
minute to measure optimistic-concurrency retry pressure. It has no throughput floor; `after()` prints
`RETRY RATE: conflicts=<n> responses=<n> retry_rate=<p>%` from the simulation's own response counters
(the idempotency filter retries conflicts server-side, so only client-visible 409/503 answers are
counted), and its summary goes to `summary-hot-account.json` so an informational run never overwrites
the published transfer numbers. `load.yml` is dispatch-only: compose up with a dedicated project name
and host ports, seed, resolve the key, run the chosen profile, upload `summary.json` and the HTML
report, and always tear the stack down. The published numbers come from an idle-machine run recorded
by the orchestrator; a run taken while several agents are building is a pipeline check, not a
measurement.

**Workflows.** The PR pipeline's `java` job runs `./gradlew check`: unit tests, the integration suite
(Testcontainers PostgreSQL, contract validation, race suites) and the property PR tier, printing its
`PROPERTY RUN` lines. The `slow`-tagged tests are excluded from the PR tier and run in the nightly
`slowTest` task. `nightly.yml` (schedule plus dispatch) runs the 1,000,000-operation property tiers and
the Schemathesis fuzz run. `load.yml` (dispatch only) runs the Gatling profile against a seeded
compose stack. All three use the self-hosted macOS ARM64 runner with its one-job-at-a-time policy
(decision K27), a per-run compose project name and the same pinned images as the rest of the project.

## Key decisions and reasoning

- **Invariants are recomputed, never trusted.** The property harness reads the journal back and sums
  the raw postings for every assertion — balances, trial balance and the differential check. Trusting
  the projection would make a stale projection pass its own test.
- **jetCheck with a thin runner, not jqwik.** jetCheck 0.3.0 has no license restrictions and runs on
  the JUnit Platform the rest of the project uses. Its `ImperativeCommand` API is single-threaded, so
  `LedgerPropertyRunner` batches scenarios and counts operations itself; batching keeps a single
  jetCheck call from owning the whole million-operation budget and makes the seed arithmetic explicit.
- **Differential testing against `InMemoryLedger`.** The in-memory model is a second implementation of
  the same port, written independently of the jOOQ path. Running the same commands against both and
  comparing every step catches divergences that neither implementation's own assertions would.
- **Races use real HTTP, not MockMvc.** The idempotency filter's retry re-dispatches through the
  servlet container and the payout lock lives in a service transaction; a mock chain is single-use, so
  the race tests open a random port (decision G8) and overlap real requests.
- **The coverage check records, it does not list.** A static list of operations is a second spec that
  drifts on the first new endpoint. Recording the validator's accepted exchanges and comparing that to
  the parsed spec means the check can only pass when the suite really exercised the contract.
- **Fresh idempotency keys in fuzzing and load.** Both tiers generate many requests with different
  bodies; one shared key would make 422 the dominant response and hide handler behaviour. K32's
  token shape (`ik_` plus hex) keeps the header valid for the SF-token parser too.
- **The summary reads Gatling's log, not its Scala API.** `LogFileReader` gives the same counts and
  percentiles as the HTML report and the assertions, so a passing assertion cannot coexist with a
  summary that says otherwise.
- **Separate summary files per simulation.** The writer is a finalizer of every run; naming the
  hot-account and smoke files apart from `summary.json` keeps an informational run from replacing the
  numbers the README publishes.

## Interfaces for future epics

- **`LedgerUnderTest`** is the seam for a new implementation: `JooqLedgerUnderTest` and
  `InMemoryLedgerUnderTest` both plug into the same runner, and a differential wrapper compares any
  two implementations.
- **`LedgerPropertyRunner.run(operationsTarget, seed, underTestFactory)`** is the entry point for a new
  tier; the PR and nightly tasks differ only in the operations budget.
- **`ContractValidation.valid()`** is the one matcher every controller IT uses. New endpoints get
  request and response validation by adding the matcher; `ContractCoverage` records them automatically,
  so the coverage check covers new operations without an edit.
- **`scripts/schemathesis/hooks.py`** is the place for per-request generated parameters (keys, version
  headers) as the contract grows; the TOML config is the place for headers and generation settings.
- **`LoadAccounts` / `LoadProfile`** keep the seed's data contract and the run profile out of the
  simulations; a new scenario reads the same feeder and key resolution.
- **`nightly.yml` / `load.yml`** are dispatchable entry points; the orchestrator records the published
  numbers from an idle run, not from a PR.

## Deviations from the plan

- **The coverage check is a report in the integration suite, not a separate task.** Running it last in
  the same JVM as the exchanges it counts avoids a second suite or a build-file task, and the class
  order is a test-source-set setting (`junit-platform.properties`) rather than a production change.
- **`SCHEMATHESIS_COVERAGE=false`.** The pinned 4.31.1 image's tracecov handler is unusable in this
  configuration; FR-1.27 does not ask for its report, and the required checks still run.
- **The load summary writer reads the run log.** Gatling's Scala `RunStats` API is not part of the
  Java DSL; the log reader is stable across 3.16 and produces the nine fields without a second
  dependency.
- **The hot-account summary is a separate file.** FR-1.28 names `summary.json` for the transfer run;
  the informational scenario keeps its own file so the published artifact stays stable.

## Known limitations and deferred items

- **The nightly workflow's property job depends on issue #85.** The tiers themselves are merged and
  run in the PR pipeline (in-memory and Postgres); the scheduled workflow that runs the million-
  operation budget is agent-e's #85, which lands in the same `nightly.yml` as the Schemathesis job.
  Until it merges, the nightly command is available on the command line but not on a schedule.
- **Schemathesis runs in the nightly and dispatch tiers, not on every PR.** The single-core runner
  (K27) makes a full fuzz run on the PR path compete with every other job; the PR tier keeps contract
  validation and the coverage check, which are deterministic and cheap.
- **The published load numbers are not in this document.** They come from an idle-machine run and are
  recorded in `summary.json` and the README by the orchestrator; a run taken while agents are building
  is a floor check, not a measurement.
- **Phase 2 scenarios** (multiple concurrency strategies, broker kill, event-sourced rebuild) are out
  of scope; the harnesses above are the Phase 1 evidence.
