# Epic 00 — Foundation

## Goal

Epic 00 lays the ground the four Phase 1 workstreams (ledger engine, processor simulator, correctness
infrastructure, dashboard, payments, reconciliation) build on: a reproducible build, the complete V1
database schema with its proofs, every frozen interface as compiling code, the design-first contract,
the frontend skeleton, and CI. Nothing in the epic implements business behaviour; it makes the shape
of the system unarguable so that later epics only fill it in.

Two workstreams delivered the epic, merged strictly in order:

| Issue | PR | Scope |
|---|---|---|
| #1 | #9 | Gradle skeleton, version catalog, convention plugins, dependency locking, CI `java` and `attribution` jobs |
| #2 | #11 | `ledger-core`: domain types, the `LedgerService` port, the payment intent state machine, the in-memory reference ledger |
| #3 | #14 | `db`: V1 baseline schema, roles, balance and immutability triggers, committed jOOQ classes, `compose.yaml` Postgres service, `.env.example` |
| #4 | #15 | `api` and `processor-sim` skeletons, frozen interface stubs, `PostgresIT`, ArchUnit rules, `docs/architecture.md` |
| #5 | #10 | `openapi/ledgerline.yaml`, the pnpm workspace, Redocly lint, CI `openapi` job |
| #6 | #12 | `dashboard` scaffold on MSW with generated types and the payments list, CI `dashboard` job |
| #7 | #13 | `tools/webhook-sink`, the reference Standard Webhooks consumer |
| #8 | this PR | jOOQ drift check in CI, this document, the README |

## How it works

**Build.** Gradle 9.8.1 with the Kotlin DSL, a committed wrapper pinned by `distributionSha256Sum`,
and the foojay resolver convention so the JDK 25 toolchain is provisioned on any machine
(decision S1). `build-logic` holds four convention plugins: `ll.java` (toolchain, UTF-8,
`-parameters`, JUnit 6 through the Boot BOM, dependency locking, the `resolveAndLockAll` helper),
`ll.spring-app`, `ll.integration-test` (an `integrationTest` source set wired into `check`,
Testcontainers BOM and random ports) and `ll.property-test` (the `propertyTest` PR tier wired into
`check` and the `propertyTestNightly` tier that is not, both forwarding `-Pledgerline.prop.ops` and
`-Pledgerline.prop.seed`). Every version lives in `gradle/libs.versions.toml`, and every module
commits its `gradle.lockfile`.

Modules: `build-logic`, `ledger-core` (JDK only), `db`, `processor-sim`, `api`, `loadtest`, plus the
pnpm workspace with `dashboard` and `tools/webhook-sink`, and `openapi/ledgerline.yaml`. A clean
`./gradlew check` runs every tier — unit and integration — and reported 430 tests at the end of the
epic.

**Database.** `db/src/main/resources/db/migration/V1__baseline.sql` creates every Phase 1 table with
its constraints and indexes, as `ledgerline_owner`; `docker/postgres/init/01-roles.sql` defines both
roles and is shared by compose, the integration tests and the code generator. Balance enforcement is
a `DEFERRABLE INITIALLY DEFERRED` constraint trigger (`postings_balanced_ct`) that re-checks the
whole entry per currency and layer and raises SQLSTATE `23514` with the message prefix
`ledgerline: unbalanced entry`, plus a deferred trigger requiring at least two postings per entry
(decision K2). The journal is append-only for every role: `forbid_mutation` fires on `UPDATE`,
`DELETE` and `TRUNCATE` on `journal_entries` and `postings`, and the app role holds only `SELECT`
and `INSERT` there, so those statements fail with `42501` before a trigger is even reached
(FR-1.3). The jOOQ classes under `db/src/generated/java` are produced by
`./gradlew :db:jooqCodegen` (Testcontainers PostgreSQL pinned by digest + Flyway + jOOQ codegen, no
third-party plugin) and are compiled as a source directory of the main source set, so a plain build
never needs Docker. `UnbalancedInsertRejectedIT` and `JournalImmutableIT` prove the triggers against
real PostgreSQL for both roles.

