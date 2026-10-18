# Epic 03 — Correctness machinery

## Goal

Epic 03 makes every request to Ledgerline exactly-once, every event durable, and every delivery
authentic: idempotency keys with a Postgres claim, a transactional outbox with a `SKIP LOCKED`
relay, Standard Webhooks signed deliveries with a logged retry schedule, an API version transform
chain, and the authentication both the API and the dashboard use. Nothing here computes money —
that is the ledger engine — but nothing the ledger engine does can be retried, replayed or observed
safely without it.

The epic is one workstream (agent-c) plus a second overlapping one (agent-e):

| Issue | PR | Scope |
|---|---|---|
| #18 | #51 | Contract security: every `/v1` operation accepts a bearer key or the dashboard session; CSRF for session mutations |
| #19 | #61 | Bearer API keys, `CurrentMerchant`, merchant provisioning and listeners, shared test support |
| #20 | #71 | Dashboard sessions with Argon2id, `ll_csrf`/`X-CSRF-Token`, `SESSION` authority, `/v1/api_keys`, `/auth/*` |
| #21 | #72 | API versioning: `ApiVersion`, the transformer chain, `ApiVersionRenderer`, response advice |
| #34 | #50 | Postgres `IdempotencyStore`, request fingerprint, key validation |
| #36 | #55 | Transactional outbox writer, relay and lag metric |
| #37 | #58 | Standard Webhooks signer, secret handling, cross-verified fixtures |
| #35 | #73 | Idempotency filter, default and managed modes, retry through the shared policy |
| #38 | #65 | Webhook dispatcher, retry schedule, attempt log, auto-disable |
| #22 | #75 | Served docs (`/docs`, `/openapi.yaml`), structured JSON logs, hashed key context, the repo-wide `NoSecretsInLogs` suite |
| #39 | this PR | Webhook and event HTTP surface, the Epic 03 document |

## How it works

**Idempotency (FR-1.18, decisions K3/K12).** Every mutating `POST`/`PATCH` under `/v1` carries an
`Idempotency-Key` (1–255 characters, an RFC 8941 `sf-string` or a bare token). `PostgresIdempotencyStore.claim`
opens its own short transaction (`REQUIRES_NEW`) and races one `INSERT … ON CONFLICT DO NOTHING
RETURNING` against the unique `(merchant_id, key)`; a lost race reads the row and answers `Replay`
(completed, same fingerprint), `Mismatch` (different fingerprint), `InProgress` (active lease), or
reclaims the key after an expired lease (crash recovery) or its 24-hour TTL. The fingerprint is
SHA-256 over method, path, `Ledgerline-Version` and the canonical JSON body (sorted keys, no
insignificant whitespace, numbers held as `BigDecimal`), so client reformatting still finds its own
response while a changed body gets `422 idempotency_key_reused`. `complete` is
`Propagation.MANDATORY`: the stored response commits inside the caller's business transaction.

`IdempotencyFilter` sits after authentication. Default mode wraps the rest of the request in one
transaction, buffers status, allowlisted headers and bytes (`Content-Type`, `Location`), calls
`complete()` before commit and rolls the transaction back — releasing the key — for anything ≥ 500.
A conflict (agent-a's `ConcurrencyConflictException` or SQLSTATE `40001`/`40P01`) retries the whole
request through the ledger's shared `ConcurrencyRetryPolicy` (full jitter, 5 ms base, 200 ms cap,
eight attempts); exhaustion answers `503 concurrency_conflict` with `Retry-After: 1`, not stored.
Managed mode (`@IdempotencyManaged`) exists for flows with an external call between two local
transactions — the payment confirm flow of Epic 04 — and has the handler call
`IdempotencyContext.complete(ResponseEntity<?>)` from its final transaction.

