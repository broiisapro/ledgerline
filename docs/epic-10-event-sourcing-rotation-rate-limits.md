# Epic 10 — Payment event log, secret rotation, rate limits

## Goal

- Everything that happens to a payment is kept, in order, and its state can be computed from that.
- A webhook receiver can switch to a new signing secret without missing a delivery.
- One API key cannot use up the capacity of everyone else.

## How it works

### Payment event log

`payment_intent_events` holds one numbered sequence of events per payment. The `payment_intents` row is what
those events give, and queries keep reading the row.

`PaymentEvents` is the only code that writes the row. In one transaction it locks the row, computes the state
from the events, adds the next event and updates the row. `PaymentIntentAggregate` computes the state, without
a database or a framework. Which status may follow which is still decided by the existing state machine.

These are the events of a refunded and settled payment from the demo data:

```
 seq |       type       | payload
-----+------------------+----------------------------------------------------------------------------------
   1 | created          | {"currency": "cad", "metadata": {}, "description": "Demo order 2-39780", "merchant_id": "mch_06hanknnmxt9q3k0kp4e3pcfhm", "amount_minor": 39780}
   2 | confirmed        | {"pm_brand": "visa", "pm_last4": "4242", "pm_exp_year": 2099, "pm_exp_month": 12}
   3 | charge_approved  | {"fee_minor": 1184, "capture_entry_id": "je_06hbc5er35vp51js8h5xz36dfm", "amount_captured_minor": 39780}
   4 | refund_reserved  | {"refund_id": "re_06hbc5er81t1z2vz0qewhazh9c", "amount_minor": 13260}
   5 | refund_succeeded | {"refund_id": "re_06hbc5er81t1z2vz0qewhazh9c"}
   6 | settled          | {"settlement_entry_id": "je_06hbpf1v81r092km83rypn6q1c"}
```

Payments from before the event log got a `created` and an `imported` event from migration `V534`. A row that
was changed without an event also gets an `imported` event before its next one, with a warning in the log.

`EventSourcedRebuild` replays the events of every payment and compares the result with the row.

### Webhook secret rotation

`POST /v1/webhook_endpoints/{id}/rotate_secret` returns a new secret once, and the time until which the previous
one stays valid, 24 hours later. Until then every delivery carries one signature per secret, so a receiver can
hold either. `webhook_endpoint_secrets` keeps the replaced secrets encrypted. Expired ones are no longer used,
and the endpoint's next rotation deletes them.

### Rate limit per API key

A key may send 100 requests a second on average, with bursts of up to 200. The check comes right after the key
is recognised. Every answer to a valid key carries `RateLimit-Limit`, `RateLimit-Remaining` and
`RateLimit-Reset`; a request over the limit gets `429 rate_limited` with `Retry-After`. Dashboard sessions have
no limit.

The bucket is a row in `api_key_rate_buckets`, shared by all API instances. An instance takes up to 20 requests'
worth at once and spends them from memory. The bucket counts them as used until the instance reports back or 10
seconds have passed.

## Settings

| Setting | Default | Meaning |
|---|---|---|
| `LEDGERLINE_RATELIMIT_PER_SECOND` | `100` | requests a second on average, for keys without their own limit |
| `LEDGERLINE_RATELIMIT_BURST` | `200` | the most such a key can send at once |
| `api_keys.rate_limit_per_second` | empty | a key's own limit; its burst keeps the same proportion |

The seed gives its keys a limit of 10,000 a second, because the load test sends everything with one key.

## Key decisions and reasoning

- **The row stays.** Lists, filters and foreign keys need it, and answers did not have to change.
- **The lock comes first, the event number is the guarantee.** Writers of one payment take turns on the row. If
  two still added the same number, `UNIQUE (intent_id, seq)` refuses one and its transaction is repeated.
- **Events can only be added.** A trigger stops even the owner of the table, and the application's role has no
  right to change or delete them.
- **Settlement is an event as well.** Reconciliation used to set `settlement_entry_id` directly. On the demo data
  a rebuild then erased that link.
- **The rebuild only reports unless told to write.** A difference can also mean that a change was never recorded,
  and writing would lose it.
- **A payment is `refunded` only when no other refund is open.** An open refund can still be declined and give its
  amount back.
