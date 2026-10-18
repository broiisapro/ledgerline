# Epic 01 — Ledger engine

## Goal

Epic 01 turns the foundation's `LedgerService` port and V1 schema into a working Postgres ledger:
account creation, balanced and append-only journal entries, optimistic concurrency, the three
balances, point-in-time reads, reversals, trial balance, integrity, holds with expiry, and FX
conversion, all exposed over the design-first contract. Its central claim is that the books cannot
be unbalanced and that concurrent writers cannot lose or double an effect; every invariant is
enforced in at least two places and proven by a named test. The in-memory reference model in
`ledger-core` is the differential oracle: one contract suite runs against both implementations.

## How it works

**Write path.** `JooqLedgerService.post` runs in one transaction — the caller's when there is one
(the idempotency filter wraps every mutating request, decision K12), otherwise its own with the
shared `ConcurrencyRetryPolicy`. It validates the entry with `EntryValidator` against
merchant-scoped accounts, reads each touched account's projection lock-free, computes the FR-1.6
available-balance guard (forced entry types overdraw and are flagged), assigns
`effective_at = max(clock.now(), last_effective_at of every touched account)` so each account's
history is monotone, appends the entry and its postings through `LedgerWriter`, and then updates
every touched projection with `UPDATE account_balances … WHERE account_id = ? AND version = ?` in
ascending account-id order. Zero updated rows means another writer won the race: the transaction
rolls back and retries. `createAccount` inserts the account and its version-0 projection row; a
duplicate is detected with `ON CONFLICT (merchant_id, code, currency) DO NOTHING`, because a failed
statement would abort a transaction the idempotency filter owns.

**Journal access.** `LedgerWriter` is the only class that references `journal_entries` and
`postings` (decision A5, ArchUnit-enforced). It appends with `insertInto` only and never issues an
update or a delete; the engine's point-in-time reads live there too, because the executable rule
admits exactly one owner for those tables. Ordinary entries insert plainly; only reversals declare
`ON CONFLICT (reverses_entry_id) DO NOTHING`, which is the backstop for two transactions reversing
the same entry at once. Posting ids are internal and ordered (`je_…:NNN`) so the request order of
postings survives a round trip.

**Reads.** `balances` presents the projection on the account's normal side (`NormalSide.present`,
FR-1.4); `balancesAsOf` and `trialBalance(Optional.of(asOf))` recompute from postings with the
inclusive `effective_at <= as_of` boundary through the `(account_id, effective_at)` index;
`entries` pages newest first with an opaque cursor over `(effective_at, id)`, so pagination is
stable when many entries share an instant; `verifyIntegrity` compares every projection row with the
recomputed sums and the trial balance nets to zero.

**Holds.** The money of a hold is always in the journal: placing one writes an ENCUMBERED entry
between the account and the merchant's `holds_contra`, releasing writes the reversing
`HOLD_RELEASE` entry, and capturing writes one entry that both reverses the encumbrance and moves
the captured amount to the merchant's `processor_receivable`. The `holds` row is only the mutable
state (active/released/captured/expired) plus the links to those entries; its state update runs
`WHERE status = 'active'` in the same transaction as the entry, so concurrent releases cannot
double-post. `HoldExpiryScheduler` releases expired holds on the injected clock with a
`FOR UPDATE SKIP LOCKED` claim.

**FX.** `FxRateProvider` is either the bundled synthetic table (`fixed`, the default) or the Bank
of Canada Valet API (`boc-valet`, fetched at most once per UTC day, cached, falling back to the
synthetic table on any error; never committed). A quote locks the 8-decimal rate for 60 seconds and
stores the HALF_EVEN target amount computed once by `FxMath`; a conversion posts one four-posting
`FX_CONVERSION` entry that balances per currency and consumes the quote with a conditional
`used_at IS NULL` update, which is also the reuse backstop.

