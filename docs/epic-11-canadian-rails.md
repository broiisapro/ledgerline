# Epic 11 — Canadian bank rail

## Goal

A merchant can ask somebody for Canadian dollars, and the payer's bank sends them. The money is booked once
however often the answer arrives, and it is checked against the rail's own settlement file before it can be
paid out. Both kinds of transfer can be exported as ISO 20022 messages: the payout as `pain.001`, the accepted
request as `pacs.008`.

The rail is simulated. No bank or payment network is involved.

## How it works

```
POST /v1/money_requests ──► requested ──► accepted    PENDING entry: Dr rail_clearing / Cr merchant_balance
                                │              └──► next UTC day: settlement file matches ──► POSTED
                                ├──► declined          by the payer or the payer's bank
                                ├──► expired           nobody answered before expires_at
                                └──► cancelled         by the merchant
```

**A request.** `POST /v1/money_requests` takes the payer's handle, an amount in CAD, an expiry and an optional
memo. It stores the request and its event in one transaction and then sends it to the rail. If the rail doesn't
answer, the merchant still gets the request back.

**The answer.** The rail decides how a request ends. `MoneyRequestWorker` asks it about open requests every
second, and `MoneyRequests.apply` changes the status, posts the entry and publishes the event in one
transaction. It locks the request first and leaves a final one alone, so the worker, a cancellation and a
repeated answer can all arrive and the money is still booked once.

**A lost answer.** The rail's idempotency key is always the request's id plus `:attempt_1`. The next pass looks
the request up by that key. If the rail has never seen it, it is sent again with the same key.

**Cancelling.** The rail has the last word here too. If the payer accepted first, the cancellation is refused
with 409 and the money is booked. If the rail doesn't say, the answer is 503 `rail_unavailable` and the request
stays open.

**Settlement.** The rail has its own daily file, for the UTC day on which each request was accepted. A run of
type `rail` matches it to the accepted requests and moves the money from `PENDING` to `POSTED`; anything that
doesn't match becomes a break of the same four kinds as for cards. The scheduler runs both types every day, and
`POST /v1/reconciliation/runs` takes a `run_type` of `card` (the default) or `rail`. The rail charges no fee, so
a record whose net differs from its gross is an `AMOUNT_MISMATCH`.

**Events.** `money_request.created`, `.accepted`, `.declined` and `.expired`. There is none for a cancellation,
because the merchant made it.

**The payer.** In demo mode `POST /sim-control/rail/requests/{id}/accept` and `/decline` answer for the payer.

| Part | Where |
|---|---|
| Requests, their states and the worker | `api/…/api/rails/`, table `money_requests` |
| Connection to the rail | `RailClient`, with `EmbeddedRailClient` and `HttpRailClient` |
| Simulated rail | `processor-sim/…/sim/rail/`, served under `/sim/v1/rail` |
| Settlement | `api/…/api/recon/`, `ReconRunType.RAIL` |
| Bank messages | `api/…/api/iso20022/` |

## Bank messages

Each message carries one payment and depends only on what is stored, so exporting it twice gives the same bytes.
Amounts are in major units with the currency's own number of decimals and a dot (`2500` cents are `25.00`),
whatever the machine's language. Names, handles and memos have control characters replaced by spaces and are cut
to the schema's length.

### Payout: `pain.001.001.13`

`GET /v1/payouts/{id}/pain001`. Every path starts with `/Document/CstmrCdtTrfInitn`.

| Field | XPath | Source |
|---|---|---|
| Message id | `/GrpHdr/MsgId` | payout `id` |
| Created | `/GrpHdr/CreDtTm` | payout `created_at` |
| Number of payments | `/GrpHdr/NbOfTxs` | always `1` |
| Control sum | `/GrpHdr/CtrlSum` | payout `amount_minor`, in major units |
| Initiating party | `/GrpHdr/InitgPty/Nm` | always `Ledgerline` |
| Payment block id | `/PmtInf/PmtInfId` | payout `id` |
| Payment method | `/PmtInf/PmtMtd` | always `TRF`, a credit transfer |
| Execution date | `/PmtInf/ReqdExctnDt/Dt` | payout `payout_date` |
| Payer | `/PmtInf/Dbtr/Nm` | always `Ledgerline` |
| Payer's account | `/PmtInf/DbtrAcct/Id/Othr/Id` | always `LEDGERLINE-PAYOUTS` |
| Payer's bank | `/PmtInf/DbtrAgt/FinInstnId/Othr/Id` | always `LEDGERLINE-SIMULATED-BANK` |
| End-to-end id | `/PmtInf/CdtTrfTxInf/PmtId/EndToEndId` | payout `id` |
| Amount | `/PmtInf/CdtTrfTxInf/Amt/InstdAmt` | payout `amount_minor`, in major units |
| Currency | `/PmtInf/CdtTrfTxInf/Amt/InstdAmt/@Ccy` | payout `currency` |
| Payee | `/PmtInf/CdtTrfTxInf/Cdtr/Nm` | merchant's name, at most 140 characters |
| Payee's account | `/PmtInf/CdtTrfTxInf/CdtrAcct/Id/Othr/Id` | payout `merchant_id` |

### Accepted money request: `pacs.008.001.14`

`GET /v1/money_requests/{id}/pacs008`; a request that wasn't accepted answers 409. Every path starts with
`/Document/FIToFICstmrCdtTrf`.