- **Two signatures instead of a switch at a fixed moment.** Sender and receiver never change at the same time.
- **The limiter doesn't write per request.** Otherwise it would be the busiest writer in the database.

## Verification

Run on 2026-12-24 on a Compose stack after the full seed. That stack had its own project name and host ports; the
commands below show the defaults. `$KEY` is the key the seed prints as `SEED DEMO API KEY`.

### Rebuild

```
docker compose exec api java -Dloader.main=dev.ledgerline.api.payments.EventSourcedRebuild \
  -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher
```

```
REBUILD OK: 500 payments replayed, 0 rows differ, 0 without events
```

429 of the 500 payments were settled. Later, with 510 payments, one row was damaged by hand:

```
docker compose exec postgres psql -U postgres -d ledgerline -c \
  "update payment_intents set status = 'failed', amount_refunded_minor = 0 where id = 'pi_06hbc5eqwhy3ser9zemszj2c4m'"
```

The same command then ended with exit code 1:

```
REBUILD ERROR: 510 payments replayed, 1 rows differ, 0 without events
DIFFERENT: pi_06hbc5eqwhy3ser9zemszj2c4m status: failed, events: partially_refunded; amount_refunded_minor: 0, events: 13260
```

With `--write` at the end it repaired the row, and the next run without it found nothing:

```
REBUILD OK: 510 payments replayed, 1 rows rebuilt, 0 without events
REBUILD OK: 510 payments replayed, 0 rows differ, 0 without events
```

### Rate limit

The demo merchant's key was given the default rate as its own limit, then 600 requests were sent, 50 at a time:

```
docker compose exec postgres psql -U postgres -d ledgerline -c \
  "update api_keys set rate_limit_per_second = 100 where merchant_id = '<demo merchant>'"
curl -s -Z --parallel-max 50 -o /dev/null -w '%{http_code}\n' \
  "http://localhost:8080/v1/payment_intents?limit=1&n=[1-600]" -H "Authorization: Bearer $KEY" | sort | uniq -c
```

```
 301 200
 299 429
```

They took 1.3 seconds. The limit allows 200 at once and about 130 more in that time.

### Rotation

```
curl -s -X POST http://localhost:8080/v1/webhook_endpoints/whe_06hanknyb9w37b5pcbas25sc3g/rotate_secret \
  -H "Authorization: Bearer $KEY" -H "Idempotency-Key: \"$(uuidgen)\"" | jq -c '{id,status,previous_secret_expires_at}'
```

```
{"id":"whe_06hanknyb9w37b5pcbas25sc3g","status":"enabled","previous_secret_expires_at":"2027-01-26T06:13:42.550665Z"}
```

One payment was made before the rotation, one after it, and one after the receiver got the new secret instead of
the old one. The receiver counts only deliveries whose signature it could verify
(`curl -s http://localhost:8090/health`):

| Receiver's secret | Verified deliveries |
|---|---|
| before the rotation | 664 |
| only the previous one | 665 |
| only the new one | 666 |

All 666 deliveries succeeded on their first attempt. The expiry date is in 2027 because the demo runs on a
simulated clock.

### Tests

- `EventSourcedRebuildIT` writes 10,000 random payments through the application, damages every row and rebuilds
  it. Each column is compared with a separate model of the payment. It fails when an approved charge forgets its
  fee, and when a dispute forgets a refund.
- `PaymentIntentAggregatePropertyTest` applies 10,000 random sequences of legal and illegal events.
- `PaymentEventWritesIT` lets six writers race for one payment. `SettledPaymentsRebuildIT` rebuilds a payment
  settled by a real run. `PaymentEventsImportIT` covers payments from before the event log.
- `WebhookRotationTest` covers both signatures and the end of the 24 hours.
- `ApiKeyRateLimitIT` runs two API instances against one database, which together stay within the limit, and
  checks that 1,000 requests write the bucket at most once per 20.

## Known limitations

- The effect of the event log on throughput was not measured. Each change reads all events of its payment first.
- If the event log is taken out and brought back, changes made in between are recorded as one `imported` event.
- An API instance that goes quiet can hold back up to a tenth of a key's burst, at most 20 requests, for up to 10
  seconds.
- The limiter allows for clocks of API instances that differ by up to a second.
- There is no API to change a key's limit; it is set in the database.
- Nothing cuts the 24 hours short. For a leaked secret, create a new endpoint and disable the old one.