**HTTP surface.** Controllers under `api/…/web/ledger/` serve the contract's ledger and FX paths;
every integration test authenticates with `AuthTestSupport` and validates each request and response
with `ContractValidation`, so a response that drifts from the spec fails its own test. Rejections
map to the contract's codes: 422 for the entry rules and the funds guard, 409 for an
already-reversed entry, a used or expired quote and a hold that is not active, 404 for another
merchant's object (never 403), and 503 `concurrency_conflict` with `Retry-After: 1` when the retry
budget is exhausted.

## Key decisions and reasoning

- **One contract suite, two implementations.** `LedgerServiceContractTest` is an interface with
  default `@Test` methods, implemented by `InMemoryLedgerContractTest` (no database) and
  `JooqLedgerServiceContractTest` (`PostgresIT`, a fresh merchant per test). The reference model and
  the engine are compared method by method, which is the differential check the property suites
  build on.
- **Optimistic versioning on the projection (K1).** The hot path is plain inserts plus one
  conditional update per touched account, ascending by account id, so every writer takes locks in
  the same order and the classic lost-update bug is testable by removing one predicate
  (`TransferRaceIT` fails with an overdrawn account when `AND version = ?` is removed).
- **Reads through the writer.** The ArchUnit rule admits exactly one application class as the owner
  of the journal tables; the engine's reads are reads of exactly those rows, so they live in
  `LedgerWriter` instead of a second access path. Mutations stay `insertInto`-only.
- **System accounts are exempt from the funds guard, explicitly.** `available = posted −
  |encumbered|` (FR-1.4) means `holds_contra`'s available is exactly the negative of the merchant's
  encumbrances, and `fx_position` absorbs the other side of every conversion. The hold and FX paths
  therefore check the FR-1.6 guard **explicitly against the account the user cares about** and post
  the entry through the engine's unguarded path (the same path a reversal uses, because the only
  legal way out of a hold must not be rejectable). A stale read cannot leak: the unguarded post's
  versioned projection update turns it into a conflict, and the retry re-runs the check.
- **Capture posts one entry.** The contract's capture request has no destination and its example
  shows the held account paired with `processor_receivable`; one entry carries the ENCUMBERED
  reversal and the POSTED transfer, and both `release_entry_id` and `capture_entry_id` point at it,
  which is the shape the example shows.
- **The duplicate account is an `ON CONFLICT`, not a failed insert.** Inside the idempotency
  filter's transaction a 400 answer still has to commit; letting the unique index raise would abort
  the transaction and turn the 400 into a 500.
- **`Problem.instance` is documented.** Spring MVC fills RFC 9457's `instance` with the request path
  for every problem+json response; without it in the contract the validator fails every error
  response. The addition is additive, and `POST /v1/ledger/entries` and `/transfers` also document
  the 404 their error mapping requires.
