# Epic 07 — Merchant dashboard

## Goal

Epic 07 builds the merchant-facing React application that turns the API into answers: where a
payment is, what it did, what the books say, and which money is available. It is a pure client of
the committed OpenAPI contract — every request and response type is produced from
`openapi/ledgerline.yaml`, not hand-written — so a contract change the app cannot handle fails the
generated-types drift check before it reaches a browser. The dashboard is also where the
simulation boundary is visible to a user: the footer always reads "Simulation only. No real card
data. Not PCI scope."

The epic has three layers of evidence. Component tests run every page against MSW handlers built
from the contract's examples. Accessibility tests run axe-core over every page, an open create-key
dialog and the payout drawer, and exercise the focus trap. Playwright runs the real flows against
the compose stack — login, a
confirmed payment and its timeline, balances as of a past instant, the ledger explorer's all-zero
trial balance, a webhook endpoint's delivery and resend, and an API key's reveal-once dialog — with
the same session cookie and CSRF header a merchant's browser uses.

## How it works

**Pages (FR-1.29).** `dashboard/src/pages/` holds one component directory per page. The payments
list filters by status, currency and created range, searches by id or description, and pages with
the response's opaque cursor. The payment detail renders one chronological timeline of state
transitions, processor calls with latency and outcome, ledger entries with postings, webhook
deliveries with attempts, refunds and disputes. Balances shows pending, posted and available per
currency with an "as of" picker. The ledger explorer combines the accounts table, per-account
balances, journal entries with expandable postings, the trial balance's visible all-zero indicator,
and the reverse-entry dialog that requires a reason. Payouts lists payouts with filters, a detail
drawer and the `GET`/`PUT /v1/payout_schedule` editor. Webhooks creates endpoints (the `whsec_`
secret is shown once), lists the delivery log with every attempt's status code, latency and
response excerpt, and resends a delivery. API keys creates, rolls and revokes keys, revealing a new
secret exactly once. Reconciliation lists runs with break counts by type, filters and pages the
breaks, links them to ledger entries and downloads the CSV. Money requests lists, creates and cancels
requests to a payer, and offers the `pacs.008` document of an accepted one. The risk backtest runs
edited rules on past payments and shows what would change, with precision and recall. Reports shows a
daily summary per currency as totals, a chart and a table, with a badge for the delay of the read
models when they are on. The payment detail also shows the risk check with every rule's inputs and
limits, and approves or rejects a payment in review. Webhooks also rotates an endpoint's secret.

The simulator console is reachable only when the session says the API is in demo mode; it creates a
test payment with any documented test token, advances the simulated clock, writes a settlement file,
runs reconciliation, edits the processor fault injection, answers money requests as the payer and
starts a fresh demo merchant epoch without deleting or editing the older epochs in the append-only
journal. `LoginScreen` is the auth shell rather than a routed page: a 401 from `GET /auth/me`
renders it instead of the navigation, and the home route redirects to the payments list. On a cold
hosted demo the shell shows a non-blocking "Waking up the server (free tier)…" status after three
seconds of an unanswered `/actuator/health` probe; a warm stack answers in milliseconds, so the
banner stays invisible.

**Routing through per-page route modules.** A page never edits a shared route table. Each
`pages/<page>/route.ts` exports `meta` (path, label, order, `nav`, `demoOnly`) and `route` (a
TanStack Router route parented on `rootRoute`). `router/pages.ts` collects them with
`import.meta.glob("../pages/*/route.ts", { eager: true })`, sorts by `meta.order`, and fails fast on
a duplicate path in development; `router/index.tsx` builds the tree with
`rootRoute.addChildren(pages.map(page => page.route))`; `router/root.tsx` wraps every route in
`AppLayout`, which renders the navigation from the same `meta` and hides a `demoOnly` entry when
`demo_mode` is false. Adding a page is therefore one directory and no edits elsewhere.

**Generated types and mocks.** `dashboard/src/api/schema.d.ts` is produced from the contract by
`pnpm openapi:types` (openapi-typescript 7.13) and committed; the `openapi` CI job regenerates it
and fails on drift. `pnpm -C dashboard mocks:generate` produces three more committed artefacts from
the same file: the MSW handlers for every operation's primary success example
(`src/mocks/handlers.generated.ts`), the string-enum value lists used by selects and filters
(`src/api/enums.generated.ts`), and the currency exponent table from the spec's
`x-currency-exponents` (`src/api/currency-exponents.generated.ts`). The typed client is a single
`openapi-fetch` instance (`src/api/client.ts`) — no hand-written request or response types — and it
attaches `Ledgerline-Version: 2027-02-01`, an `ik_<uuid>` `Idempotency-Key` on mutating methods, and
`X-CSRF-Token` once the session has one. Hand-written handlers in `src/mocks/handlers.ts` add the
state a static example cannot express: pagination cursors, create/roll/revoke, webhook endpoints
and deliveries, the simulator actions and reconciliation. Vitest always runs against the MSW node
server; the browser worker is opt-in (`VITE_MOCKS=true pnpm dev`), so development talks to the real
API through the Vite proxy by default.