**Contract.** `openapi/ledgerline.yaml` is the design-first source of truth: every Phase 1 path,
operation id, schema name and problem `code` is frozen here, with an example for every response.
`pnpm openapi:lint` (Redocly, recommended ruleset) gates it, `pnpm openapi:types` produces
`dashboard/src/api/schema.d.ts`, and `dashboard/scripts/generate-mocks.mjs` produces the MSW
handlers, the currency exponent table and the enum value lists from the same file. CI fails on any
drift in the generated types or the jOOQ classes.

**API and simulator skeletons.** `api` is a Spring Boot 4.1.1 application on virtual threads:
`LedgerlineApplication`, a `common` package with the prefixed id generator (decision K5),
`MerchantId`, `TransactionHelper` and the only `Clock` touch point (`TimeConfig`); a `web` package
with `ApiProblem`, `GlobalExceptionHandler` (RFC 9457 problem+json, including a `not_implemented`
code so every stub answers `501` in the contract's error shape), `RequestIdFilter` and the
`NotImplementedController`; and the frozen interfaces as stubs in their packages (`processor`,
`outbox`, `idempotency`, `versioning`, `webhooks`, `ledger`), where `JooqLedgerService` implements
the port and throws `UnsupportedOperationException` until the ledger engine lands, and
`LedgerWriter` is the single class allowed to reference the `JOURNAL_ENTRIES`/`POSTINGS` tables.
Configuration is split into `application.yaml` plus one `application-<area>.yaml` per workstream
(auth, idempotency, ledger, outbox, payments, recon, sim, versioning, webhooks) imported through
`spring.config.import` (decision A10). `PostgresIT` is the shared integration base: one singleton
Testcontainers PostgreSQL started with the same roles script and digest-pinned image as compose,
Flyway migrating as `ledgerline_owner` and the application datasource connecting as
`ledgerline_app` through `@DynamicPropertySource` — deliberately not `@ServiceConnection`, which
could only wire one of the two roles that the schema requires. `ApplicationContextIT` boots the
application against it and `ProblemJsonIT` pins the error shape. `ArchitectureTest` enforces the
rules that keep the invariants honest: business time only from the injected `Clock`, the journal
tables referenced only by `LedgerWriter`, and no floating-point money fields anywhere in
`dev.ledgerline`. `processor-sim` holds the `ProcessorEngine` interface, the `SimHttpApp` skeleton
with its own `application.yaml`, and `test-cards.yaml` (the FR-1.11 allowlist, parsed by
`TestCardsTest`). `docs/architecture.md` is committed verbatim as supplied.

**Frontend.** The dashboard is a Vite SPA whose shell, navigation, login screen, keyboard focus
handling, dark mode and simulation footer come from Epic 00; every FR-1.29 page is registered but
only the payments list (filters, cursor pagination, TanStack Table) and the page routing are
implemented. `tools/webhook-sink` is a Node reference consumer that verifies Standard Webhooks
signatures with the official `standardwebhooks` library.

**CI.** Four jobs on the self-hosted macOS ARM64 runners with `ci-${{ github.head_ref }}`
concurrency: `java` (`./gradlew check`), `attribution` (the locked-decision H2 scan), `openapi`
(Redocly lint, generated-types drift, jOOQ drift) and `dashboard` (lint, typecheck, test, build).
Per locked decision H1 the jobs become required checks only after each has reported on a PR; the
`java` and `attribution` jobs landed with #1, `openapi` with #5 and `dashboard` with #6.

**Local environment.** `compose.yaml` ships the Postgres service with a health check, `mem_limit:
512m` and the roles init script mounted; the api, processor-sim, webhook-sink and seed services are
commented placeholders that name the epic that adds them. `.env.example` documents every variable
with safe local defaults, including the `DOCKER_HOST` note for Testcontainers.

## Key decisions and reasoning

- **Deferred constraint trigger for balance (K2).** PostgreSQL constraint triggers can only be
  `FOR EACH ROW` and cannot use transition tables, so the function re-checks the whole entry instead
  of the inserted row; `postings(entry_id)` is indexed for it. The `entries_complete` marker stays
  the documented fallback if load tests show a cost.
- **Append-only enforced twice.** The grants (no `UPDATE`/`DELETE`/`TRUNCATE` for the app role) and
  the `forbid_mutation` triggers (every role) are independent, so neither a pool misconfiguration
  nor a superuser session can rewrite the journal.
- **Committed jOOQ code (S4).** Compiling never needs Docker, and CI makes drift impossible: the
  `openapi` job regenerates the classes and fails when `db/` changes.
- **`LedgerService` in `ledger-core`, `TimeConfig`, and ids.** The port and all value types are JDK
  only, so the in-memory reference model and the Postgres implementation can be compared directly
  (FR-1.25's differential check). `Ids` is the single implementation of the prefixed UUIDv7 format
  built from the injected `Clock` and `SecureRandom` (K5).
- **`PostResult` as a sealed interface** rather than exceptions: a rejected posting is a normal
  ledger outcome, and `Posted.overdrawnByForcedEntry` carries the FR-1.6 forced-entry flag to the
  API response and the timeline.
- **`dispute_won` needs the prior state.** FR-1.10 returns a won dispute to the status it had before
  the dispute; the frozen two-argument `next(state, action)` cannot know it, so the state machine
  exposes a three-argument form the payments flow must use and reports the transition as `Illegal`
  in the two-argument form rather than guessing.
- **Design-first OpenAPI 3.0.3 (architecture section 5).** One committed contract lets backend,
  dashboard and tests proceed in parallel and makes drift a CI failure; 3.0.3 is chosen for
  validator compatibility, which is why the event payload schemas live under `components/schemas`
  instead of the 3.1 `webhooks` keyword.
- **One `Problem` schema per status, with an example per code.** Error responses are shared
  components (`BadRequest400` … `ServiceUnavailable503`) whose examples cover every documented code,
  so no operation can document a code without a response example.
- **Generated frontend types and mocks from the contract.** `openapi-typescript` and the mocks
  generator are the only sources of API shapes in the dashboard; `mocks:generate` is re-runnable and
  its output is committed, so `pnpm install` alone is enough to build and test.
- **Route registration by convention.** Each page exports `meta` and a route from
  `src/pages/<page>/route.ts`; a single `import.meta.glob` collects them, so page work never edits a
  shared route table (PRD section 10).
- **MSW as the default request path in development, and the contract as the mock source.** The
  browser worker is started by `main.tsx` in dev only; the node interceptor is used by Vitest with
  `onUnhandledFrame: "error"` so an unmocked request fails a test instead of escaping to the network.
- **Reference consumer over re-implementation.** `tools/webhook-sink` verifies signatures with the
  official `standardwebhooks` library, which is what makes the Java signer's interoperability a
  testable claim rather than an assertion (FR-1.20).
- **`@DynamicPropertySource` rather than `@ServiceConnection` in `PostgresIT`.** The schema needs
  two roles — Flyway migrates as `ledgerline_owner`, the application connects as `ledgerline_app` —
  and `@ServiceConnection` can only wire the container's superuser. Proving the app can *only*
  connect as the narrow role is the point of the base class.
- **`processor-sim` has its own outcome vocabulary** (`ProcessorEngine.Outcome`/`Result`/`Event`):
  the module depends on `ledger-core` only, so it cannot reference `ProcessorClient`; the api's
  adapters map between the two, which is also what keeps embedded mode a thin adapter.
- **The integration-test container image and roles script come from `ll.integration-test`**, so no
  module can start a database that differs from compose or from another module's tests.
- **`.gitleaks.toml` allowlist scoped to the generated artifacts.** The contract documents the
  public Standard Webhooks test vector and fabricated `sk_test_` examples on purpose; its own lines
  carry inline `gitleaks:allow` markers, while `schema.d.ts` and `handlers.generated.ts` cannot,
  because CI requires them to regenerate byte-identically.

## Interfaces for future epics

**Frozen interfaces.** Signature changes need orchestrator approval through a contract PR
(decision A7).

| Interface / type | Package | Module |
|---|---|---|
| `Money`, `CurrencyCode`, `CurrencyMismatchException` | `dev.ledgerline.core` | `ledger-core` |
| `AccountType`, `NormalSide`, `Layer`, `EntryType`, `RejectionCode` | `dev.ledgerline.core` | `ledger-core` |
| `AccountId`, `EntryId`, `Ids`, `Cursor`, `Page`, `EntryQuery` | `dev.ledgerline.core` | `ledger-core` |
| `Account`, `NewAccount`, `Balances`, `Totals`, `TrialBalance`, `IntegrityReport` | `dev.ledgerline.core` | `ledger-core` |
| `PostingRequest`, `Posting`, `EntryRequest`, `JournalEntry` | `dev.ledgerline.core` | `ledger-core` |
| `PostResult` (`Posted` / `Rejected`), `LedgerService` | `dev.ledgerline.core` | `ledger-core` |
| `EntryValidator`, `BalanceMath`, `FeeCalculator`, `FxMath` | `dev.ledgerline.core` | `ledger-core` |
| `PaymentIntentStateMachine`, `PiState`, `PiAction`, `Transition` | `dev.ledgerline.core` | `ledger-core` |
| `InMemoryLedger` (reference model), `LedgerFixtures` | `dev.ledgerline.core`, `..core.fixtures` | `ledger-core` (`testFixtures`) |
| `ProcessorClient` and its outcome records | `dev.ledgerline.api.processor` | `api` |
| `IdGenerator`, `MerchantId`, `TimeConfig`, `TransactionHelper` | `dev.ledgerline.api.common` | `api` |
| `ApiProblem`, `GlobalExceptionHandler`, `RequestIdFilter` | `dev.ledgerline.api.web` | `api` |
| `EventPublisher`, `DomainEvent` | `dev.ledgerline.api.outbox` | `api` |
| `IdempotencyStore`, `Claim`, `StoredResponse` | `dev.ledgerline.api.idempotency` | `api` |
| `ResponseTransformer`, `ApiVersion` | `dev.ledgerline.api.versioning` | `api` |
| `WebhookSigner` | `dev.ledgerline.api.webhooks` | `api` |
| `LedgerWriter` (the only class allowed to touch the journal tables) | `dev.ledgerline.api.ledger` | `api` |
| `ProcessorEngine`, `SimHttpApp` | `dev.ledgerline.sim` | `processor-sim` |
| jOOQ classes (`ACCOUNTS`, `JOURNAL_ENTRIES`, …) | `dev.ledgerline.db.jooq` | `db` |
| HTTP contract (`paths`, `components/schemas`, problem codes) | `openapi/ledgerline.yaml` | repo |
| Webhook fixture format `{secret,id,timestamp,body,signature,expectValid}` | `tools/webhook-sink/test/fixtures` | repo |

**Migration ranges.** V1 is the foundation and is never edited; later workstreams add forward-only
migrations in their reserved ranges: ledger engine `V100–V199`, correctness infrastructure
`V200–V299`, payments `V300–V399`, reconciliation `V400–V499`, Phase 2+ `V500+`. Every migration PR
regenerates the jOOQ classes, and only one migration PR merges at a time (decision A8).

**Spec path ownership.** `/v1/ledger/*` and `/v1/fx/*` → ledger engine; `/v1/payment_intents`,
`/v1/refunds`, `/v1/payouts*`, `/v1/balances` → payments; `/v1/webhook*`, `/v1/events`,
`/v1/api_keys`, `/auth/*` → correctness infrastructure; `/v1/reconciliation*` → reconciliation.
Edits are additive within an owned path; shared `components/schemas` changes need orchestrator
approval, and the same PR regenerates `dashboard/src/api/schema.d.ts` (decision A9).

**Config file split.** Each area owns `api/src/main/resources/application-<area>.yaml`, imported by
`spring.config.import`, so no two agents edit the same YAML file (decision A10). `TimeConfig` is the
only place that may read the system clock (ArchUnit-enforced, A4).

**Route registration.** `dashboard/src/pages/<page>/route.ts` exports `meta` (path, label, order,
`nav`) and its TanStack Router route; `src/router/pages.ts` collects them with `import.meta.glob`.
The navigation and the router are derived from that collection, so a new page is one directory
(decision A10 and PRD section 10).

**Other conventions later epics inherit.** `ll.integration-test` and `ll.property-test` source sets
and tasks; `PostgresIT` as the integration base with the roles script; percentage-free money with
`long` minor units and the exponent table; the id prefixes (`acct_`, `je_`, `hl_`, `fxq_`, `pi_`,
`re_`, `po_`, `whe_`, `whd_`, `evt_`, `rr_`, `brk_`, `key_`, `usr_`, `mch_`) as they appear in the
contract; the four CI jobs and their runner labels.

## Deviations from the plan

- **`@tanstack/react-table` is pinned to the 8.21.3 line, not 9.x.** The 9.x major changes the API
  surface and ships migration material; the 8.x API is what the stack's "TanStack Table" entry
  means today. Revisit when 9.x stabilises.
- **`@tanstack/react-router` is pinned to 1.170.44, one patch behind the build-time latest.** pnpm
  12's default minimum-release-age policy rejects packages younger than 24 h; the newer patch would
  have required pinning exclusions in `pnpm-workspace.yaml`, which locked decision K8 keeps minimal.
- **The contract documents `unknown_account` and the `brk_` prefix** beyond the PRD's lists: the
  first is a `RejectionCode` from the frozen port that needed an HTTP code, the second names
  reconciliation breaks that the PRD mentions as objects without assigning a prefix.
- **Problem `type` values use the reserved `.test` TLD** (`https://ledgerline.test/problems/<code>`):
  they are documentation URIs in a simulation, and nothing has to resolve.
- **`.gitleaks.toml` is a new root config file.** The scanner's own allow mechanism cannot live in
  generated artifacts that CI requires to be byte-identical, so the two generated files are
  allowlisted by path (see the decisions above).
- **`ll.property-test` creates both tiers even though no property test exists yet**: the tasks and
  their `-Pledgerline.prop.*` plumbing are foundation work, the suites are Epic 06.
- **The dashboard's Simulator navigation entry is always visible** for now; hiding it outside demo
  mode belongs with the simulator console itself, and the API answers `404` there anyway.

## Known limitations and deferred items

- **`not_implemented` is not yet in the contract's `ProblemCode` enum.** The 501 stubs use the code
  (the `Problem` schema requires one), and the code strings belong to `components/schemas`, which an
  additive change needs orchestrator approval to widen. Additive follow-up: add it to the enum in
  the same PR that first needs it, or let it disappear when the stubs become real endpoints.
- **No Spring Security and no springdoc wiring yet.** The starters are in the catalog, but the
  security configuration belongs to the correctness-infrastructure skeleton and the published docs
  to the epic that serves `/docs` and `/openapi.yaml`; the design-first spec and catalog entries are
  already in place.
- **Placeholder pages.** Balances, ledger explorer, payouts, webhooks, API keys, reconciliation, the
  payment timeline and the simulator console render their titles and the operations they will call;
  the implementations are Epic 07 and later. Deferred, not broken.
- **No property, race, contract or load suites yet.** The tasks and source sets exist
  (`:ledger-core:propertyTest`, `:api:integrationTest`), the suites are Epic 06, together with
  `nightly.yml`, `load.yml`, Schemathesis and the `e2e` job.
- **Dockerfiles for `api` and `processor-sim`** are not written yet (Epic 08), so `compose.yaml`
  ships only Postgres with commented placeholders for the other services.
- **No CI job runs `gitleaks` yet.** The ship checklist runs it over the full history; the
  allowlist here is what keeps that run at zero findings.
- **The dashboard talks to MSW only.** The typed client and the dev proxy are wired, but no live
  endpoint exists until the Phase 1 controllers land.
- **`loadtest` is an empty scaffold** (Gatling arrives with Epic 06; the Gradle/Java 25 combination
  is still the documented risk K7).
- **Hosted configuration, `render.yaml` and the README GIF** are ship-time work; the README here is
  the minimal version and is replaced then.