**Transactional outbox (FR-1.19, decision K4).** `PostgresEventPublisher.publish` is `MANDATORY`
and writes one `outbox_events` row with an `evt_` id and the canonical object. `OutboxRelay` claims
a batch oldest-first with `SELECT … FOR UPDATE SKIP LOCKED`, fans each event out to every active
endpoint of its merchant subscribed to its type with `ON CONFLICT (endpoint_id, event_id) DO
NOTHING`, marks `relayed_at` and records the `ledgerline.outbox.lag` timer — all in one
transaction, so any number of relay instances cooperate and a crashed batch is redone exactly once.
`OutboxRelayWorker` polls on a fixed delay.

**Signed webhooks (FR-1.20).** The endpoint's `whsec_` secret is drawn from `SecureRandom`
(32 bytes) and stored AES-GCM encrypted (`LEDGERLINE_SECRETS_KEY`); only the create response ever
shows it. `StandardWebhooksSigner` signs the exact bytes of `{id}.{timestamp}.{body}` once per
secret, space-delimited newest-first for rotation, and verifies with `MessageDigest.isEqual` under a
five-minute tolerance on the injected clock. `WebhookDispatcher` claims due deliveries with
`SKIP LOCKED` in a short transaction that leases them past the send timeout, sends outside any
transaction with a 10-second timeout, and records the attempt, the next scheduled time and the
endpoint's failure counter in a second transaction. The schedule is immediately, 5 s, 5 min,
30 min, 2 h, 5 h, 10 h, 14 h, 20 h, 24 h with per-delay ±20 % jitter (never cumulative), optionally
compressed for demos; ten failures fail the delivery, five consecutive failed deliveries disable the
endpoint and publish `endpoint.disabled`. A crash between send and record repeats with the same
`webhook-id`, which is the event id.

**Webhook and event API (FR-1.20/1.21).** `POST /v1/webhook_endpoints` returns the secret once;
`GET` list/one, `PATCH` (url, subscriptions, enabled flag), `GET /{id}/deliveries` with every
attempt, `POST /v1/webhook_deliveries/{id}/retry` requeues an attempt with the same event id, and
`GET /v1/events` / `GET /v1/events/{id}` serve the outbox itself. Everything is cursor-paged and
merchant-scoped: another merchant's id is a `404 not_found`, never a `403`. The contract's
vocabulary (`enabled`/`disabled`, `succeeded`) and the schema's (`active`, `delivered`) are mapped
at this boundary.

**Versioning (FR-1.21, decisions K9).** `ApiVersion` names the two published versions;
`ResponseTransformer` implementations step between adjacent pairs (Phase 1 has one,
`V20270201To20261101`, turning RFC 3339 timestamps into Unix seconds). `ApiVersionRenderer` walks
the chain newest to oldest, and `VersionedResponseAdvice` applies it to every `/v1` JSON response
of a `dev.ledgerline` controller, so controllers return canonical objects and the request's version
decides the rendering. `WebhookEnvelopeRenderer` uses the same renderer for the endpoint's pinned
version, which is what makes a delivered payload and an event-feed response for the same object and
version byte-identical representations.

**Authentication and sessions (FR-1.22, decisions K11/K14).** A bearer `sk_test_…` key is stored
only as a peppered HMAC-SHA256 with a 12-character display prefix and can be listed, rolled and
revoked; `/v1/api_keys` and `/auth/me|logout` require the `SESSION` authority, so a bearer key can
never manage keys. The dashboard logs in with email and Argon2id and carries an `HttpOnly`,
`SameSite=Lax` session cookie; mutating session requests need the `ll_csrf` cookie in
`X-CSRF-Token` or answer `403 csrf_token_invalid`, while bearer requests are exempt because the
credential is not ambient. `MerchantProvisioner` creates the merchant, its owner user and everything
its `MerchantCreatedListener`s build in one transaction. `CurrentMerchant` is the request-scoped
merchant and resolved API version every controller reads. Every error is RFC 9457 problem+json
with `request_id`, and cross-tenant lookups are `404`.

