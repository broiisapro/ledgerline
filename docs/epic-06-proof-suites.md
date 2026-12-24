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

| Area | Where | What proves it |
|---|---|---|
| Stateful property tiers (FR-1.25) | `ledger-core/src/test/**/property/**`, `ledger-core/src/testFixtures/**/gen/**`, `api/src/integrationTest/**/property/**` | every journal balances, projections equal the postings, replays never double-post |
| Race suites (FR-1.26) | `api/src/integrationTest/**/**RaceIT`, `IdempotencyAtomicityIT`, `HoldExpiryConcurrencyIT` | no lost update, no double spend, one effect per key, one payout per day |
| Contract validation (FR-1.27) | `api/src/integrationTest/**/support/ContractValidation`, `ContractCoverage`, controller ITs | request and response match `openapi/ledgerline.yaml`; every operation is exercised |
| Schemathesis (FR-1.27) | `scripts/schemathesis.sh`, `scripts/schemathesis/**`, `nightly.yml` | generated traffic finds no 5xx and no schema violation |
| Load test (FR-1.28) | `loadtest/**`, `load.yml`, `compose.yaml` (api and Postgres resources, JVM flags, Hikari) | 64 concurrent users sustain the throughput, p99 and error-rate floors; every failure is classified by status and problem code |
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
ports rather than MockMvc, because the retry and locking behaviour lives below the MVC chain,
and fixed ports would collide with other stacks on the same machine.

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
the spec from silently diverging. Against the committed contract on `main` it prints
`CONTRACT COVERAGE: 60/60 operations, 173 validated exchanges`. The check reads what the suite
actually did; a hand-maintained list cannot go stale.

The same contract is checked at the edges of CI's `openapi` job: Redocly lints the document with zero
errors, `openapi-typescript` regenerates `dashboard/src/api/schema.d.ts` and a diff fails the job, and
`:db:jooqCodegen` must leave `db/` unchanged. The dashboard therefore consumes the same schema the
validator enforces.

**Schemathesis (FR-1.27).** `scripts/schemathesis.sh` starts the pinned image
`schemathesis/schemathesis:4.31.1@sha256:e6d34d7d…` against the running compose API (default
`http://host.docker.internal:${LEDGERLINE_API_PORT}`, so the container reaches the host-published
port). It fuzzes with its own throwaway merchant: unless `LEDGERLINE_SCHEMATHESIS_API_KEY` names a
key to reuse, the script provisions a fresh merchant through the compose `seed` service's
`provision` mode (the smoke check's path) and reads the `SEED RESULT:` line, so the run can never
spend the load test's accounts or change its balances. The committed spec and a
`schemathesis.toml` are passed into the container read-only. The checks are
exactly `no_unplanned_server_error` and `response_schema_conformance`: any 5xx fails, and any response
body that does not match the operation's documented schema fails. The first is the built-in
`not_a_server_error` with one exception: an operation whose contract lists `501` is agreed on but may
not be built yet, so its `501` with the code `not_implemented` passes. A hook in
`scripts/schemathesis/schemathesis_hooks.py` runs `before_call` and attaches a fresh `ik_<32 hex>` idempotency key
to every mutating request; reusing one key across generated bodies would turn the run into a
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
compiles and can be exercised without the seed. Every request gets a fresh `ik_<32 hex>` key
and the seed merchant's bearer key (`LEDGERLINE_LOAD_API_KEY`, then `loadtest/build/seed/api-key.txt`, then a
`sk_test_` value in the accounts file). The Gatling assertions are the FR-1.28 floors: failed
requests below 0.5 %, p99 below 250 ms, throughput at least 300 transfers/s.

Every run now leaves three artefacts instead of one number. `writeLoadSummary` is a finalizer of
`gatlingRun`, so the numbers are recorded even when an assertion fails. It reads the newest run's
`simulation.log` through Gatling's own `LogFileReader` and writes `loadtest/build/reports/summary.json`
with the nine FR-1.28 fields — `transfers_per_sec`, `p50_ms`, `p95_ms`, `p99_ms`, `error_rate`,
`conflict_retries_per_sec`, `jvm`, `cpu`, `git_sha` — and prints `LOAD RESULT: transfers/s=<x>
p99_ms=<y> errors=<z>%`. Because the summary comes from the same log the HTML report and the
assertions use, the published numbers cannot disagree with the run that decided the build.

