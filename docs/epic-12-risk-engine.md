# Epic 12 — Risk engine

## Goal

Every payment gets a decision before it is charged: allow it, hold it for a person, or block it. The
decision can be explained afterwards, and changed rules can be tried on past payments before anybody
depends on them.

The dashboard shows each decision, lets a person approve or reject a held payment, and has a page for trying
rules. The epic also adds dashboard pages for webhook secret rotation, money requests and reports.

## How it works

A confirmation asks `RiskGate.assess` before the payment changes and before the processor is called.
`RiskEngine` answers in one transaction: it collects the facts, evaluates the rules and stores the decision.

| Answer | What happens to the payment |
|---|---|
| `ALLOW` | It is charged as before. |
| `REVIEW` | It stays `processing` with `review_status` `pending`. `POST /v1/payment_intents/{id}/review` approves it, which charges it once, or rejects it (`risk_rejected`). |
| `BLOCK` | It fails with `risk_blocked`. The processor is never called and nothing is posted to the ledger. |

**The rules** are in `api/src/main/resources/risk/rules.yaml`. The score is the sum of the weights of the
rules that fire; 50 holds a payment and 100 blocks it.

| Rule | Fires when | Weight |
|---|---|---|
| `velocity_card_fingerprint` | the same card was tried more than 30 times in 60 seconds at this merchant | 100 |
| `amount_zscore` | the amount is more than 4 standard deviations above the merchant's 30-day average in that currency, from 20 payments on | 50 |
| `country_mismatch` | the card was issued in one country and used from another | 50 |
| `refund_rate` | more than a quarter of the merchant's payments of the last 30 days were refunded, from 20 payments on | 30 |
| `new_merchant_large_ticket` | the merchant is less than 7 days old and the amount is above the currency's limit (1,000.00 CAD) | 50 |

Card and IP country come from the payment's `simulated_card_country` and `simulated_ip_country` metadata and
are `CA` when missing.

**What is stored.** `risk_decisions` keeps the action, the score, the version of the rules, and for every rule
its inputs, its limits and whether it fired. The payment timeline shows the newest decision under `risk`.

**Backtest.** `POST /v1/risk/backtest` judges the merchant's payments of a time range again with the given
rules, each as of the moment it was judged. It answers with how many payments would change, the payments by
action, precision and recall. `GET /v1/risk/rules` returns the active rules to start from.

**Labelled traffic.** `RiskTrafficMain` sends generated payments through the public API and stores in
`risk_labels` what each one really was: normal, card testing, an outsized amount, a country mismatch or refund
abuse. The same seed sends the same traffic.

**Dashboard pages.**

| Page | What it adds |
|---|---|
| Payment | the decision, the score and every rule with its values and limits; Approve and Reject while the payment is in review |
| Risk backtest | edit the active rules, choose a range of UTC days, see what would change; nothing is saved |
| Webhooks | Rotate secret: the new secret is shown once, and the previous one keeps working until the time shown |
| Money requests | list, create, follow and cancel requests; in the demo the simulator page answers as the payer's bank |
| Reports | daily totals per currency, and a badge for the delay of the read models when they are on |

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `LEDGERLINE_RISK_ENABLED` | `on` in every environment | `off` allows every payment and stores no decision; earlier decisions stay visible |
| `LEDGERLINE_RISK_RULES` | `classpath:risk/rules.yaml` | where the rules are read from at startup; a broken file stops the start and lists every problem |

## Key decisions and reasoning

- **A window is half-open.** An attempt exactly 60 seconds old no longer counts, so a window of 60 seconds
  never spans 61 one-second ticks.
- **Attempts with one card are judged one after the other.** A burst arrives in parallel. Without an advisory
  lock per merchant and card its attempts would all look before any of them was written down.
- **History is read from event times, not from today's status.** A payment counts as succeeded from the moment
  it succeeded. That lets a backtest see each payment's own day.
- **Live decisions and backtests share the code that collects the facts,** so the active rules decide past
  payments the way they did at the time.
- **A backtest is read-only in the database too.** It runs in one read-only transaction, so PostgreSQL refuses
  a write even if the code tried one.
- **A broken rules file is refused as a whole,** with every problem named. A rule that silently does nothing
  looks exactly like a rule that finds no fraud.
- **The risk check has its own `READ COMMITTED` transaction.** Under the ledger's serializable strategy an
  attempt could not see the one it had just waited for, and PostgreSQL cancelled it.
- **The card limit is 30, not 10.** There are only a few test cards, so all customers of a merchant share one.
  The demo data confirms up to 25 payments within a simulated minute.

## Verification

`./scripts/smoke.sh --risk` on a fresh Compose stack at `fae4a34`, on 2026-12-24:

```
[smoke] risk BLOCK reasons=[velocity_card_fingerprint]
[smoke] backtest changed=40 precision=0.9655 recall=0.7
SMOKE OK
```

The backtest tried a card limit of 10 instead of 30 on 180 labelled payments, 120 of them fraud. A payment
counts as caught when it is held or blocked. These are the decisions the active rules had made on them:

| Label | Allowed | Held | Blocked |
|---|---|---|---|
| normal | 57 | 3 | 0 |
| card testing | 60 | 0 | 30 |
| outsized amount | 0 | 6 | 0 |
| country mismatch | 0 | 8 | 0 |
| refund abuse | 16 | 0 | 0 |

That is a precision of 0.936 (44 of 47) and a recall of 0.367 (44 of 120) for the active rules. The traffic is
generated, so these numbers compare sets of rules with each other. They say nothing about real fraud.

- `RiskEvaluatorTest` and `VelocityWindowBoundaryTest` cover each rule and the exact edge of the window.
- `RiskEngineIT` covers the decision in front of a payment, and two attempts with one card at the same time.
- `RiskBacktestIT` covers what a backtest answers, and `RiskBacktestSideEffectFreeIT` counts the rows of every
  table around one. Over HTTP it allows exactly one new row, the request's idempotency key.
- `FraudTrafficTest` and `RiskTrafficIT` cover the labelled traffic.

## Known limitations

- The payment page does not refresh by itself while an approved payment is still processing, and the money
  request page does not while it waits for the payer.
- One backtest judges at most 2,000 payments.
- A backtest keeps history as it happened. A payment that was charged counts as charged, also when the tried
  rules would have blocked it.
- Refund abuse is mostly missed: the signal is about the merchant, not one payment, so on its own it only adds
  to the score.
- The first 30 payments of a card testing burst go through.
- Two test cards are two fingerprints, and every customer with the same test card shares one.
- `RiskTrafficMain` creates its merchant at the real time, not at the stack's simulated time. Once the simulated
  clock is more than 7 days ahead, `new_merchant_large_ticket` stays silent for it, and its outsized payments
  are held instead of blocked. With the active rules, precision and recall are the same either way.
