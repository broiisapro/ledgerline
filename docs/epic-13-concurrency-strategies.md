# Epic 13 — Concurrency strategies

## Goal

Two transfers that spend from the same account at the same moment must not both see the same money.
The ledger solved this one way, with a version check. This epic adds the two other usual answers,
serializable transactions and row locks, behind one setting, runs the same tests against all three,
and measures what each costs. The measurements are in
[the comparison](benchmarks/concurrency-comparison.md).

## How it works

`ledgerline.ledger.concurrency` (`LEDGERLINE_CONCURRENCY` in Compose) picks the strategy at startup.
An unknown name stops the application.

| Strategy | Reading a balance | When two writers collide |
|---|---|---|
| `optimistic` (default) | no lock; the update applies only while the row still has the `version` that was read | the loser's update matches no row, and it retries |
| `serializable` | no lock; the transaction runs at `SERIALIZABLE` | PostgreSQL cancels one with SQLSTATE `40001`, on a statement or on the commit, and it retries |
| `pessimistic` | `SELECT … FOR UPDATE` on the balance rows, at `READ COMMITTED` | the second waits, then reads the balance that the first one left |

**Retries.** All strategies share one policy: at most 8 attempts, with a random delay that grows from
5 ms to at most 200 ms. When every attempt loses, the client gets `503 concurrency_conflict` with
`Retry-After: 1`, and nothing was written. Because the retry repeats the whole transaction, only the code
that opened the transaction may retry. Inside a caller's transaction the conflict is passed up.

**Serializable has to start early.** PostgreSQL fixes the isolation level at a transaction's first
statement, and it only finds conflicts between transactions that are all serializable. A ledger write
often joins a transaction that a request or a worker opened. The setting therefore changes the
application's shared `TransactionTemplate`, and the ledger refuses to write in a weaker transaction
instead of quietly losing the protection.

**Row locks are taken in account order.** One entry locks its accounts by ascending id, whatever order
its postings have, so two opposite transfers between the same accounts cannot each hold the row that the
other needs.

## Key decisions and reasoning

- **Optimistic stays the default.** It reads without locks, it had the highest median rate when traffic was
  spread over many accounts, and nothing changes for existing installations. For a few very busy accounts,
  `pessimistic` was better: it was the only one that failed no request.
- **One setting for the application, not one per request.** Serializable only protects against other
  serializable transactions, so a mix could lose the protection.
- **Each strategy stands alone.** Only `optimistic` checks the version. The other two leave the check out,
  so the tests and the benchmark see what isolation or the row lock does without help from it.
- **A lost race is one exception.** `40001` and the deadlock code `40P01` become the same
  `ConcurrencyConflictException` as a failed version check, so callers do not need to know the strategy.

## Interfaces for future epics

- Open transactions through `TransactionHelper` or the shared `TransactionTemplate`. A ledger write in a
  transaction opened another way fails under `serializable`.
- A worker that owns its transaction wraps it in `ConcurrencyRetryPolicy.retry`.
- `./gradlew check -Pledgerline.concurrency=<strategy>` runs every test with that strategy.
- `./scripts/bench-concurrency.sh` repeats the comparison.

## Verification

- `ConcurrencyStrategyTest` and `LockingStrategiesIT` cover each strategy: two writers cannot spend the
  same money, giving up after the last attempt, a conflict inside a caller's transaction, the refusal of a
  weaker transaction, the lock order, and the retry after a deadlock.
- The tests notice missing protection. With all three protections removed, 8 of the 12 tests in
  `LockingStrategiesIT` failed. With only the lock order reversed, the lock-order test failed.
- `./gradlew check` passed under each strategy: 1,103 tests, 0 failures. The first run under `serializable` had
  failed and exposed a missing retry in the processor's event consumer, which is fixed.
- The benchmark recomputes every balance from the postings after each run and stops if one is wrong.

## Known limitations

- The lock order holds within one entry. A transaction that posts several entries can still deadlock with
  another. PostgreSQL then cancels one of them, and it is retried.
- `serializable` needs extra round trips, because the driver sets and reads the isolation level for each
  transaction.
- Row locks do not hand over in order of arrival, so the slowest requests under `pessimistic` wait long when
  one account is very busy.
- All measurements come from one laptop that runs the database, the API and the load generator together.