The failures are classified, not merely counted. `LoadErrors` keys every non-201 response by HTTP
status and the RFC 9457 problem `code` from the body (`000/no_response` when the exchange produced no
response at all, `<status>/no_code` when the body carried none), writes the counts to
`loadtest/build/reports/errors.json`, and the writer prints the single `LOAD ERRORS:
422/insufficient_funds=12 503/concurrency_conflict=2` line directly after `LOAD RESULT`
(`LOAD ERRORS: none` on a clean run). A bare percentage cannot tell a product failure from a
scenario that ran out of headroom or a request that never got a response; the classification is what
turns a floor failure into a cause. Three deliberate short runs proved the line: a wrong key
produced `LOAD ERRORS: 401/unauthenticated=29855` (100.00 %), a feeder with ten unknown ids produced
`LOAD ERRORS: 404/not_found=188` (1.81 %), and a stack whose accounts were driven to their overdraft
limit produced `LOAD ERRORS: 422/insufficient_funds=9` (0.49 %); the totals equalled Gatling's own
KO counts for the runs. The wrong-key run predates the funding step; `LEDGERLINE_LOAD_FUNDING=off`
reproduces it now, because funding cannot succeed without a valid key.

An earlier run's 1.26 % was the third class, and it was a test-side problem. The seeded load
accounts start at zero with a 1e9 overdraft, and `POST /v1/ledger/transfers` credits the
`to_account`, so a profile that starts after a fuzz run shared its merchant and drove accounts to
their limit rejects every transfer into a drained account with `422 insufficient_funds`.
Reproducing that state with thirteen drained accounts made the short profile print the 422 class
above; the same missing headroom is what that run
measured. `TransferSimulation` and `HotAccountSimulation` now top up every seeded account through
balanced `OPENING` entries in `before()` — one entry per 99 accounts plus the merchant's
`merchant_balance` liability, which keeps every entry within the 100-posting limit and the trial
balance at zero — outside the injection window. The measured profile therefore cannot be turned into
a tour of the funds guard by an earlier run. `LEDGERLINE_LOAD_FUNDING=off` keeps the old behaviour for
a deliberate error-path test. The fuzz script now provisions a merchant of its own
(#192), so an earlier fuzz run can no longer touch the accounts this profile uses.

`conflict_retries_per_sec` is now the API's number, not the client's. The filter retries conflicts
server-side, so counting 409/503 answers measures exhausted retries, not retries — an earlier
summary reported `0.0000` while the hot-account run reported 3.55 % client-visible conflicts.
`LoadRetries` scrapes `ledgerline_concurrency_retries_total` from `/actuator/prometheus` in the
simulation's `before()` and `after()` hooks (retrying a refused scrape), and `LoadSummary` divides
the delta by the measured window, prints `LOAD RETRIES: ledgerline_concurrency_retries_total +N over
Xs = Y/s`, and writes the rate into `conflict_retries_per_sec`. An unavailable scrape is `-1` and the
line says so; it is never rounded to zero. `LoadCounters` keeps the client-visible 409/503 count only
for the informational `RETRY RATE` line of the hot-account run.

The tail was three things, and only one of them was the API. First, the load generator opened a
TCP connection per request. A closed injection with a scenario that ends after one request starts a
fresh virtual user — and a fresh connection and Tomcat session — for every transfer, so a 150 s run
at 850 transfers/s opened 129,362 connections and exhausted the host's ephemeral ports: the second
half of the run failed with `Can't assign requested address` and `Premature close`, which the
classifier counted as `000/no_response`. Sharing one connection pool across the users
(`http.shareConnections()` in `TransferSimulation`, assertions unchanged) keeps the 64-user closed
workload and removes that client-side ceiling: the same server configuration then ran 897.8
transfers/s at p99 196 ms with zero errors. The spread between earlier runs has the same shape: they
measured through the same churning client, and its connection budget is a ceiling that moves
with the host and the request rate, not with the pool or the api quota.

Second, Postgres was saturated. An earlier run measured it at 100 % of its one-core quota while
the api waited; the baseline run reproduced 95.6 % mean / 108 % max. Compose now gives Postgres two
cores (`cpus: 2`); at the final profile it uses 182.9 % mean / 212 % max, so the second core carries
real work rather than idling. Memory stays 512m with the 128 MB `shared_buffers` default because the
seeded database is ~18 MB, and `max_connections` stays at its 100 default, which covers the
24-connection pool several times over.

Third, the collector. The image's `ENTRYPOINT` selects SerialGC, and the baseline run recorded a
633 ms full pause inside the measured window (earlier runs saw 0.36-0.69 s). Compose replaces the entrypoint
with the same documented heap and stack flags plus `-XX:+UseG1GC -XX:MaxGCPauseMillis=50`; the final
run's 380 young pauses averaged 5.9 ms and no full pause appeared. The running process proves the
flags (`/proc/1/cmdline`; the JRE image ships no `jcmd`) and the collector (Micrometer's
`jvm_gc_pause_seconds` reports `gc="G1 Young Generation"`). The hosted 512 MB profile
(`docker/Dockerfile.api` and `render.yaml`) keeps SerialGC and its flags; the override is compose-only
because a compose `command` is appended after `-jar /app/app.jar` and would reach Spring, not the JVM.
The same entrypoint sets `-Dserver.tomcat.max-keep-alive-requests=-1`, so the shared pool is not
recycled every 100 requests.

Hikari stays at 24. The API-key `last_used_at` update is now gated to once per key per minute (#185),
so a transfer takes three acquisitions instead of four; at the final profile the pool waited 6.5 ms
per acquisition and held a connection 4.3 ms, with no pool timeout. The retry policy is unchanged:
the server counter recorded 43.8-69.6 retries/s (roughly 5 % of requests taking one retry) with zero
client-visible 409/503.

The compose demo limiter is deliberately far above the profile: the load reaches the container from
the Docker bridge address (not loopback) at ~1,600 transfers/s, and the former 100,000-request/minute
budget turned the surplus into `429 rate_limited` in one measured run. The local budget is now
10,000,000/minute; the hosted demo keeps its 10.

The final profile on the build Mac: 1,509.4 transfers/s, p50 29 ms, p95 87 ms, p99 147 ms, 0.00 %
errors. The earlier 568/s at p99 312 ms was not a property of the server configuration: the same
configuration with the connection fix reached 897.8/s at p99 196 ms, and the two server changes took
it to 1,509/s at p99 147 ms. Run-to-run variance still tracks the host — these measurements were
taken while other work shared the machine, at load average 7-16 — so they decide the
configuration; the README records a run on an idle machine.
`-Dledgerline.load.duration=short` (forwarded by `loadtest/build.gradle.kts` to the simulation JVM)
runs a 20-second, 8-user development profile without the floors.

`HotAccountSimulation` sends every transfer between the same two seeded accounts at 16 users for a
minute to measure optimistic-concurrency retry pressure. It has no throughput floor; `after()` prints
`RETRY RATE: conflicts=<n> responses=<n> retry_rate=<p>%` from the simulation's own response counters
(the idempotency filter retries conflicts server-side, so only client-visible 409/503 answers are
counted), and its summary goes to `summary-hot-account.json` so an informational run never overwrites
the published transfer numbers. Both summaries carry the server-side `conflict_retries_per_sec`, so
the hot run's client-visible rate cannot be mistaken for the retry rate. `load.yml` is dispatch-only:
compose up with a dedicated project name and host ports, seed, resolve the key, run the chosen
profile, upload `summary.json` and the HTML report, and always tear the stack down.

**Workflows.** The PR pipeline's `java` job runs `./gradlew check`: unit tests, the integration suite
(Testcontainers PostgreSQL, contract validation, race suites) and the property PR tier, printing its
`PROPERTY RUN` lines. The `slow`-tagged tests are excluded from `integrationTest` and run in the
`slowTest` task. `nightly.yml` (weekly schedule plus dispatch) runs
`./gradlew :api:propertyTestNightly :api:slowTest -Pledgerline.prop.ops=1000000`, which prints both
the in-memory and Postgres `PROPERTY RUN` lines, and a `schemathesis` job that brings its own compose
stack up, seeds it, runs the fuzz script, uploads the reports and tears the stack down.
It also runs the suites a pull request leaves out, each in a job of its own: `streaming` (tests that
start a broker), `failover` (tests that start a second database), and `concurrency-optimistic`,
`concurrency-serializable` and `concurrency-pessimistic` (the integration and property tests under
each locking strategy).
`load.yml` (dispatch only) runs the Gatling profile against a seeded compose stack. All three run on
GitHub-hosted `ubuntu-latest` runners and use a per-run compose project name and the same pinned
images as the rest of the project.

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
  the race tests open a random port and overlap real requests.
- **The coverage check records, it does not list.** A static list of operations is a second spec that
  drifts on the first new endpoint. Recording the validator's accepted exchanges and comparing that to
  the parsed spec means the check can only pass when the suite really exercised the contract.
- **Fresh idempotency keys in fuzzing and load.** Both tiers generate many requests with different
  bodies; one shared key would make 422 the dominant response and hide handler behaviour. The
  token shape (`ik_` plus hex) keeps the header valid for the SF-token parser too.
- **The summary reads Gatling's log, not its Scala API.** `LogFileReader` gives the same counts and
  percentiles as the HTML report and the assertions, so a passing assertion cannot coexist with a
  summary that says otherwise.
- **Separate summary files per simulation.** The writer is a finalizer of every run; naming the
  hot-account and smoke files apart from `summary.json` keeps an informational run from replacing the
  numbers the README publishes.
- **Classify failures before chasing them.** An error percentage is an alarm; the status/problem-code
  key is the diagnosis. The classifier runs in the simulation, so the counts come from the responses
  the assertions saw, and the one `LOAD ERRORS` line is printed next to `LOAD RESULT` where the floor
  failure is read.
- **The retry metric belongs to the server.** The retries that keep the books consistent happen inside
  the idempotency filter's re-dispatch; only the exhausted ones reach the client, so a client counter
  answers a different question. Scraping the API's own counter before and after the run is the only
  measurement that can tell a busy stack from a healthy one, and an unavailable scrape is reported as
  unavailable instead of zero.
- **Size the pool, then give the core to the saturated container.** A transfer used to take four
  connections, which made the pool the first queue. Since #185 it takes three, and the final profile
  waits 6.5 ms per acquisition at 24 connections. The next ceiling was Postgres at one core, so the
  second core went to the database rather than to a larger pool.
- **The load generator is part of the measurement.** A closed workload that starts a new virtual user
  per request also starts a new TCP connection and HTTP session per request, and at FR-1.28 rates
  that exhausts the client's ephemeral ports. The shared connection pool is what makes the floors a
  statement about the API instead of about the generator's socket budget.
- **A compose-only collector override.** The image's entrypoint is right for the 512 MB hosted
  service, so the G1 override lives in `compose.yaml` and the Dockerfile keeps SerialGC; neither
  `JAVA_TOOL_OPTIONS` (an explicit `-XX:+UseSerialGC` wins over it) nor a compose `command` (appended
  after `-jar`) can express the change.
- **A busy-machine run is labelled.** Every run prints the machine's load average, and the docs say
  which numbers are configuration evidence and which are the published measurement.
- **Fund the accounts; do not trust the previous run.** A profile's starting balances are not under
  the test's control: the load merchant's accounts persist across runs. A balanced opening entry in
  `before()` restores headroom without touching the measured window or the books, and the dedicated
  fuzz merchant (#192) removes the cross-tier case entirely.

## Interfaces for future epics

- **`LedgerUnderTest`** is the seam for a new implementation: `JooqLedgerUnderTest` and
  `InMemoryLedgerUnderTest` both plug into the same runner, and a differential wrapper compares any
  two implementations.
- **`LedgerPropertyRunner.run(operationsTarget, seed, underTestFactory)`** is the entry point for a new
  tier; the PR and nightly tasks differ only in the operations budget.
- **`ContractValidation.valid()`** is the one matcher every controller IT uses. New endpoints get
  request and response validation by adding the matcher; `ContractCoverage` records them automatically,
  so the coverage check covers new operations without an edit.
- **`scripts/schemathesis/schemathesis_hooks.py`** is the place for per-request generated parameters (keys, version
  headers) as the contract grows; the TOML config is the place for headers and generation settings.
- **`LoadAccounts` / `LoadProfile`** keep the seed's data contract and the run profile out of the
  simulations; a new scenario reads the same feeder and key resolution.
- **`nightly.yml` / `load.yml`** are dispatchable entry points; the published numbers come
  from a run on an idle machine, not from a PR.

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
- **The retry rate is scraped, not simulated.** The simulation's own 409/503 counter remains only for
  the hot-account `RETRY RATE` line; FR-1.28's `conflict_retries_per_sec` is the API's counter. The
  cost is a dependency on `/actuator/prometheus` being reachable at both ends of the window; when it
  is not, the field is `-1` and the run prints `unavailable`, because a false zero is worse than an
  admitted gap.

## Known limitations and deferred items

- **Schemathesis runs in the nightly and dispatch tiers, not on every PR.** A full fuzz run
  needs its own seeded stack and its generated traffic differs between runs; the PR tier keeps
  contract validation and the coverage check, which are deterministic and cheap.
- **Bearer requests create a Tomcat session per request.** Spring Security's default session policy
  saves the security context to an `ll_session`, and the load profile starts a fresh user (with a
  fresh cookie jar) per request, so the final run created 226,470 sessions. It costs a `Set-Cookie`
  header per response and memory in the session manager. Making the bearer paths stateless is an
  `api/**` decision for the API owner; the load profile is correct without it.
- **The published load numbers are not in this document.** They come from an idle-machine run and are
  recorded in `summary.json` and the README; a run on a busy machine
  is a floor check, not a measurement. The configuration evidence (pool waits, GC pauses, CPU quotas)
  is in this document; `errors.json` and the `LOAD ERRORS` line are what make a future failure
  self-describing.
- **The fuzz merchant comes from the compose seed service.** `scripts/schemathesis.sh` provisions
  its merchant through `docker compose run seed`, so it needs a running compose stack; a
  deployment outside compose must pass `LEDGERLINE_SCHEMATHESIS_API_KEY` explicitly.
- **Phase 2 scenarios** (multiple concurrency strategies, broker kill, event-sourced rebuild) are out
  of scope; the harnesses above are the Phase 1 evidence.
