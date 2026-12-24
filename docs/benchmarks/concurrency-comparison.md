# Optimistic, serializable and pessimistic compared

The ledger can protect a balance from two simultaneous writers in three ways
([how they work](../epic-13-concurrency-strategies.md)). This page measures what each one costs.

**In short:** with traffic spread over many accounts, `optimistic` and `pessimistic` are close and
`serializable` is slowest. When every transfer uses the same two accounts, only `pessimistic` completes all
of them, and it completes the most, but its slowest requests take longest. `optimistic` stays the default.

## Results

Medians of three rounds, measured on 24 December 2026.

| Strategy | Even traffic, 1,000 accounts | Hot traffic, 2 accounts |
|---|---|---|
| `optimistic` | 1,327/s, p99 154 ms, 0.00 % failed | 457/s, p99 277 ms, 3.68 % failed |
| `serializable` | 858/s, p99 291 ms, 0.24 % failed | 288/s, p99 312 ms, 7.65 % failed |
| `pessimistic` | 1,144/s, p99 187 ms, 0.00 % failed | 588/s, p99 406 ms, 0.00 % failed |

The rate counts successful transfers. Every failed one was a `503 concurrency_conflict`: it lost all 8
attempts, wrote nothing, and can be sent again. The books balanced after each of the 18 runs.

**These numbers compare the strategies; they do not show how fast the ledger can be.** The laptop was also
doing other work, most of all in round 1, and the same combination varied by up to almost 3 times between rounds.
Every run is listed below with its load average.

## What held in every round

- **Even traffic:** `serializable` had the lowest rate and the highest p99.
- **Hot traffic:** `pessimistic` had the highest rate, no failures and the highest p99. `serializable` had the
  lowest rate and the most failures.
- **`optimistic` against `pessimistic` on even traffic is not settled.** `optimistic` completed 4 to 18 % more
  transfers in each round, but p99 went either way.

An earlier set of three rounds ran on a much busier machine, with load averages of 21 to 88. It agreed that
`pessimistic` never failed a request and had the highest p99 on hot traffic. The rates changed order from
round to round there, so the ranking by rate rests on the rounds on this page.

## Why

- **`optimistic` and `serializable` pay with retries.** On hot traffic they repeated 808 and 572 transactions
  per second (medians) to complete 457 and 288.
- **`serializable` also retries when accounts rarely collide.** On even traffic it repeated 359 transactions per
  second and `optimistic` 69, so most of its conflicts were not two writers on one balance. Which reads caused
  them was not investigated.
- **`pessimistic` pays with waiting.** All transfers queue for the same row, and that queue is not first come,
  first served. A separate one-minute run sampled the waiting transactions: in 296 of 298 samples, one of them was
  more than 100 ms older than a transaction ahead of it, and the oldest had been open for 2.8 seconds.

## Which one to use

| Situation | Strategy |
|---|---|
| Traffic spread over many accounts | `optimistic`, the default |
| A few accounts take most of the traffic, and a failed request costs more than a slow one | `pessimistic` |
| A rule that depends on rows which neither a lock nor a version protects | `serializable` |

## How it was measured

- **Even traffic:** 64 users for 120 seconds after a 30-second ramp, among 1,000 accounts. The ramp is included.
- **Hot traffic:** 16 users for 60 seconds, always between the same two accounts.
- Each run got a new Compose stack with a copy of the same seeded database, and an unmeasured 20-second
  run to warm it up. Each round started with another strategy.
- **Machine:** Apple M5 with 10 cores and 32 GB, macOS 27.3. Docker had 10 CPUs and 16 GB. PostgreSQL 17.11 and
  the API were each limited to 2 CPUs, and the API had 24 database connections. The load generator ran on the
  same machine.
- **Code:** commit `4e81e20`.

Repeat it with `./scripts/bench-concurrency.sh`, which takes about an hour.

## Every run

The load average is the one-minute value before and after the run. It includes the benchmark's own work.

| Round | Strategy | Traffic | Transfers/s | p50 ms | p99 ms | Failed % | Retries/s | Load average |
|---|---|---|---|---|---|---|---|---|
| 1 | optimistic | even | 827 | 49 | 347 | 0.00 | 41 | 11.0 → 21.1 |
| 1 | serializable | even | 493 | 76 | 630 | 0.29 | 359 | 15.9 → 24.0 |
| 1 | pessimistic | even | 702 | 61 | 343 | 0.00 | 0 | 35.3 → 52.1 |
| 1 | optimistic | hot | 216 | 14 | 346 | 9.20 | 547 | 35.8 → 21.5 |
| 1 | serializable | hot | 179 | 15 | 375 | 11.67 | 470 | 19.5 → 16.9 |
| 1 | pessimistic | hot | 326 | 18 | 406 | 0.00 | 0 | 17.0 → 15.3 |
| 2 | serializable | even | 858 | 59 | 291 | 0.02 | 345 | 12.0 → 15.3 |
| 2 | pessimistic | even | 1,144 | 40 | 187 | 0.00 | 0 | 11.4 → 10.3 |
| 2 | optimistic | even | 1,327 | 31 | 154 | 0.00 | 69 | 11.8 → 5.7 |
| 2 | serializable | hot | 478 | 5 | 271 | 4.20 | 738 | 10.0 → 8.1 |
| 2 | pessimistic | hot | 734 | 5 | 399 | 0.00 | 0 | 9.1 → 7.6 |
| 2 | optimistic | hot | 639 | 5 | 240 | 2.35 | 996 | 7.4 → 6.3 |
| 3 | pessimistic | even | 1,365 | 31 | 132 | 0.00 | 0 | 6.3 → 10.0 |
| 3 | optimistic | even | 1,424 | 28 | 139 | 0.00 | 73 | 7.8 → 6.4 |
| 3 | serializable | even | 1,010 | 44 | 238 | 0.24 | 422 | 8.3 → 8.2 |
| 3 | pessimistic | hot | 588 | 6 | 425 | 0.00 | 0 | 8.1 → 7.5 |
| 3 | optimistic | hot | 457 | 7 | 277 | 3.68 | 808 | 8.3 → 7.0 |
| 3 | serializable | hot | 288 | 9 | 312 | 7.65 | 571 | 9.2 → 10.9 |
