# Epic 08 — Demo and ship

## Goal

Epic 08 turns the API into something a person can run in one command and understand in a minute.
It is the delivery epic: the compose stack that runs PostgreSQL, the API with the dashboard bundled,
the simulator, the reference webhook sink and a one-shot seed; the deterministic demo data that
makes every screen tell the same story; the smoke check that proves the story end to end; the
end-to-end job that runs the same stack in CI; the demo hygiene (rate limit, resettable merchant
epochs, wake-up banner, an embedded sink for the single-service host); the demo clock that makes a
month of history possible without backdating rows; the free-tier hosting blueprint; the committed
README media; and secret scanning. Everything here is demo and release machinery: no business rule
lives in this epic, and every piece of demo data enters through the same public API a merchant would
use.

| Area | Where | What proves it |
|---|---|---|
| Compose stack | `compose.yaml`, `docker/` | `docker compose up -d --build --wait` leaves the four long-running services healthy and the seed complete |
| Deterministic seed | `api/.../seed/**`, `scripts/seed/run.sh` | `SEED OK: 500 payment intents over 30 days, 1000 load accounts, 30 reconciliation runs` |
| Smoke check | `scripts/smoke.sh`, `scripts/smoke/smoke.mjs` | the exact PRD §12 lines, clean and with injected breaks |
| End-to-end job | `.github/workflows/ci.yml` (`e2e`), `dashboard/e2e/**` | Playwright against the seeded compose stack |
| Demo hygiene | `api/.../web/demo/**`, `dashboard/src/components/SlowServerBanner.tsx` | rate-limit, epoch-reset, embedded-sink ITs and the banner test |
| Demo clock | `api/.../sim/**`, `processor-sim/.../SimClock` | clock and restart ITs, compose evidence |
| Hosting | `render.yaml`, `docker/Dockerfile.api` | the 512 MB run and the health check |
| README media | `scripts/readme/**`, `assets/readme/**` | the committed GIFs and their sizes |
| Secret scanning | `.github/workflows/ci.yml` (`secrets`), `.gitleaks.toml` | a per-PR gitleaks run plus the full-history DoD scan |

## How it works

**The compose stack.** `compose.yaml` is the one-command demo (FR-1.31): `postgres:17.11-alpine`,
the `processor-sim` image, the `api` image with the built dashboard copied into the jar, the
`webhook-sink` reference consumer, and a one-shot `seed` service. Every pulled image and every
Dockerfile base image is pinned by tag and index digest (decision S10); every service has a health
check; memory and CPU limits keep the stack small enough to run beside a build on a laptop.
The API serves the SPA at `/`, so the session cookie is first-party and no CORS or second web server
exists (decision K6). Host ports come from `LEDGERLINE_*_PORT`, so several stacks can run at once;
CI always picks its own compose project.
The seed service is the only service with `restart: "no"` and a health check on the `seed.done`
marker, which is what makes `--wait` wait for the data rather than the process.

