# Epic 09 — Streaming and read models

## Goal

Epic 09 sends every committed event to a Kafka-compatible broker, with none lost and none out of
order for its key, and serves two pages from tables that are built from those events: the payments
list and the daily summary. Both tables can be thrown away and built again from the first message.
Everything is off by default. Without a broker the API behaves as before, and its answers are the
same either way.

| Area | Where | What proves it |
|---|---|---|
| Outbox relay | `api/.../streaming/BrokerRelay` | `BrokerRelayIT`, and `BrokerKillMidBatchIT` with a real broker |
| Ledger relay | `api/.../streaming/LedgerRelay` | `LedgerRelayIT` |
| Consumers | `api/.../streaming/EventConsumer`, `EventConsumers` | `EventConsumerIT`, and `EventConsumersBrokerIT` with a real broker |
| Payments list | `api/.../readmodels/PaymentsListReadModel` | `PaymentsListReadModelIT`: the same bytes with read models on and off |
| Daily summary | `api/.../readmodels/DailySummaryReadModel` | `DailySummaryIT`: the same bytes with read models on and off |
| Delay | `api/.../readmodels/ReadModelStatus` | `ReadModelStatusIT` |
| Rebuild | `api/.../readmodels/ReadModelRebuild` | `ReadModelRebuildIT`: identical rows |
| Everything together | `scripts/smoke/modes/streaming.mjs` | `./scripts/smoke.sh --streaming` |

## Run it

```bash
LEDGERLINE_OUTBOX_MODE=both LEDGERLINE_READ_MODELS=on \
  docker compose --profile streaming up -d --build --wait
./scripts/smoke.sh --streaming
```

| Setting | Values | Meaning |
|---|---|---|
| `LEDGERLINE_OUTBOX_MODE` | `webhooks` (default), `broker`, `both` | where committed events are sent |
| `LEDGERLINE_READ_MODELS` | `off` (default), `on` | run the consumers and answer from their tables |
| `LEDGERLINE_KAFKA_BOOTSTRAP` | `localhost:19092` | the broker's address |

## Messages

Every message has the envelope a webhook has, in the newest API version:

```json
{"id": "evt_…", "type": "payment_intent.succeeded", "api_version": "2027-02-01",
 "created": "2026-12-24T12:00:00Z", "data": {"object": {}}}
```

| Topic | Contents | Key |
|---|---|---|
| `ledgerline.payments.v1` | payments, refunds, disputes and money requests | the id of the payment, refund, dispute or money request |
| `ledgerline.payouts.v1` | payouts | the payout's id |
| `ledgerline.ledger.v1` | `journal_entry.created`, one per journal entry | the entry's id |

The relay creates the topics with three partitions and unlimited retention, because a rebuild starts
at the first message.

`payment_intent.changed` is internal. It carries the whole payment as it was when a transaction
committed. It is on the payments topic, but no webhook endpoint can subscribe to it and `/v1/events`
leaves it out.

## How it works

**From the database to the broker.** An event is written to the outbox in the transaction that causes
it. The relay reads committed events by number, sends them with `acks=all`, and records an event only
after the broker has confirmed it. A crash in between sends it again. So a message can arrive twice,
but it is never missing.

**Order.** A batch is sent in rounds with at most one event per key, and a round starts when the one
before it is confirmed. A message is therefore never on the broker before an older one with its key.
One database lock per relay keeps a second instance from sending at the same time.

**Numbers that appear late.** An event gets its number before its transaction commits, so a lower
number can become visible after a higher one. The relay remembers how far everything is sent only
once that point is a settle time old (ten minutes).

**From the broker to a table.** A consumer handles one poll in one transaction, which holds the rows,
the ids of the events and the position to continue from. After a crash all three are there or none is.
An id that is already known is skipped, which turns "at least once" into "exactly once" for the rows.
The position is never committed to the broker.