| Field | XPath | Source |
|---|---|---|
| Message id | `/GrpHdr/MsgId` | request `id` |
| Created | `/GrpHdr/CreDtTm` | request `resolved_at`, when it was accepted |
| Number of payments | `/GrpHdr/NbOfTxs` | always `1` |
| Settlement method | `/GrpHdr/SttlmInf/SttlmMtd` | always `CLRG`, through a clearing system |
| End-to-end id | `/CdtTrfTxInf/PmtId/EndToEndId` | request `id` |
| Transaction id | `/CdtTrfTxInf/PmtId/TxId` | request `rail_ref` |
| Amount | `/CdtTrfTxInf/IntrBkSttlmAmt` | request `amount_minor`, in major units |
| Currency | `/CdtTrfTxInf/IntrBkSttlmAmt/@Ccy` | request `currency` |
| Settlement date | `/CdtTrfTxInf/IntrBkSttlmDt` | UTC day of `resolved_at`, the day of the rail's file |
| Charges | `/CdtTrfTxInf/ChrgBr` | always `SLEV`, by the rail's rules |
| Payer | `/CdtTrfTxInf/Dbtr/Nm` | request `payer_handle`, at most 140 characters |
| Payer's alias | `/CdtTrfTxInf/DbtrAcct/Prxy/Id` | request `payer_handle` |
| Payer's bank | `/CdtTrfTxInf/DbtrAgt/FinInstnId/Othr/Id` | always `SIMULATED-PAYER-BANK` |
| Payee's bank | `/CdtTrfTxInf/CdtrAgt/FinInstnId/Othr/Id` | always `LEDGERLINE-SIMULATED-BANK` |
| Payee | `/CdtTrfTxInf/Cdtr/Nm` | merchant's name, at most 140 characters |
| Payee's account | `/CdtTrfTxInf/CdtrAcct/Id/Othr/Id` | request `merchant_id` |
| Memo | `/CdtTrfTxInf/RmtInf/Ustrd` | request `memo`; left out when there is none |

## Settings

| Setting | Default | Meaning |
|---|---|---|
| `LEDGERLINE_RAIL_MODE` | same as the processor's mode; `http` in Compose | `embedded` runs the simulated rail inside the API, `http` calls the simulator service |
| `ledgerline.rail.worker.enabled` | `true` | whether open requests are followed up |
| `ledgerline.rail.worker.poll-interval-ms` | `1000` | pause between two passes |
| `ledgerline.rail.worker.batch-size` | `50` | open requests asked about in one pass |

## Key decisions and reasoning

- **The rail has a port of its own.** A payer can take days to answer, while a card charge is answered at once.
  Sharing one interface would have given each side methods it can't implement.
- **The expiry is the rail's decision.** If the API expired requests by its own clock, it could end one that the
  payer had just accepted.
- **An accepted request is `PENDING` until the file arrives.** The rail's answer is a promise; the settlement file
  says that the money moved. Payouts only use `POSTED` money.
- **A day can have one run per type.** Card and rail files are independent, so a late or broken one doesn't
  hold up the other.
- **Before a rail run, requests in the file that are still open here are looked up.** Otherwise an acceptance the
  worker hasn't seen yet would be reported as missing in the ledger.
- **The messages are written with the JDK's XML writer, not generated classes.** They use a small part of two
  large schemas, and the tests check every document against the official schema.
- **The payer's handle is an alias (`Prxy`), not an account.** The rail never learns the payer's account number,
  and the message doesn't pretend to know one.

## Verification

`./scripts/smoke.sh --rails` on a fresh Compose stack at `d4ebbc2`, on 2026-12-24 (the stack's simulated clock is
ahead of the calendar):

```
[smoke] money request mr_06hmq9akm9z831y4xff4qc0j2g accepted; pain.001 valid against XSD
[smoke] rail reconciliation 2027-01-25 matched=1 breaks=0; pacs.008 valid against XSD
SMOKE OK
```

It asks for 25.00 CAD, accepts as the payer, reconciles the day, pays the money out, and checks both messages
with `xmllint` against the official schemas. It passed a second time on the same stack. With an invalid message,
or without the reconciliation, it fails; in the second case the payout is refused with `insufficient_funds`.

- `MoneyRequestStateMachineTest` covers every state with every action.
- `RailClientContractTest` runs the same checks against the embedded and the HTTP connection.
- `MoneyRequestFlowIT` covers each way a request can end, lost answers, a cancellation and an acceptance at the
  same moment, and the same outcome applied twice at once.
- `RailReconciliationIT` covers a clean and a corrupted file, loading a file again, two runs at the same moment,
  and a rail file that names a card payment.
- `Pain001SchemaTest` and `Pacs008Test` check generated messages against the official schemas. `Pain001Test` and
  `Pacs008Test` check that reading a message back loses nothing.
- `Iso20022AmountFormatTest` covers decimals per currency and machines set to other languages.

The schemas are in `api/src/test/resources/iso20022/`, with a notice about who owns them.
`./scripts/fetch-iso20022-xsd.sh` checks that they are the published files.

## Known limitations

- A valid message has the right structure. The additional rules that a real network or bank sets for these
  messages were not checked, and the accounts and banks in them are simulator ids.
- The messages are only exported. The simulated bank gets its instructions as JSON.
- The rail carries CAD only.
- The payer is a pair of demo endpoints; nobody is notified of a request.
- The simulator keeps its requests in memory. When it restarts, open requests are sent again, but accepted ones
  are missing from its next settlement file and are reported as `MISSING_IN_SETTLEMENT`.
- `smoke.sh --rails` needs `xmllint` on the machine it runs on.