**The seed (FR-1.31, issue #126).** `SeedMain` runs the same API image in a `SERVER_PORT=0` context
with every background worker disabled. It provisions the demo merchant and its first key through
the same `MerchantProvisioner` and `ApiKeyService` a merchant uses, then drives only the public
HTTP API: the demo clock through `/sim-control/*`, payment intents, confirms with the
documented test tokens, refunds, a webhook endpoint, reconciliation runs and payouts. The plan
(`SeedPlan`) is deterministic from `LEDGERLINE_SEED`: 500 intents over 30 UTC business days, drawn
in a fixed order, with a realistic mix of generic and insufficient-funds declines, timeouts,
partial and full refunds, three currencies (about 70 % CAD, 20 % USD, 10 % EUR) and amounts between
5.00 and 500.00 in minor units. The opening capital is a legal `OPENING` entry — Dr `demo_capital` /
Cr `merchant_balance` — of 1,000,000 minor units per currency, and each day's payout pays
`available − 1,000,000` so the working balance survives the demo. The seed advances to the next UTC
midnight plus 06:00, moves a few simulated minutes through each day, reconciles the day, pays
out, and after 30 days asserts `GET /v1/ledger/integrity` and a zero trial balance before printing
`SEED DEMO API KEY: sk_test_…` and `SEED OK`. A second run detects the demo merchant and prints
`SEED SKIP`; a partially seeded database asks for `docker compose down -v` instead of pretending to
be complete.

**The corrupted day and the disputes.** Day 1 has exactly one approved charge and is reconciled
with the simulator's phantom record, a duplicate rate of 1.0 and a 250-minor skew, which produces
exactly one `MISSING_IN_LEDGER`, one `DUPLICATE` and one `AMOUNT_MISMATCH` (decision K39). The two
disputes are forced onto the last day, after that day's charges: `DisputeSeed` searches the
processor seed space for a value that makes the first dispute win and the second lose, so every
seeded demo shows both outcomes. Disputes are on the last day because a dispute debits
`merchant_balance` and credits `processor_receivable`, and processing more captures after it would
exercise the funds-guard edge that K37 addresses. The load merchant is separate —
"Ledgerline Load Test" owns the 1,000 CAD accounts with a large overdraft, and the seed writes
their ids and the bearer key to `loadtest/build/seed/` for Gatling — so the demo merchant's ledger
explorer stays a readable chart of accounts.

**The smoke check (FR-1.31, issue #127).** `scripts/smoke.sh` provisions its own throwaway merchant
through `docker compose run seed` in `provision` mode, so it is repeatable on a seeded database and
never touches the demo merchant. It signs in for the session and CSRF token, advances the clock to
a fresh UTC day, funds the merchant with an `OPENING` entry, registers a webhook endpoint and hands
its one-time `whsec_` to the sink. Then it creates an intent, replays the same key and asserts the
stored response is byte-identical with `Idempotent-Replayed: true`, reuses the key with a different
body for `422 idempotency_key_reused`, confirms `pm_test_visa` for a `10,000` CAD payment with a
`320` fee, waits for the sink's verified `payment_intent.succeeded` delivery, refunds `2,500` for
`partially_refunded`, reconciles two records with zero breaks, pays out, and asserts the trial
balance is zero for CAD, USD and EUR across POSTED, PENDING and ENCUMBERED. `--inject-breaks`
adds a second fresh day with one charge, turns on phantom + duplicate + skew, and asserts
`breaks=3 MISSING_IN_LEDGER=1 DUPLICATE=1 AMOUNT_MISMATCH=1`. Every line it prints is part of the
definition of done and the script fails on any other answer. `./scripts/smoke.sh --<mode>` runs the
clean lifecycle and then `scripts/smoke/modes/<mode>.mjs`, whose `run(ctx)` gets a second fresh
merchant, a signed-in session and the shared helpers from `scripts/smoke/lib/stack.mjs`; an unknown
mode is refused before the stack is contacted, with a list of the modes that exist.

**The end-to-end job (issue #102).** `e2e` in `ci.yml` runs the same path in CI, on a GitHub-hosted
`ubuntu-latest` runner. On a pull request it starts the stack only when the PR has the `run-e2e`
label or touched `docker/`, `compose.yaml`, `dashboard/e2e/` or `.github/`; otherwise every heavy
step is skipped and the job concludes successfully. On a push to `main` it always runs. When it
runs, it copies `.env.example` to `.env` (the exact fresh-clone path), picks a per-run project name
`ll-${GITHUB_RUN_ID}-${JOB}` and host ports derived from the run id, brings the stack up with
`--wait`, runs `./scripts/smoke.sh` and
`./scripts/smoke.sh --inject-breaks`, installs Chromium and runs `pnpm -C dashboard test:e2e`, and
always tears the stack down with `down -v`. The Playwright suite has one worker because the specs
share one merchant and one database; it covers login and the compliance footer, a wrong-password
problem document, every signed-in section, session survival across a reload, the payments list and
a payment's PENDING capture, POSTED settlement and delivered webhook, balances with the as-of
picker, the ledger explorer's zero trial balance, the seeded reconciliation run's three breaks,
webhook delivery and resend, and API key create/roll/revoke with the reveal-once secret absent
afterwards.

**Demo hygiene (issues #133/#134).** `LEDGERLINE_DEMO_MODE=true` enables the demo-only surface and
nothing else. A per-IP budget of 10 mutating requests per minute covers `/v1/**` and
`/sim-control/**` and answers `429 rate_limited` with `Retry-After`; loopback is exempt by default
so the compose demo, smoke script and Playwright never throttle themselves, while the hosted demo
trusts Render's `X-Forwarded-For` and counts real visitors. The reset action
(`POST /sim-control/demo/reset`) cannot delete or update ledger rows because the journal is
append-only for every role, so it creates a new merchant epoch with its own chart of accounts and
four deterministic seed payments (three approved, one declined), retires the previous demo login to
`demo+retired-…@ledgerline.test` and points the canonical address at the new user; the current
session is switched to the new epoch so the operator stays signed in. Older epochs remain in the
database as auditable history. The embedded sink at `/demo/webhook-sink` accepts deliveries without
a session (a sender has none), verifies them against the sending endpoint's stored `whsec_` secret
with constant-time comparison and the five-minute tolerance on the demo clock, and lists the last
50 newest-first for the session at `/demo/webhook-sink/received` with `verified` next to
`signature_present`. A hand-made POST that names no delivery to this sink is recorded
`verified=false` rather than rejected, so the sender still gets its `204` and an operator can tell
the two apart; it is the single-service hosted demo's receiver, while compose keeps using the Node
reference sink. `SlowServerBanner` probes `/actuator/health` and, after three seconds of no
answer, shows "Waking up the server (free tier)…" without gating the page; it disappears as soon
as the probe settles.

**The demo clock (decision K45, issue #155).** Business time is an injected `Clock`, so the demo's
month of history is produced by moving a `SimClock`, never by writing backdated rows. In demo mode
the API persists the clock's offset and the simulated instant it produced in the single-row
`demo_clock` table (`V301__demo_clock.sql`); a `SmartInitializingSingleton` restores the clock after
every singleton exists but before any scheduled worker starts, rebuilds it as wall time + offset
and keeps the stored instant as a floor, so a restart never moves the clock backwards and a recovery
row written on the advanced clock stays due. In HTTP mode the API reads `GET /sim/v1/clock` and
brings `processor-sim` forward to the restored instant only when the simulator is behind (in
one-year chunks, never backwards). `GET /sim-control/clock` reports the current simulated instant
to a dashboard session or a bearer key, in demo mode only and `404` otherwise. An advance also
pushes the instant to the webhook sink's `PUT /config/clock` when
`LEDGERLINE_DEMO_WEBHOOK_SINK_URL` is configured, so deliveries signed on the simulated clock stay
inside the reference verifier's five-minute tolerance; a sink that is down is a single WARN and
never fails the advance. The dashboard's default dates follow the same clock (decision K49): the
balances as-of picker, the payments list's end-of-day upper bound and the Simulator console's
settlement date all come from the API's answer, never from the browser's wall clock. The seed and
the smoke check keep working unchanged.

**Hosting (issues #134/#158).** `render.yaml` is a Render Blueprint for one free web service built
from `docker/Dockerfile.api`: the API, the dashboard, the embedded simulator and the embedded sink
in one process, with `LEDGERLINE_DEMO_MODE=true`, `LEDGERLINE_DEMO_AUTO_SEED=true` for the first
epoch, `LEDGERLINE_DEMO_TRUST_FORWARDED_FOR=true` and `LEDGERLINE_SECURE_COOKIES=true`. The database
is Neon Free PostgreSQL 17; `render.yaml` documents the project, the `ledgerline_owner` /
`ledgerline_app` roles, the database owned by the owner role, why Flyway uses the direct (unpooled)
endpoint, and the single-role fallback if Neon blocks the split (the append-only triggers still
apply, so only the least-privilege grant split is lost). All secrets are `sync: false`: the Neon
host and passwords, `LEDGERLINE_API_KEY_PEPPER`, `LEDGERLINE_SECRETS_KEY` and the demo password.
`docker/Dockerfile.api`'s runtime stage carries the free-tier JVM flags — `-XX:MaxRAMPercentage=70
-XX:+UseSerialGC -Xss512k` — and the service's health check is `/actuator/health`. The first epoch
and every reset epoch register one enabled webhook endpoint in the same transaction as the merchant
rotation, pointing at `${LEDGERLINE_PUBLIC_BASE_URL}/demo/webhook-sink` and subscribed to all twelve
contract event types; registration goes through `WebhookEndpointService.create`, which mints the
`whsec_` secret, encrypts it at rest and discards the one-time return value. When
`LEDGERLINE_PUBLIC_BASE_URL` is unset (compose, tests), the origin falls back to
`http://localhost:<server port>`, which is the same process. The hosted demo therefore shows
verified deliveries with no manual registration.

**README media (decision K51, issue #160).** `scripts/readme/record-demo.sh` and
`record-demo.mjs` drive a headed Playwright recording at 1280×800 against a fresh seeded stack —
a Simulator-console payment, the timeline from `requires_payment_method` to `processing` to
`succeeded` with the PENDING capture, the reference sink accepting the signed delivery (`204`), a
clock advance, settlement and reconciliation for the payment's business day (matched), the POSTED
postings, the scheduled payout paid and the trial balance's "All layers balance" — then normalise
the WebM with `ffmpeg` and encode `assets/readme/ledgerline-demo.gif` with `gifski` (960 px, 12 fps;
33.75 s and 1,927,888 bytes, under the 8 MB cap). `scripts/readme/record-proof.sh` and
`proof-session.sh` record the real `./gradlew :ledger-core:propertyTestNightly
-Pledgerline.prop.ops=1000000` line (`PROPERTY RUN: 1006837 operations … violations=0`) and a
passing `./gradlew :api:integrationTest --tests '*TransferRaceIT'` with `asciinema`, rendered by
`agg` to `assets/readme/ledgerline-proof.gif` (26.7 s, 863,957 bytes, under the 4 MB cap). The
recordings never show a password or API key: the demo recorder logs in through the real
`POST /auth/login` request client instead of typing the demo credential, and the proof session runs
with a temporary `HOME` and a temporary Gradle home linked to the real cache, so no personal path
appears. Both wrappers check for their tools (`node`, `ffmpeg`, `ffprobe`, `gifski`;
`asciinema`, `agg`) and fail with a clear message; they install nothing and trim only console
decoration, never the build output that proves the line.

**Secret scanning (issue #164).** The `secrets` job downloads the `gitleaks` 8.30.1 release binary,
checks it against its published SHA-256 and runs it over the commits a pull request or a push to
`main` adds, with `--redact`, a ten-minute timeout and no path filter. It is one of the jobs the
`required` check depends on, so a new commit cannot merge with a credential in it.
`.gitleaks.toml` allowlists exactly two paths — the generated `dashboard/src/api/schema.d.ts` and
`dashboard/src/mocks/handlers.generated.ts` — because they are byte-identical outputs of the
contract and therefore cannot carry inline `gitleaks:allow` markers; every other path is scanned.
The definition-of-done command `gitleaks detect --source . --log-opts="--all"` covers the whole
history and is what the orchestrator records before the release.

**The ship steps that remain human-gated.** Nothing in this epic makes the repository public or
spends money. At ship the human: approves making the repository public (decision P1); creates the
Render and Neon accounts and fills the `sync: false` values; writes the human-authored "Design
decisions" prose in the README and the "Design notes" prose in `docs/architecture.md` (committed
verbatim in a dedicated PR); and approves the release. The orchestrator then fills the README's
load row from the idle-machine `summary.json`, updates the required checks only after each new job
has reported (decision H1), and tags `v1.0.0` with the measured numbers, the seeds and the Gatling
report as release assets.

## Key decisions and reasoning

- **The seed calls the public API, not the tables.** Writing demo rows directly would let the seed
  insert ledger state no endpoint could produce, so the one artefact that shows the product working
  could hide a broken endpoint. The merchant row and its API key are the only direct writes, and
  they use the same `MerchantProvisioner` every tenant does.
- **Determinism comes from a pinned plan and the simulator seed, not from fixed ids.** Ids are
  time-ordered (K5), so the same seed cannot reproduce the same ids; it reproduces the same amounts,
  currencies, outcomes and break shape, which is what the demo and the smoke assertions need.
- **The corrupted day is day 1 with exactly one record.** With one record, a phantom, a duplicate
  rate of one and one skew produce exactly one break of each kind, and no later day's payout records
  can multiply the verdict. A later day would also contain the previous day's payouts, so the
  duplicate count would depend on how many records the day already has.
- **The disputes are forced to the last day.** A dispute debits the merchant and credits the
  receivable; processing another capture afterwards would hit the funds guard on the receivable
  without K37's guard, so the seed puts the two disputes after the last day's normal charges and
  resolves them by advancing the clock.
- **One seed service with a health-check marker.** `--wait` must mean "the demo data is ready", not
  "the seed process started"; the `seed.done` file is that signal, and the service stays alive for
  one health-check interval after writing it. The service is idempotent because compose is the
  developer's everyday command.
- **The load merchant is separate.** The Gatling transfers would fill the demo merchant's ledger
  explorer with thousands of two-posting entries and make the as-of picker slow; a second merchant
  keeps the demo readable and gives the load test a stable key and account file.
- **A reset is a new epoch.** The journal is append-only and `TRUNCATE` is blocked for every role,
  so deleting demo data is not an option. A new merchant with its own chart keeps every old entry
  auditable and makes the reset a provisioning operation instead of a data-deletion one.
- **Demo mode is the local default.** The Wave 3 audit found that `.env.example` turned it off, so
  the seed could not reach `/sim-control` and the fresh-clone definition of done failed. The
  template now says `true`, compose's own fallback is `true`, and the e2e job copies the template so
  CI exercises the same path (K46).
- **The hosted demo is one service.** A free Render web service with an embedded simulator and an
  embedded sink fits the free instance-hours and avoids a second service and cross-service secrets.
  The embedded sink has its own security chain because it accepts unauthenticated POSTs but its read
  side stays session-only.
- **The rate limit is in memory and per instance.** The hosted demo is one service and a restart
  only resets the minute window; a shared counter would need Redis or Postgres and would not change
  the protection at demo volume. Loopback is exempt so the local scripts never throttle themselves.
- **The wake banner does not gate rendering.** The probe is fire-and-forget and disappears on any
  answer, so a slow free-tier start is explained without making a healthy stack wait.
- **The e2e job is path-filtered.** Building and seeding the compose stack is the most
  expensive job; running it on a documentation-only PR would add minutes and no coverage. Every push
  to `main` still runs it. The `run-e2e` label is the manual override.
- **gitleaks scans the PR range, not the history, on every PR.** Every new commit is gated before
  merge; the full-history scan stays the release command, so the per-PR cost does not grow with the
  repository.
- **README media is produced by committed scripts.** A hand-made GIF goes stale the first time the
  dashboard changes; a script that starts the stack, logs in and records the flow can be rerun and
  produces the same story. The clip is a released artefact, not a one-off capture.

## Verification

- `cp .env.example .env && docker compose -p <project> up -d --build --wait` on a fresh volume
  (the checkout's old `loadtest/build/seed/seed.done` removed first; a fresh clone has none): the
  four long-running services healthy and the seed complete. Seed output:
  `SEED OK: 500 payment intents over 30 days, 1000 load accounts, 30 reconciliation runs`.
- `./scripts/smoke.sh` → `SMOKE OK` (matched=2, breaks=0).
- `./scripts/smoke.sh --inject-breaks` → `SMOKE OK` (breaks=3, one of each type).
- `pnpm -C dashboard test:e2e` against the seeded stack → 14 passed.
- `gitleaks detect --source . --log-opts="--all"` → 296 commits scanned, `no leaks found` (at the
  time of this document).
- 512 MB hosting run after the demo epoch and embedded-sink flow: the API stayed `UP` at
  `385.4MiB / 512MiB` (`docker stats --no-stream`) after the auto-seed, a manual confirmed payment
  and a demo reset; the same run showed four verified auto-seeded deliveries, nine verified
  deliveries after the reset and a clean trial balance (issue #158).
- Demo-clock restart evidence: after the seed moved the clock about 30 days ahead, a confirm under
  `timeout_rate=1` left the intent `processing`; `docker compose kill api` and `up -d --wait api`
  restored the clock at or after the pre-restart instant, and the intent reached `succeeded` with
  one processor attempt, one simulator charge and one capture entry, while the sink still accepted
  the signed deliveries (issue #155).
- README media: the committed `assets/readme/ledgerline-demo.gif` is 1,927,888 bytes and 33.75 s
  and `assets/readme/ledgerline-proof.gif` is 863,957 bytes; `record-demo.sh` fails over 8 MB or
  under 30 s, and `record-proof.sh` fails over 4 MB.

## Known limitations and deferred items

- **A partially seeded database is not repaired in place.** Because the journal is append-only,
  the honest recovery is `docker compose down -v` and a fresh seed; the seed detects the condition
  and says so rather than writing a second half.
- **The seed is a demo, not a fixture.** It takes a few minutes and its payment mix is deliberately
  small (500 intents); tests that need precise data use fixtures, not the seed.
- **The demo rate limiter is per instance.** A multi-instance deployment would need a shared counter;
  the hosted demo is one Render service and a restart only resets the window.
- **The embedded sink is in memory and bounded.** Fifty deliveries, bodies truncated at 4,096
  characters, and a restart empties it; the API's `webhook_deliveries` table remains the log of
  record. The embedded sink is demo tooling, deliberately outside the `/v1` contract.
- **The hosted demo's free tier is ephemeral and cold-starts.** Render spins the service down after
  15 minutes of inactivity and the first request can take about a minute; the Neon database is the
  only persistent state. The wake banner explains the delay but cannot remove it.
- **The seed's webhook endpoint points at the compose sink.** The hosted demo has no such container;
  its auto-seeded epochs register the embedded `/demo/webhook-sink` endpoint instead, which is the
  #158 behaviour.
- **The demo clock is one process's view of time.** The persisted instant is shared through
  PostgreSQL, but a separately restarted simulator is brought forward, never rewound; a
  multi-instance API with different start times would need a single owner for the clock in a later
  phase.
- **The load numbers are not in this document.** They come from an idle-machine run of `load.yml`
  and are recorded in `summary.json` and the README at release; a run while other workstreams are
  building is a pipeline check, not a measurement.
- **`--wait` can return early after `down -v` on a checkout that still has the old seed marker.**
  `seed.done` lives on the bind-mounted `loadtest/build/seed` and the seed clears it only after the
  JVM starts; a fresh clone has no marker, but a developer who reuses a checkout should wait for the
  new `SEED OK` (or remove `loadtest/build/seed/seed.done` before `up`).
- **The hosted demo needs accounts this repository cannot create.** Creating the Render and Neon
  accounts is a manual step.