**Session and CSRF.** `GET /auth/me` is the session query; a 401 is the signed-out state rather
than an error, and `POST /auth/logout` clears the cookie before the query is invalidated. The
`Session` schema declares `csrf_token` and `demo_mode`: the login response and
`/auth/me` both carry the materialized CSRF token, the client stores it, and every
session-authenticated POST, PUT, PATCH or DELETE sends it as `X-CSRF-Token`, which is
what makes the dashboard's mutations work without a bearer key. `demo_mode` gates the simulator
console and its navigation entry, so the same build behaves correctly against a demo API and a
plain one without a build-time flag. Requests are same-origin with `credentials: "include"`, so the
`ll_session` cookie is first-party in every deployment.

**Amount formatting and time.** Amounts arrive as integer minor units and are rendered by
`formatMinorUnits`, which reads the exponent from the contract's `x-currency-exponents` table and
passes it to `Intl.NumberFormat`'s `minimumFractionDigits`/`maximumFractionDigits`: JPY (exponent 0)
renders `¥88,000`, CAD, USD and EUR render two decimals. Postings are storage-signed (debit
positive), and `presentByNormalSide` mirrors the API's single `NormalSide.present` call so a
credit-normal account shows the same economic movement as a positive figure. `Timestamp` renders
the viewer's local time and puts the UTC instant in the `title` attribute, as FR-1.29 asks. Money is
never parsed into a floating-point value for arithmetic; only presentation divides by the exponent.

**Pages on demand.** Each page is a file of its own, loaded when it is opened or when its link gets the
pointer or the focus (`src/router/lazyPage.ts`). Meanwhile the shell shows "Loading page…". If the file does
not arrive, for example because a newer version replaced it, an alert offers a reload and the navigation
stays usable.

**Live detail pages.** The payment page reads the payment and its timeline every 2 seconds while the
processor's answer is outstanding, and looks for a decision every 15 seconds while the payment is held for
review. The money request page asks every 5 seconds until the payer has answered. Both stop at a settled
state, and the timeline is read once more after each change. A webhook that is created after that last read
appears with the next reload.

**Accessibility and UX.** The first nine pages are exercised by `src/test/a11y.test.tsx` with
axe-core; the newer pages run axe in their own tests. In the shared suite the login screen, all nine
signed-in pages, an open create-key dialog and the payout drawer must report zero violations. The
same suite proves the `Dialog` primitive traps focus, wraps at both ends, closes on Escape and
restores focus to its trigger, and that the skip link focuses `#main`. Every form control has a
label, tables have captions or accessible names, status messages use `role="status"` and errors
`role="alert"`, and pages are navigable by keyboard. Tailwind's `dark:` variants follow
`prefers-color-scheme`, and the palette's contrast pairings are reviewed against WCAG AA; jsdom has
no layout engine, so axe reports contrast as incomplete rather than passing it.

**Live wiring.** In development `vite.config.ts` proxies `/v1`, `/auth`, `/docs` and
`/openapi.yaml` to `LEDGERLINE_API_URL` (default `http://localhost:8080`), so the SPA and the API
share an origin even when a compose stack uses non-default ports. The production build uses
same-origin relative URLs and is copied into the API jar as static resources, so
compose and the hosted demo serve the same bundle from the API's own origin. Every list page reads
the response's `next_cursor` rather than inventing an offset, every mutation uses the typed client
with its idempotency key, and every failure renders the problem document's `detail` through
`problemDetail`, so a `409`, `422` or `503` reaches the user as the API phrased it.