**Docs and logs (FR-1.30, issue #22).** `OpenApiController` serves the committed
`openapi/ledgerline.yaml` byte for byte at `/openapi.yaml` and the springdoc UI at `/docs`, so the
design-first contract is what developers and tests both read. Every request gets a `req_` id from
`RequestIdFilter`, and `IdempotencyKeyLoggingFilter` adds the key's hashed 16-hex-character prefix
as `idempotency_key` to the logging context; the console encoder is JSON (ECS), so one line carries
both and a request can be followed across its retries without any secret. Secrets are never logged:
API keys exist only as peppered HMACs, webhook secrets only as ciphertext, card data only as brand
and last four, and neither the raw API key, the raw webhook secret nor the raw idempotency key
appears in any log line (the repo-wide `NoSecretsInLogsIT` and the idempotency-specific
`IdempotencyKeyLoggingIT` both prove it).

## Key decisions and reasoning

- **Claim in its own transaction; store the response in the business transaction (K3/K12).**
  Claiming inside the business transaction makes concurrent duplicates block on the unique index
  instead of getting a `409`, and the confirm flow spans two transactions plus an external call.
  The lease makes a crashed request's key reclaimable; the stored response commits with its effect,
  so a crash can never leave an effect without its response.
- **The classic race is the proof.** With the atomic claim replaced by a read-then-insert,
  `IdempotencyRaceIT` fails with duplicate-key 500s under one hundred concurrent requests; with the
  `INSERT … ON CONFLICT` claim exactly one effect commits and every other answer is the stored
  response or `409` (evidence captured in the PR).
- **Managed mode for external calls.** A retry loop cannot live in a service that does not own its
  transaction, and an HTTP call may never run inside one (A6), so the confirm flow owns its
  transactions and stores its response from the last of them through `IdempotencyContext`.
- **Conflict visibility for the retry.** MVC resolves a controller exception into a response before
  a filter sees it, so a `ConflictRecordingResolver` wraps the `handlerExceptionResolver` bean,
  records a retryable conflict on the request, and the filter rolls that attempt back and lets
  `ConcurrencyRetryPolicy` retry. The retry re-enters the filter chain — filters already ran, so the
  container dispatches straight to the servlet — because a servlet chain is single-use. A
  `RequestDispatcher.forward` was tried and rejected: Tomcat finishes the real response at the end
  of a forward, which corrupts a retried response. MockMvc's chain is single-use by construction, so
  conflict tests use real HTTP on a random port.
- **Outbox over CDC (K4).** Polling with `SKIP LOCKED` needs no second datastore, works on the free
  hosting tier, and lets multiple relays cooperate without coordination.
- **Signing the exact bytes.** The signer takes the body bytes the dispatcher sends; no
  re-serialisation anywhere in the path. The reference consumer verifies Java-signed fixtures with
  the official `standardwebhooks` library, which is what makes interoperability a tested claim.
- **Version rendering at both edges.** One renderer serves HTTP responses and webhook envelopes, so
  "the object at 2026-11-01" means the same bytes in both places; `api_version` on the envelope and
  the event names the version actually rendered.
- **Encrypted secrets, not hashed.** A webhook secret is a signing key, not a credential to verify,
  so it is encrypted with AES-256-GCM (random 96-bit IV per value) and decrypted only to sign.
- **Jitter per delay, never cumulative.** Each retry computes its jitter from its own base delay;
  the test with a maximum-jitter generator proves the tenth retry is still within 24 h ±20 % rather
  than 24 h × 1.2⁹.
- **Workers off in integration tests.** Every `PostgresIT` subclass shares one database in the JVM,
  so a cached context's scheduler polled while later tests asserted on the same tables;
  `PostgresIT` disables the outbox relay and webhook dispatcher workers and tests drive
  `relayBatch()`/`dispatchDue()` directly.
- **Status vocabularies mapped at the boundary.** The contract says `enabled` and `succeeded`; the
  V1 schema says `active` and `delivered`. The mapping lives in `WebhookEndpointService` instead of a
  migration, because the schema is foundation-frozen and the API is design-first.

## Interfaces for future epics

- **Idempotency for payment flows.** Epic 04's confirm handler is `@IdempotencyManaged`: transaction
  one records the attempt, the processor call runs outside any transaction, transaction two records
  the outcome, the ledger entry, the outbox event and `IdempotencyContext.complete(...)` together.
  `ConcurrencyRetryPolicy` remains the one retry mechanism; a handler that owns a transaction
  retries it itself.
- **`EventPublisher.publish(DomainEvent)`.** Any business transaction that changes state publishes
  in the same transaction; the relay fans out to endpoints whose `enabled_events` contain the type.
  The event type vocabulary is the contract's `EventType` enum.
- **`ApiVersionRenderer.render(objectType, canonical, target)`.** The single transform entry point;
  new versions add one `ResponseTransformer` per adjacent pair and nothing else changes. Webhook
  envelopes and event responses already use it.
- **Webhook endpoints.** `GET /v1/webhook_endpoints/{id}/deliveries` and the manual retry are the
  dashboard's debugging surface; the retry keeps the event id so receivers dedupe.
- **Session authentication.** The dashboard (Epic 07) uses the same cookie + CSRF contract as
  `/v1/api_keys`; any new session-only endpoint adds `hasAuthority(Authorities.SESSION)` to the
  security chain.
- **Test support.** `AuthTestSupport` provisions merchants and API keys and (with #20) logs in for
  a session cookie + CSRF token; `ContractValidation` wires the Atlassian validator into MockMvc, so
  every new endpoint gets request-and-response contract checking for free.

## Deviations from the plan

- **The filter covers `PATCH` as well as `POST`.** FR-1.18 names mutating POSTs; the contract marks
  `Idempotency-Key` required on `PATCH /v1/webhook_endpoints/{id}` too, so the filter applies to
  both.
- **`V200__idempotency_claim_columns.sql`** drops `NOT NULL` from
  `idempotency_keys.request_method/request_path`: the frozen `claim(merchant, key, fingerprint,
  lease)` signature carries those facts inside the fingerprint, so the descriptive columns are
  optional. The migration regenerates jOOQ in the same PR.
- **`ProblemJsonIT` and `PostgresIT` (foundation-owned) changed.** The mutating-501 stub request now
  carries an `Idempotency-Key` because the filter requires one, and the base class disables the
  background workers for the whole integration suite (see above). No behaviour other than the
  documented FR changed.
- **`PATCH /v1/webhook_endpoints/{id}` follows the frozen contract**, which accepts `url`,
  `enabled_events` and `enabled`; an endpoint's `api_version` is fixed at creation because the
  schema has no field for changing it.
- **Legacy-version responses are asserted structurally, not through the contract validator.** The
  committed contract documents the LATEST representation (RFC 3339 timestamps); the 2026-11-01
  rendering of the same schema deliberately uses Unix seconds (FR-1.21), which a single documented
  schema cannot accept.
- **`.env.example` grows `LEDGERLINE_SECRETS_KEY`** (base64 of 32 bytes) in the agent-c section,
  alongside agent-e's `LEDGERLINE_API_KEY_PEPPER`; both have documented local defaults.

## Known limitations and deferred items

- **The published docs and JSON logs landed with issue #22 (PR #75)** while this epic was open;
  the doc reflects the merged behaviour. The access-log schema is the ECS encoding of the
  `request_id`/`idempotency_key` context plus the SLF4J message.
- **Managed mode has no production caller yet.** The confirm flow that needs it is Epic 04; the
  integration test drives a test handler through tx1 → external gap → tx2 and asserts the response
  commits with tx2.
- **Manual retry after an exhausted schedule grants one attempt.** A delivery that already burned
  all ten attempts and is retried by hand is attempted once more; a further failure is immediately
  final. A richer per-delivery retry budget is future work.
- **`endpoint.disabled` is stored in the same outbox**, so a merchant subscribed to it receives its
  own endpoint's disablement through that endpoint's other subscriptions. Self-delivery to the
  disabled endpoint is impossible (the relay only fans out to active endpoints).
- **The webhook URL must be HTTPS.** The contract's description says so; local-only receivers can
  use `tools/webhook-sink` over its own test harness rather than a registered endpoint.
- **Phase 2 relay modes (broker, Debezium) and heavier retry telemetry** are explicitly out of
  scope; the polling relay is the Phase 1 answer.