- **The expired-hold claim is `SKIP LOCKED` (K4's pattern).** Several instances cooperate, a hold is
  released exactly once, and the next poll retries anything a failed run left behind because nothing
  was committed.
- **`V100` adds `released_at`/`captured_at`.** The contract's Hold carries both and the V1 table
  only had `updated_at`; the migration is forward-only and the committed jOOQ classes were
  regenerated in the same PR (decision K19).

## Interfaces for future epics

| Interface / type | Package | Purpose |
|---|---|---|
| `MerchantLedgers#forMerchant(MerchantId) → LedgerService` | `dev.ledgerline.api.ledger` | The tenant boundary of K10: every account reference is checked against the merchant, and a foreign account is `UNKNOWN_ACCOUNT`, never a 403. |
| `MerchantLedgers#inRetryingTransaction(Supplier)` | `dev.ledgerline.api.ledger` | Runs a caller-owned multi-step transaction (payment + ledger + outbox + stored response) with the shared retry policy. |
| `ConcurrencyRetryPolicy` | `dev.ledgerline.api.ledger` | The one retry policy (full jitter, 5 ms/200 ms/8 attempts) over `ConcurrencyConflictException` and `40001`/`40P01`; the idempotency filter reuses it for the whole request transaction. |
| `ConcurrencyConflictException` | `dev.ledgerline.api.ledger` | What a lost race throws when the caller owns the transaction; the filter maps exhaustion to `503 concurrency_conflict`. |
| `ChartOfAccounts` | `dev.ledgerline.api.ledger` | The `MerchantCreatedListener` that creates the per-currency chart (FR-1.1) in the provisioning transaction. |
| `JooqLedgerService#postWithoutFundsGuard` | `dev.ledgerline.api.ledger` | The unguarded write path for entries that return already-encumbered funds. |
| `LedgerWriter` | `dev.ledgerline.api.ledger` | The only journal access point; `reversedBy` serves `reversed_by_entry_id`. |
| `ProjectionConsistency.assertMatches` | `dev.ledgerline.api.ledger` (integration-test support) | The projection-equals-postings and zero-sum assertion for later suites. |
| Metrics `ledgerline.postings.committed`, `ledgerline.concurrency.retries` | Micrometer | Counted after commit and per retry. |
| Error mapping | `api/…/web/ledger` | `LedgerRejections` and the advice turn every rejection into the contract's problem+json shape. |

## Deviations from the plan

- **`holds_contra` is created as a LIABILITY.** The PRD lists the other chart accounts with types but
  not `holds_contra`; it is the contra side of every encumbrance, so a credit-normal account is the
  consistent choice.
- **Capture's destination is fixed to `processor_receivable`.** The contract's capture request has
  no destination parameter; the spec's example pairs the held account with the receivable.
- **Capturing more than held answers `422 invalid_request`.** The contract has no hold-specific
  problem code; `invalid_request` is a documented code and the amount rule is a request error.
- **`invalid_state_transition` answers a release or capture of a hold that is not active.** The
  contract's 409 examples include that code, and a hold's state is exactly a state machine.
- **A date after the last synthetic-rate row uses the last observation**, so the bundled table never
  needs regenerating for a future demo date; the file covers 2026-01-01 through 2027-03-31.
- **The `BufferedResponse` header-clear bug is avoided, not fixed.** Spring's `DispatcherServlet`
  clears `Content-Type` with `setHeader(name, null)` before resolving any exception, and the
  idempotency buffer stores that as a null list; a handler that returns a `ResponseEntity` then
  trips over it. The ledger handlers return `ProblemDetail` directly and set extra headers on the
  response, which takes the same path every other handler takes. The buffer itself is owned by the
  idempotency workstream and is reported for a follow-up.

## Known limitations and deferred items

- **`balancesAsOf` is computed from postings, with no checkpoint table.** The FR-1.7 budget (100,000
  postings under 150 ms) passes with the `(account_id, effective_at)` index — measured at 12 ms in
  `PointInTimePerformanceIT` — so the documented checkpoint migration was not needed.
- **`fx_position` and `holds_contra` balances can grow without bound in principle** (they are the
  other side of every encumbrance and conversion); nothing caps a merchant's encumbered total
  beyond the available-balance guard on the held account.
- **The Bank of Canada provider never fetches JPY** (the Valet query carries USD and EUR); JPY
  quotes always come from the synthetic table even in `boc-valet` mode.
- **Rate history is the business date of the quote, not the settlement date**; Phase 1 has no
  FX settlement step, so a quote's rate is simply recorded on the entry.
- **The expiry scheduler is in-process.** It is safe with several instances (the claim is
  `SKIP LOCKED`), but it has no external job runner; demo and hosted modes both run the API's own
  scheduler.
- **`POST /v1/ledger/entries` still accepts arbitrary balanced entries**, including ENCUMBERED ones
  between a merchant's account and its `holds_contra`; only the hold endpoints enforce the hold
  lifecycle. Restricting raw encumbrances is deferred until a consumer needs it.