**Playwright coverage.** `dashboard/e2e/` holds 25 Playwright tests in 12 files and
`playwright.config.ts`; `pnpm -C dashboard test:e2e` runs them against `LEDGERLINE_E2E_BASE_URL`.
The tests cover sign-in and the compliance footer, a wrong-password problem detail, the signed-in
sections being reachable, session survival across a reload, the payments list and a confirmed
payment's timeline (the payment is created through the real API with the browser's session cookie
and CSRF token), balances with the as-of picker, the ledger explorer's account cursor and all-zero
trial balance, a webhook endpoint's delivery, resend and secret rotation, approving and rejecting a
held payment, money requests, reports, the risk backtest, and API key create/roll/revoke with the
reveal-once secret proven absent from the DOM afterwards. The stack is external: `globalSetup`
provisions a fixed demo merchant by piping a SQL fixture into the compose Postgres until the demo
seed replaces it. CI's `e2e` job starts its own compose project with per-run host ports, runs the
suite, and always tears the stack down; on a pull request it runs only when `docker/`,
`compose.yaml`, `dashboard/e2e/` or `.github/` changed, or when the PR carries the `run-e2e` label,
and on a push to `main` it always runs. The CI stack is the local demo stack, with demo mode on,
because the seed and the smoke check use the simulator controls; `compose.yaml` raises the demo rate
limit so the suite's mutations are not throttled.

## Key decisions and reasoning

- **One route module per page.** The glob import removes the shared route table that every page
  workstream would otherwise serialize on, and the duplicate-path check catches the one mistake the
  pattern makes possible.
- **Generated types are a CI gate, not a convention.** The dashboard cannot compile a request the
  contract does not declare, and regenerating the types is part of the same PR that changes the
  spec.
- **Mocks are data, not a second implementation.** Handlers are produced from the contract's
  examples and extended only where a flow needs state; the component tests therefore exercise the
  same shapes the API validator enforces.
- **MSW is opt-in in development.** The dev server proxies a real API by default; the browser
  worker stays available for design work without a stack (`VITE_MOCKS=true pnpm dev`), which keeps
  "works against the compose stack" an honest claim in development as well as in production.
- **Demo mode comes from the session.** A build-time flag cannot be right for both the
  compose demo and a plain API from one artefact; the declared `demo_mode` field can.
- **Idempotency keys are `ik_<uuid>`.** A bare UUID can start with a digit and is not an
  RFC 8941 token, so roughly five in eight would be rejected; the prefix makes every generated key
  valid and recognizable.
- **The e2e suite provisions its merchant with SQL until the seed lands.** The fixture inserts what
  `MerchantProvisioner` and `ChartOfAccounts` would insert, with fixed ids and `ON CONFLICT DO
  NOTHING`, so repeated runs are no-ops; the demo seed replaces it without changing the specs.
- **The webhook resend spec delivers to a probe receiver.** The compose `webhook-sink` verifies
  signatures against one secret at a time, while the API mints a new endpoint secret per
  registration. The smoke check hands the sink its secret through `PUT /config/secret`; this suite
  uses its own receiver instead, so it doesn't change the secret the demo endpoint relies on. The
  probe receiver answers 204 on an ephemeral host port, so the delivery succeeds and the resend
  path is exercised (the API refuses to retry a delivery that is still pending). Signature
  verification itself is covered by `WebhookSignatureTest` and the sink's own suite.
- **One Playwright worker.** The specs share one merchant and one database; ordering within a file is
  explicit and cross-file state is not relied on.
- **Dialogs are a single primitive.** Focus trapping, Escape handling and focus restoration live
  in `Dialog`, so every page gets the accessibility behaviour the axe suite asserts.

## Verification

- `pnpm -r lint && pnpm -r typecheck && pnpm -r test && pnpm -r build` — dashboard 240 component
  tests in 22 files, webhook-sink 29 tests in 2 files.
- `pnpm -C dashboard test:e2e` against `docker compose up -d --build --wait` on a fresh volume:
  25 Playwright tests pass.
- `pnpm openapi:lint` reports zero errors; `pnpm openapi:types && git diff --exit-code
  dashboard/src/api/schema.d.ts` reports no drift.
- CI runs the same commands in the `dashboard` and `openapi` jobs; the `e2e` job runs the compose
  stack and the Playwright suite.

## Known limitations and deferred items

- The e2e fixture merchant is temporary; the seed service (#128) replaces it with the deterministic
  demo merchant.
- The compose `webhook-sink` cannot verify the API's per-endpoint secret until the local secret
  registration (#125) exists; the e2e webhook spec therefore uses the probe receiver described
  above.
- jsdom has no layout engine, so axe cannot check colour contrast in the component suite; the
  palette is reviewed against WCAG AA manually.
- The dashboard is merchant-facing only. Customer checkout pages and any real card data are out of
  scope; the simulation boundary is stated in the footer and the contract.