**The delay** is the age of the oldest committed event a consumer has not handled. It is read from the
outbox, not from the broker, so it also rises while the relay or the broker is down. It is in
`GET /v1/read_models/status` and in the gauge `ledgerline_read_model_lag_seconds{consumer}`.

**Rebuild.** `ReadModelRebuildMain` empties a read model and fills it from the first message, in one
transaction. Queries see the old rows until it commits. A running consumer waits and then continues
from the new position. If the broker no longer has every event it once confirmed, the rebuild fails
and the rows stay.

```bash
docker compose --profile streaming run --rm --no-deps -T \
  -e LEDGERLINE_READ_MODELS=on -e LEDGERLINE_KAFKA_BOOTSTRAP=redpanda:9092 --entrypoint java seed \
  -Dloader.main=dev.ledgerline.api.readmodels.ReadModelRebuildMain -cp /app/app.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher
```

Add `payments_list` or `daily_summary` at the end to rebuild only that one.

**When the broker is away.** Payments go on, the events wait in the outbox, and the delay rises. When
the broker is back, the relay and the consumers continue where they were. If it comes back empty, the
consumers start at its first message and keep the rows they have.

## Key decisions and reasoning

- **Polling, not change data capture.** The outbox and its relay existed already, and a second reader
  of the same table needs no extra service.
- **The payments list copies whole states.** `payment_intent.changed` carries the payment as it is at
  commit, so the consumer replaces a row and needs no copy of the payment's rules.
- **The daily summary counts payments and refunds, not journal entries.** Any client can post an entry
  of type `PAYMENT_CAPTURE` by hand, and that is not a payment.
- **The daily summary takes the amounts from the source rows.** The public event has no fee, and none
  of the amounts changes after the success.
- **The client keeps its topic ids during an outage** (`metadata.recovery.strategy=none`). With the
  default it forgets them, and Redpanda v26.2.8 then sends answers that the client drops without an
  error. A test that freezes a real broker covers this.
- **A rebuild is one long transaction.** It costs disk space while it runs, but nobody sees a
  half-filled list.

## Verification

- `./gradlew :api:integrationTest` covers the relays, the consumers, both read models, the delay and
  the rebuild against PostgreSQL, with a stand-in for the broker.
- `./gradlew :api:integrationTest -Pledgerline.streaming=true` adds the tests with a real broker, and
  runs every night. The broker is killed in the middle of batches: no event is lost or out of order,
  while a version that does not wait for the confirmation loses some. A broker that stops answering for a
  while is read on afterwards.
- `./scripts/smoke.sh --streaming` on the stack from `compose.yaml`: ten runs of 20 payments each passed,
  and the read models were at most 711 ms behind. The limit is two seconds. All of it ran on one
  laptop, which had other work to do.
- By hand on the same stack:
  - The broker was paused for about 100 seconds while payments were made. Everything had arrived at the
    first look, 5 seconds after it was back.
  - A rebuild of both read models from 2,577 events, beside the running API, gave identical rows.
  - After `docker compose down` and `up`, which empties the broker, new payments arrived and all 542 were
    in the list. A rebuild was refused and left the rows alone.

## Known limitations

- The payments list and the daily summary are behind by the delay. A payment that was just created can
  be missing from the list for a moment, but `GET /v1/payment_intents/{id}` always has it.
- Changing the number of partitions moves keys, so the order of older and newer messages of one key is
  no longer certain.
- During an update to the first version with `payment_intent.changed`, an instance of the old version
  can still create a payment without that event. The next start with read models on adds it.
- The broker of `compose.yaml` keeps its messages in its container, so `docker compose down` deletes them.
  They are not sent again, because the outbox marks them as sent. The read models go on, but they can no
  longer be rebuilt.
- A consumer notices an emptied broker because its position is beyond the end of the topic. If the new
  topic has already grown past that position, the messages before it are skipped.
- The Kafka client does not look for the broker at a new address while it runs. If the broker moves, the
  API has to be restarted.
- Not measured: a rebuild with millions of events, and the daily summary from the source tables for a
  merchant with millions of payments.
