# Epic 14 — Failover drill

## Goal

When the ledger answers `201`, the transfer must exist even if the database server dies a moment later.
This epic runs the API against a primary and a standby PostgreSQL, kills the primary under load, and
checks two things: no confirmed write is missing (the recovery point), and transfers are confirmed again
within 30 seconds (the recovery time).

## Results

Three drills on 24 December 2026, all passed, on an Apple M5 laptop with 10 cores and 32 GB that ran both
databases, both API instances and the load:

| Drill | Confirmed | Lost | Recovery time | Load average before → after |
|---|---|---|---|---|
| 1 | 3,172 | 0 | 2.4 s | 5.2 → 5.2 |
| 2 | 2,612 | 0 | 2.8 s | 5.2 → 6.9 |
| 3 | 3,683 | 0 | 2.4 s | 6.9 → 5.5 |

Four more drills ran while the laptop was very busy, with a load average of 53 to 90. They confirmed fewer
transfers (1,630, 1,486, 1,123 and 1,304), lost none, and recovered in 2.3, 2.7, 2.5 and 4.0 seconds.

`Confirmed` counts the transfers answered with `201` during the drill. `Lost` counts those that the new
primary does not have. The recovery time runs from the kill until both API instances have confirmed a
transfer that was sent after the primary was gone.

The recovery time does not include noticing that the primary is dead: the drill promotes the standby
itself, right after the kill. A real installation adds the time its monitoring needs to decide.

## How it works

**The stack.** `compose.failover.yaml` is separate from `compose.yaml`, which stays the one-command demo.

| Service | Role |
|---|---|
| `pg-primary` | PostgreSQL 17, `synchronous_commit=on`, `synchronous_standby_names=pg_standby` |
| `pg-standby` | a streaming replica, cloned from the primary at its first start |
| `toxiproxy` | the link between the two; it delays each direction by 10 ms, like two data centres would |
| `api-1`, `api-2` | two API instances with the `failover` profile |
| `processor-sim` | one payment processor simulator for both |

**A commit waits for both servers.** With synchronous replication the primary answers a commit only after
the standby has flushed it to disk. A `201` therefore means that the transfer is on both servers. The price
is one round trip over the link: a commit took about 24 ms with the 10 ms delay in each direction.

**Finding the new primary.** The `failover` profile gives the driver both hosts and
`targetServerType=primary`, so it keeps only a connection that accepts writes. `hostRecheckSeconds=1` makes
it forget quickly that a host used to be a standby, `connectTimeout=2` bounds the attempt on a host that is
gone, and `socketTimeout=10` ends the wait on a connection whose server vanished without closing it. The
instances recover without a restart. Migrations use the same rule and run on the primary only.

**The drill.** `./scripts/failover-drill.sh` starts a fresh stack, creates a merchant with 20 accounts and
sends transfers to both instances. After ten seconds it kills the primary with `SIGKILL` and promotes the
standby with `pg_promote`. It then looks up every confirmed entry in the new primary. Requests that got no
answer are sent again under their original idempotency key, and each must exist exactly once. It exits
non-zero if a confirmed write is missing, recovery takes 30 seconds or more, or the trial balance is not
zero. `--keep` leaves the stack running.

**The test.** `AcknowledgedWriteSurvivesFailoverIT` checks the same promise from the test suite, with the
same images, start scripts and proxy settings:

```
./gradlew :api:integrationTest -Pledgerline.failover=true --tests '*AcknowledgedWriteSurvivesFailoverIT'
```

It breaks the replication link one second before it kills the primary. From then on a synchronous commit
can't return, so nothing more is confirmed. A second test runs the same sequence with
`synchronous_commit=local` and expects losses.

## Key decisions and reasoning

- **Break the link first in the test.** A primary that dies with a healthy link has usually sent everything
  already. The first drill with unsafe commits lost nothing for that reason, which would have made the
  check look better than it is. With the link cut first, the unsafe setting loses hundreds of confirmed
  transfers every time.
- **No answer is not a failure.** A request that was in flight when the primary died may or may not have
  been committed. The ledger does not guess: the client repeats it with the same idempotency key and gets
  the stored result or a new one, never both.
- **The old primary stays down.** Its restart policy is `no`. If it came back by itself after the
  promotion, two servers would accept writes.
- **The standby does not wait for a standby.** It inherits the primary's `synchronous_standby_names`, so
  its start command clears the setting. Without that, the promoted server would never finish a commit.

## Verification

- The drill can fail. With `FAILOVER_SYNCHRONOUS_COMMIT=local` and the link cut a few seconds before the
  kill, it reported 336 lost transfers and exited with 1.
- `AcknowledgedWriteSurvivesFailoverIT` lost none of 129, 132 and 133 confirmed transfers in three runs. In
  the same runs the comparison with `synchronous_commit=local` lost 468 of 622, 248 of 379 and 684 of 837.

## Known limitations

- Nothing detects a dead primary or promotes the standby automatically.
- After a promotion the new primary runs alone. Adding a new standby is manual.
- While the standby or the link is down, commits on the primary wait, and transfers get no answer. That is
  the cost of never confirming a write that exists on one server only.
- Reads go to the primary as well. The standby does not serve traffic.
