/*
 * Produced by dashboard/scripts/generate-mocks.mjs from openapi/ledgerline.yaml.
 * Regenerate with: pnpm -C dashboard mocks:generate
 * Do not edit by hand.
 */
import { http, HttpResponse, type HttpHandler } from "msw";

/**
 * The primary success-response example of every operation in the contract, keyed by operationId.
 * `mocks/handlers.ts` reuses these values for the few endpoints that need behaviour beyond a
 * static example (the session cookie flow and the cursor-paginated payments list).
 */
export const specExamples: Record<string, unknown> = {
  "listLedgerAccounts": {
    "data": [
      {
        "id": "acct_h1wb7znbys5bbagmw80mb05qmr",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "type": "LIABILITY",
        "normal_side": "credit",
        "currency": "CAD",
        "name": "merchant_balance",
        "overdraft_limit_minor": 0,
        "metadata": {
          "owner": "demo"
        },
        "created_at": "2026-10-17T14:03:21Z"
      },
      {
        "id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "type": "ASSET",
        "normal_side": "debit",
        "currency": "CAD",
        "name": "processor_receivable",
        "overdraft_limit_minor": 0,
        "metadata": {},
        "created_at": "2026-10-17T14:03:21Z"
      }
    ],
    "next_cursor": "cur_vav8qg9xm8hqznbhb4xmm1k47f"
  },
  "createLedgerAccount": {
    "id": "acct_h1wb7znbys5bbagmw80mb05qmr",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "type": "LIABILITY",
    "normal_side": "credit",
    "currency": "CAD",
    "name": "merchant_balance",
    "overdraft_limit_minor": 0,
    "metadata": {
      "owner": "demo"
    },
    "created_at": "2026-10-17T14:03:21Z"
  },
  "getLedgerAccount": {
    "id": "acct_h1wb7znbys5bbagmw80mb05qmr",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "type": "LIABILITY",
    "normal_side": "credit",
    "currency": "CAD",
    "name": "merchant_balance",
    "overdraft_limit_minor": 0,
    "metadata": {
      "owner": "demo"
    },
    "created_at": "2026-10-17T14:03:21Z"
  },
  "getLedgerAccountBalances": {
    "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
    "currency": "CAD",
    "posted_minor": 125000,
    "pending_minor": 142500,
    "available_minor": 125000,
    "version": 7,
    "as_of": "2026-10-17T14:03:21Z"
  },
  "listJournalEntries": {
    "data": [
      {
        "id": "je_tk70ze99cwj132w1jws193rpye",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "type": "TRANSFER",
        "description": "Move 10.00 CAD from receivable to merchant balance",
        "effective_at": "2026-10-17T14:03:21Z",
        "created_at": "2026-10-17T14:03:21Z",
        "postings": [
          {
            "account_id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
            "currency": "CAD",
            "layer": "POSTED",
            "amount_minor": 1000
          },
          {
            "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
            "currency": "CAD",
            "layer": "POSTED",
            "amount_minor": -1000
          }
        ],
        "metadata": {}
      }
    ],
    "next_cursor": null
  },
  "createJournalEntry": {
    "id": "je_tk70ze99cwj132w1jws193rpye",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "type": "TRANSFER",
    "description": "Move 10.00 CAD from receivable to merchant balance",
    "effective_at": "2026-10-17T14:03:21Z",
    "created_at": "2026-10-17T14:03:21Z",
    "postings": [
      {
        "account_id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": 1000
      },
      {
        "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": -1000
      }
    ],
    "metadata": {}
  },
  "getJournalEntry": {
    "id": "je_tk70ze99cwj132w1jws193rpye",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "type": "TRANSFER",
    "description": "Move 10.00 CAD from receivable to merchant balance",
    "effective_at": "2026-10-17T14:03:21Z",
    "created_at": "2026-10-17T14:03:21Z",
    "postings": [
      {
        "account_id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": 1000
      },
      {
        "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": -1000
      }
    ],
    "metadata": {}
  },
  "reverseJournalEntry": {
    "id": "je_cy6pqtxvqyzyy8pw0wj51zpjpq",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "type": "REVERSAL",
    "description": "Reversal: Duplicate of je_cy6pqtxvqyzyy8pw0wj51zpjpq",
    "effective_at": "2026-10-17T14:05:00Z",
    "created_at": "2026-10-17T14:05:00Z",
    "reverses_entry_id": "je_tk70ze99cwj132w1jws193rpye",
    "postings": [
      {
        "account_id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": -1000
      },
      {
        "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": 1000
      }
    ],
    "metadata": {}
  },
  "createTransfer": {
    "id": "je_wrryq78ck77vvncxg4xxvssyhv",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "type": "TRANSFER",
    "description": "Payout of available funds",
    "effective_at": "2026-10-17T15:00:00Z",
    "created_at": "2026-10-17T15:00:00Z",
    "postings": [
      {
        "account_id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": 2500
      },
      {
        "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": -2500
      }
    ],
    "metadata": {}
  },
  "listHolds": {
    "data": [
      {
        "id": "hl_bvmw7kydzhy23ypte3d7qs68sm",
        "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
        "amount_minor": 5000,
        "currency": "CAD",
        "state": "active",
        "expires_at": "2026-10-17T15:03:21Z",
        "entry_id": "je_bve7nfxeetkbstsfvqmvp4xjrr",
        "created_at": "2026-10-17T14:03:21Z"
      }
    ],
    "next_cursor": null
  },
  "createHold": {
    "id": "hl_bvmw7kydzhy23ypte3d7qs68sm",
    "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
    "amount_minor": 5000,
    "currency": "CAD",
    "state": "active",
    "expires_at": "2026-10-17T15:03:21Z",
    "entry_id": "je_bve7nfxeetkbstsfvqmvp4xjrr",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "getHold": {
    "id": "hl_bvmw7kydzhy23ypte3d7qs68sm",
    "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
    "amount_minor": 5000,
    "currency": "CAD",
    "state": "active",
    "expires_at": "2026-10-17T15:03:21Z",
    "entry_id": "je_bve7nfxeetkbstsfvqmvp4xjrr",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "releaseHold": {
    "id": "hl_bvmw7kydzhy23ypte3d7qs68sm",
    "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
    "amount_minor": 5000,
    "currency": "CAD",
    "state": "released",
    "expires_at": "2026-10-17T15:03:21Z",
    "entry_id": "je_bve7nfxeetkbstsfvqmvp4xjrr",
    "release_entry_id": "je_x5ey3x2r1vxpf1drv6v6aftnx4",
    "created_at": "2026-10-17T14:03:21Z",
    "released_at": "2026-10-17T14:10:00Z"
  },
  "captureHold": {
    "hold": {
      "id": "hl_bvmw7kydzhy23ypte3d7qs68sm",
      "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
      "amount_minor": 5000,
      "currency": "CAD",
      "state": "captured",
      "expires_at": "2026-10-17T15:03:21Z",
      "entry_id": "je_bve7nfxeetkbstsfvqmvp4xjrr",
      "release_entry_id": "je_x5ey3x2r1vxpf1drv6v6aftnx4",
      "capture_entry_id": "je_x5ey3x2r1vxpf1drv6v6aftnx4",
      "captured_minor": 4000,
      "created_at": "2026-10-17T14:03:21Z",
      "captured_at": "2026-10-17T14:09:00Z"
    },
    "entry": {
      "id": "je_x5ey3x2r1vxpf1drv6v6aftnx4",
      "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
      "type": "TRANSFER",
      "description": "Capture of hold hl_bvmw7kydzhy23ypte3d7qs68sm",
      "effective_at": "2026-10-17T14:09:00Z",
      "created_at": "2026-10-17T14:09:00Z",
      "postings": [
        {
          "account_id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
          "currency": "CAD",
          "layer": "POSTED",
          "amount_minor": 4000
        },
        {
          "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
          "currency": "CAD",
          "layer": "POSTED",
          "amount_minor": -4000
        }
      ],
      "metadata": {}
    }
  },
  "getTrialBalance": {
    "as_of": "2026-10-17T14:03:21Z",
    "balanced": true,
    "rows": [
      {
        "currency": "CAD",
        "layer": "POSTED",
        "debits_minor": 143500,
        "credits_minor": 143500,
        "net_minor": 0
      },
      {
        "currency": "CAD",
        "layer": "PENDING",
        "debits_minor": 17500,
        "credits_minor": 17500,
        "net_minor": 0
      },
      {
        "currency": "CAD",
        "layer": "ENCUMBERED",
        "debits_minor": 5000,
        "credits_minor": 5000,
        "net_minor": 0
      }
    ]
  },
  "getLedgerIntegrity": {
    "ok": true,
    "checked_at": "2026-10-17T14:03:21Z",
    "accounts_checked": 7,
    "entries_checked": 42,
    "mismatches": []
  },
  "getDailySummary": {
    "data": [
      {
        "date": "2026-10-17",
        "currency": "CAD",
        "gross_minor": 1250000,
        "fees_minor": 38750,
        "refunds_minor": 25000,
        "net_minor": 1186250,
        "payments_count": 84,
        "refunds_count": 3
      }
    ]
  },
  "getReadModelStatus": {
    "enabled": true,
    "consumers": [
      {
        "consumer": "payments_list",
        "lag_ms": 240
      },
      {
        "consumer": "daily_summary",
        "lag_ms": 310
      }
    ]
  },
  "listFxQuotes": {
    "data": [
      {
        "id": "fxq_0ytgqy8qensnja8sz6tqg69166",
        "from_currency": "CAD",
        "to_currency": "USD",
        "from_amount_minor": 10000,
        "to_amount_minor": 7132,
        "rate": "0.71315000",
        "expires_at": "2026-10-17T14:04:21Z",
        "created_at": "2026-10-17T14:03:21Z"
      }
    ],
    "next_cursor": null
  },
  "createFxQuote": {
    "id": "fxq_0ytgqy8qensnja8sz6tqg69166",
    "from_currency": "CAD",
    "to_currency": "USD",
    "from_amount_minor": 10000,
    "to_amount_minor": 7132,
    "rate": "0.71315000",
    "expires_at": "2026-10-17T14:04:21Z",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "createFxConversion": {
    "id": "je_bve7nfxeetkbstsfvqmvp4xjrr",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "type": "FX_CONVERSION",
    "description": "FX conversion CAD to USD at 0.71315000",
    "effective_at": "2026-10-17T14:03:40Z",
    "created_at": "2026-10-17T14:03:40Z",
    "postings": [
      {
        "account_id": "acct_h1wb7znbys5bbagmw80mb05qmr",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": 10000
      },
      {
        "account_id": "acct_bws47ej106d607wxkepzqs1wyq",
        "currency": "CAD",
        "layer": "POSTED",
        "amount_minor": -10000
      },
      {
        "account_id": "acct_bws47ej106d607wxkepzqs1wyq",
        "currency": "USD",
        "layer": "POSTED",
        "amount_minor": 7132
      },
      {
        "account_id": "acct_nzrafkmpsmvkq48bptr2jjkakv",
        "currency": "USD",
        "layer": "POSTED",
        "amount_minor": -7132
      }
    ],
    "fx": {
      "quote_id": "fxq_0ytgqy8qensnja8sz6tqg69166",
      "from_currency": "CAD",
      "to_currency": "USD",
      "rate": "0.71315000"
    },
    "metadata": {}
  },
  "listPaymentIntents": {
    "data": [
      {
        "id": "pi_12cn5n7129d5cck25fqxdzjrzw",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "amount_minor": 10000,
        "currency": "CAD",
        "description": "Order",
        "state": "succeeded",
        "payment_method": {
          "brand": "visa",
          "last4": "4242",
          "exp_month": 12,
          "exp_year": 2028
        },
        "processor_ref": "ch_9f2b71c4",
        "refunds": {
          "total_minor": 2500,
          "count": 1
        },
        "metadata": {
          "order_id": "1042"
        },
        "created_at": "2026-10-17T14:03:21Z",
        "updated_at": "2026-10-17T14:06:00Z"
      },
      {
        "id": "pi_asxwsxs1rajf9z0bwwdvf1a0fd",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "amount_minor": 4500,
        "currency": "USD",
        "state": "processing",
        "refunds": {
          "total_minor": 0,
          "count": 0
        },
        "metadata": {},
        "created_at": "2026-10-17T14:02:00Z",
        "updated_at": "2026-10-17T14:02:00Z"
      }
    ],
    "next_cursor": "cur_qdav2a6pq4h4ytym30vtmk85hc"
  },
  "createPaymentIntent": {
    "id": "pi_12cn5n7129d5cck25fqxdzjrzw",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "amount_minor": 10000,
    "currency": "CAD",
    "description": "Order",
    "state": "requires_payment_method",
    "refunds": {
      "total_minor": 0,
      "count": 0
    },
    "metadata": {
      "order_id": "1042"
    },
    "created_at": "2026-10-17T14:03:21Z",
    "updated_at": "2026-10-17T14:03:21Z"
  },
  "getPaymentIntent": {
    "id": "pi_12cn5n7129d5cck25fqxdzjrzw",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "amount_minor": 10000,
    "currency": "CAD",
    "description": "Order",
    "state": "succeeded",
    "payment_method": {
      "brand": "visa",
      "last4": "4242",
      "exp_month": 12,
      "exp_year": 2028
    },
    "processor_ref": "ch_9f2b71c4",
    "refunds": {
      "total_minor": 2500,
      "count": 1
    },
    "metadata": {
      "order_id": "1042"
    },
    "created_at": "2026-10-17T14:03:21Z",
    "updated_at": "2026-10-17T14:06:00Z"
  },
  "confirmPaymentIntent": {
    "id": "pi_12cn5n7129d5cck25fqxdzjrzw",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "amount_minor": 10000,
    "currency": "CAD",
    "state": "succeeded",
    "payment_method": {
      "brand": "visa",
      "last4": "4242",
      "exp_month": 12,
      "exp_year": 2028
    },
    "processor_ref": "ch_9f2b71c4",
    "refunds": {
      "total_minor": 0,
      "count": 0
    },
    "metadata": {},
    "created_at": "2026-10-17T14:03:21Z",
    "updated_at": "2026-10-17T14:03:24Z"
  },
  "cancelPaymentIntent": {
    "id": "pi_asxwsxs1rajf9z0bwwdvf1a0fd",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "amount_minor": 4500,
    "currency": "USD",
    "state": "canceled",
    "refunds": {
      "total_minor": 0,
      "count": 0
    },
    "metadata": {},
    "created_at": "2026-10-17T14:02:00Z",
    "updated_at": "2026-10-17T14:07:00Z"
  },
  "reviewPaymentIntent": {
    "id": "pi_12cn5n7129d5cck25fqxdzjrzw",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "amount_minor": 10000,
    "currency": "CAD",
    "state": "succeeded",
    "review_status": "approved",
    "payment_method": {
      "brand": "visa",
      "last4": "4242",
      "exp_month": 12,
      "exp_year": 2028
    },
    "processor_ref": "ch_9f2b71c4",
    "refunds": {
      "total_minor": 0,
      "count": 0
    },
    "metadata": {},
    "created_at": "2026-10-17T14:02:00Z",
    "updated_at": "2026-10-17T14:07:00Z"
  },
  "getPaymentIntentTimeline": {
    "payment_intent_id": "pi_12cn5n7129d5cck25fqxdzjrzw",
    "data": [
      {
        "type": "state_transition",
        "occurred_at": "2026-10-17T14:03:21Z",
        "summary": "requires_payment_method -> processing",
        "state_transition": {
          "from": "requires_payment_method",
          "to": "processing",
          "actor": "api",
          "reason": "Confirmation accepted"
        }
      },
      {
        "type": "processor_attempt",
        "occurred_at": "2026-10-17T14:03:22Z",
        "summary": "charge approved",
        "processor_attempt": {
          "attempt": 1,
          "processor_ref": "ch_9f2b71c4",
          "outcome": "approved",
          "latency_ms": 214
        }
      },
      {
        "type": "state_transition",
        "occurred_at": "2026-10-17T14:03:24Z",
        "summary": "processing -> succeeded",
        "state_transition": {
          "from": "processing",
          "to": "succeeded",
          "actor": "api",
          "reason": "Charge approved"
        }
      },
      {
        "type": "ledger_entry",
        "occurred_at": "2026-10-17T14:03:24Z",
        "summary": "PENDING capture entry posted",
        "entry_id": "je_tk70ze99cwj132w1jws193rpye"
      },
      {
        "type": "webhook_delivery",
        "occurred_at": "2026-10-17T14:03:25Z",
        "summary": "payment_intent.succeeded delivered",
        "webhook_delivery_id": "whd_fd31n3jj9tn9y15yf16869ps6d"
      }
    ],
    "next_cursor": null
  },
  "listRefunds": {
    "data": [
      {
        "id": "re_sv6zxrfv4em7dbpmgvzze8vmh9",
        "payment_intent": "pi_12cn5n7129d5cck25fqxdzjrzw",
        "amount_minor": 2500,
        "currency": "CAD",
        "status": "succeeded",
        "reason": "requested_by_customer",
        "entry_id": "je_wrryq78ck77vvncxg4xxvssyhv",
        "created_at": "2026-10-17T14:06:00Z"
      }
    ],
    "next_cursor": null
  },
  "createRefund": {
    "id": "re_sv6zxrfv4em7dbpmgvzze8vmh9",
    "payment_intent": "pi_12cn5n7129d5cck25fqxdzjrzw",
    "amount_minor": 2500,
    "currency": "CAD",
    "status": "succeeded",
    "reason": "requested_by_customer",
    "entry_id": "je_wrryq78ck77vvncxg4xxvssyhv",
    "created_at": "2026-10-17T14:06:00Z"
  },
  "getRefund": {
    "id": "re_sv6zxrfv4em7dbpmgvzze8vmh9",
    "payment_intent": "pi_12cn5n7129d5cck25fqxdzjrzw",
    "amount_minor": 2500,
    "currency": "CAD",
    "status": "succeeded",
    "reason": "requested_by_customer",
    "entry_id": "je_wrryq78ck77vvncxg4xxvssyhv",
    "created_at": "2026-10-17T14:06:00Z"
  },
  "getMerchantBalances": {
    "as_of": "2026-10-17T14:03:21Z",
    "data": [
      {
        "currency": "CAD",
        "pending_minor": 142500,
        "posted_minor": 125000,
        "available_minor": 125000
      },
      {
        "currency": "USD",
        "pending_minor": 0,
        "posted_minor": 7132,
        "available_minor": 7132
      }
    ]
  },
  "listPayouts": {
    "data": [
      {
        "id": "po_5yhdp2e08er1nvtq9r7eh79rsw",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "currency": "CAD",
        "amount_minor": 125000,
        "status": "paid",
        "payout_date": "2026-10-17",
        "processor_ref": "bank_7c41aa02",
        "entry_id": "je_cy6pqtxvqyzyy8pw0wj51zpjpq",
        "created_at": "2026-10-17T15:00:00Z",
        "paid_at": "2026-10-17T15:00:12Z"
      }
    ],
    "next_cursor": null
  },
  "createPayout": {
    "id": "po_5yhdp2e08er1nvtq9r7eh79rsw",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "currency": "CAD",
    "amount_minor": 125000,
    "status": "pending",
    "payout_date": "2026-10-17",
    "hold_id": "hl_mpejjah645t5cddvrtqav51936",
    "created_at": "2026-10-17T15:00:00Z"
  },
  "getPayout": {
    "id": "po_5yhdp2e08er1nvtq9r7eh79rsw",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "currency": "CAD",
    "amount_minor": 125000,
    "status": "paid",
    "payout_date": "2026-10-17",
    "processor_ref": "bank_7c41aa02",
    "entry_id": "je_cy6pqtxvqyzyy8pw0wj51zpjpq",
    "created_at": "2026-10-17T15:00:00Z",
    "paid_at": "2026-10-17T15:00:12Z"
  },
  "getPayoutPain001": "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pain.001.001.13\"><CstmrCdtTrfInitn/></Document>\n",
  "getPayoutSchedule": {
    "mode": "daily",
    "hour_utc": 6,
    "updated_at": "2026-10-16T09:12:00Z"
  },
  "updatePayoutSchedule": {
    "mode": "daily",
    "hour_utc": 6,
    "updated_at": "2026-10-17T14:03:21Z"
  },
  "listMoneyRequests": {
    "data": [
      {
        "id": "mr_3kq8w5z1t7v9x2c4b6n8m0p3rd",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "payer_handle": "payer@example.test",
        "amount_minor": 2500,
        "currency": "CAD",
        "memo": "Invoice 1042",
        "status": "accepted",
        "rail_ref": "rail_4c1d90aa",
        "entry_id": "je_tk70ze99cwj132w1jws193rpye",
        "expires_at": "2026-10-24T14:00:00Z",
        "resolved_at": "2026-10-17T14:05:00Z",
        "created_at": "2026-10-17T14:00:00Z",
        "updated_at": "2026-10-17T14:05:00Z"
      }
    ],
    "next_cursor": null
  },
  "createMoneyRequest": {
    "id": "mr_3kq8w5z1t7v9x2c4b6n8m0p3rd",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "payer_handle": "payer@example.test",
    "amount_minor": 2500,
    "currency": "CAD",
    "memo": "Invoice 1042",
    "status": "requested",
    "rail_ref": "rail_4c1d90aa",
    "expires_at": "2026-10-24T14:00:00Z",
    "created_at": "2026-10-17T14:00:00Z",
    "updated_at": "2026-10-17T14:00:00Z"
  },
  "getMoneyRequest": {
    "id": "mr_3kq8w5z1t7v9x2c4b6n8m0p3rd",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "payer_handle": "payer@example.test",
    "amount_minor": 2500,
    "currency": "CAD",
    "memo": "Invoice 1042",
    "status": "accepted",
    "rail_ref": "rail_4c1d90aa",
    "entry_id": "je_tk70ze99cwj132w1jws193rpye",
    "expires_at": "2026-10-24T14:00:00Z",
    "resolved_at": "2026-10-17T14:05:00Z",
    "created_at": "2026-10-17T14:00:00Z",
    "updated_at": "2026-10-17T14:05:00Z"
  },
  "cancelMoneyRequest": {
    "id": "mr_3kq8w5z1t7v9x2c4b6n8m0p3rd",
    "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "payer_handle": "payer@example.test",
    "amount_minor": 2500,
    "currency": "CAD",
    "memo": "Invoice 1042",
    "status": "cancelled",
    "rail_ref": "rail_4c1d90aa",
    "expires_at": "2026-10-24T14:00:00Z",
    "resolved_at": "2026-10-17T14:05:00Z",
    "created_at": "2026-10-17T14:00:00Z",
    "updated_at": "2026-10-17T14:05:00Z"
  },
  "getMoneyRequestPacs008": "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pacs.008.001.14\"><FIToFICstmrCdtTrf/></Document>\n",
  "listWebhookEndpoints": {
    "data": [
      {
        "id": "whe_m91a8v7tdct1g1h194mvjat20s",
        "url": "https://merchant.example.test/hooks/ledgerline",
        "enabled_events": [
          "payment_intent.succeeded",
          "payment_intent.failed",
          "refund.succeeded"
        ],
        "api_version": "2027-02-01",
        "status": "enabled",
        "created_at": "2026-10-17T14:03:21Z"
      }
    ],
    "next_cursor": null
  },
  "createWebhookEndpoint": {
    "id": "whe_m91a8v7tdct1g1h194mvjat20s",
    "url": "https://merchant.example.test/hooks/ledgerline",
    "enabled_events": [
      "payment_intent.succeeded",
      "payment_intent.failed",
      "refund.succeeded"
    ],
    "api_version": "2027-02-01",
    "status": "enabled",
    "secret": "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "getWebhookEndpoint": {
    "id": "whe_m91a8v7tdct1g1h194mvjat20s",
    "url": "https://merchant.example.test/hooks/ledgerline",
    "enabled_events": [
      "payment_intent.succeeded",
      "payment_intent.failed",
      "refund.succeeded"
    ],
    "api_version": "2027-02-01",
    "status": "enabled",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "updateWebhookEndpoint": {
    "id": "whe_m91a8v7tdct1g1h194mvjat20s",
    "url": "https://merchant.example.test/hooks/ledgerline",
    "enabled_events": [
      "payment_intent.succeeded",
      "payment_intent.failed",
      "refund.succeeded"
    ],
    "api_version": "2027-02-01",
    "status": "disabled",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "rotateWebhookEndpointSecret": {
    "id": "whe_m91a8v7tdct1g1h194mvjat20s",
    "url": "https://merchant.example.test/hooks/ledgerline",
    "enabled_events": [
      "payment_intent.succeeded",
      "payment_intent.failed",
      "refund.succeeded"
    ],
    "api_version": "2027-02-01",
    "status": "enabled",
    "secret": "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw",
    "previous_secret_expires_at": "2026-10-18T14:03:21Z",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "listWebhookEndpointDeliveries": {
    "data": [
      {
        "id": "whd_fd31n3jj9tn9y15yf16869ps6d",
        "endpoint_id": "whe_m91a8v7tdct1g1h194mvjat20s",
        "event_id": "evt_4wx8983kvvv31p3bjxq7zg9bgm",
        "type": "payment_intent.succeeded",
        "status": "succeeded",
        "attempt_count": 1,
        "created_at": "2026-10-17T14:03:25Z",
        "delivered_at": "2026-10-17T14:03:25Z",
        "attempts": [
          {
            "attempt": 1,
            "attempted_at": "2026-10-17T14:03:25Z",
            "status_code": 204,
            "latency_ms": 38
          }
        ]
      },
      {
        "id": "whd_ytq5grk2b5xgrdatr8dw2vf982",
        "endpoint_id": "whe_m91a8v7tdct1g1h194mvjat20s",
        "event_id": "evt_m7stgck9wg12qxjhj9kq3qgrt0",
        "type": "refund.succeeded",
        "status": "failed",
        "attempt_count": 2,
        "next_attempt_at": "2026-10-17T14:08:25Z",
        "created_at": "2026-10-17T14:03:25Z",
        "attempts": [
          {
            "attempt": 1,
            "attempted_at": "2026-10-17T14:03:25Z",
            "status_code": 500,
            "latency_ms": 120,
            "error": "server_error",
            "response_snippet": "Internal Server Error"
          },
          {
            "attempt": 2,
            "attempted_at": "2026-10-17T14:03:30Z",
            "error": "timeout",
            "latency_ms": 10000
          }
        ]
      }
    ],
    "next_cursor": null
  },
  "retryWebhookDelivery": {
    "id": "whd_ytq5grk2b5xgrdatr8dw2vf982",
    "endpoint_id": "whe_m91a8v7tdct1g1h194mvjat20s",
    "event_id": "evt_m7stgck9wg12qxjhj9kq3qgrt0",
    "type": "refund.succeeded",
    "status": "pending",
    "attempt_count": 2,
    "next_attempt_at": "2026-10-17T14:04:25Z",
    "created_at": "2026-10-17T14:03:25Z",
    "attempts": [
      {
        "attempt": 1,
        "attempted_at": "2026-10-17T14:03:25Z",
        "status_code": 500,
        "latency_ms": 120,
        "error": "server_error",
        "response_snippet": "Internal Server Error"
      },
      {
        "attempt": 2,
        "attempted_at": "2026-10-17T14:03:30Z",
        "error": "timeout",
        "latency_ms": 10000
      }
    ]
  },
  "listEvents": {
    "data": [
      {
        "id": "evt_4wx8983kvvv31p3bjxq7zg9bgm",
        "type": "payment_intent.succeeded",
        "api_version": "2027-02-01",
        "created": "2026-10-17T14:03:25Z",
        "data": {
          "object": {
            "id": "pi_12cn5n7129d5cck25fqxdzjrzw",
            "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
            "amount_minor": 10000,
            "currency": "CAD",
            "state": "succeeded",
            "refunds": {
              "total_minor": 0,
              "count": 0
            },
            "metadata": {},
            "created_at": "2026-10-17T14:03:21Z",
            "updated_at": "2026-10-17T14:03:24Z"
          }
        }
      }
    ],
    "next_cursor": null
  },
  "getEvent": {
    "id": "evt_4wx8983kvvv31p3bjxq7zg9bgm",
    "type": "payment_intent.succeeded",
    "api_version": "2027-02-01",
    "created": "2026-10-17T14:03:25Z",
    "data": {
      "object": {
        "id": "pi_12cn5n7129d5cck25fqxdzjrzw",
        "merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
        "amount_minor": 10000,
        "currency": "CAD",
        "state": "succeeded",
        "refunds": {
          "total_minor": 0,
          "count": 0
        },
        "metadata": {},
        "created_at": "2026-10-17T14:03:21Z",
        "updated_at": "2026-10-17T14:03:24Z"
      }
    }
  },
  "getRiskRules": {
    "version": "2026-12-24",
    "rules_yaml": "version: \"2026-12-24\"\nthresholds:\n  review: 50\n  block: 100\n"
  },
  "runRiskBacktest": {
    "evaluated": 1200,
    "changed": 37,
    "by_action": {
      "ALLOW": 1105,
      "REVIEW": 58,
      "BLOCK": 37
    },
    "precision": 0.91,
    "recall": 0.84
  },
  "listReconciliationRuns": {
    "data": [
      {
        "id": "rr_5rzxkm8x1rs38251nw2eewgsc8",
        "settlement_date": "2026-10-16",
        "status": "completed",
        "started_at": "2026-10-17T06:00:00Z",
        "completed_at": "2026-10-17T06:00:02Z",
        "matched_count": 24,
        "breaks_count": 3,
        "breaks_by_type": {
          "missing_in_ledger": 1,
          "missing_in_settlement": 0,
          "duplicate": 1,
          "amount_mismatch": 1,
          "total": 3
        }
      }
    ],
    "next_cursor": null
  },
  "createReconciliationRun": {
    "id": "rr_5rzxkm8x1rs38251nw2eewgsc8",
    "settlement_date": "2026-10-16",
    "status": "completed",
    "started_at": "2026-10-17T06:00:00Z",
    "completed_at": "2026-10-17T06:00:02Z",
    "matched_count": 24,
    "breaks_count": 3,
    "breaks_by_type": {
      "missing_in_ledger": 1,
      "missing_in_settlement": 0,
      "duplicate": 1,
      "amount_mismatch": 1,
      "total": 3
    }
  },
  "getReconciliationRun": {
    "id": "rr_5rzxkm8x1rs38251nw2eewgsc8",
    "settlement_date": "2026-10-16",
    "status": "completed",
    "started_at": "2026-10-17T06:00:00Z",
    "completed_at": "2026-10-17T06:00:02Z",
    "matched_count": 24,
    "breaks_count": 3,
    "breaks_by_type": {
      "missing_in_ledger": 1,
      "missing_in_settlement": 0,
      "duplicate": 1,
      "amount_mismatch": 1,
      "total": 3
    }
  },
  "listReconciliationBreaks": {
    "data": [
      {
        "id": "brk_4wd8xk2nqv7t1mz6bp3cy5rs9a",
        "run_id": "rr_5rzxkm8x1rs38251nw2eewgsc8",
        "type": "AMOUNT_MISMATCH",
        "record_type": "CHARGE",
        "processor_ref": "ch_9f2b71c4",
        "idempotency_key": "pi_12cn5n7129d5cck25fqxdzjrzw:attempt_1",
        "ledgerline_object_id": "pi_12cn5n7129d5cck25fqxdzjrzw",
        "currency": "CAD",
        "settlement_gross_minor": 9900,
        "ledger_gross_minor": 10000,
        "detail": "Settlement gross is 100 minor units below the ledger amount.",
        "entry_id": "je_tk70ze99cwj132w1jws193rpye"
      }
    ],
    "next_cursor": null
  },
  "getReconciliationBreaksCsv": "break_type,settlement_date,record_type,processor_ref,idempotency_key,ledgerline_object_id,currency,gross_minor,processor_fee_minor,net_minor,occurred_at\nAMOUNT_MISMATCH,2026-10-16,CHARGE,ch_9f2b71c4,pi_12cn5n7129d5cck25fqxdzjrzw:attempt_1,pi_12cn5n7129d5cck25fqxdzjrzw,CAD,9900,400,9500,2026-10-16T19:44:02Z\n",
  "listApiKeys": {
    "data": [
      {
        "id": "key_ktjege60dbvv6qrjeqjc9r2tkx",
        "name": "Production server",
        "display_prefix": "sk_test_9fK2",
        "status": "active",
        "default_api_version": "2027-02-01",
        "last_used_at": "2026-10-17T13:58:00Z",
        "created_at": "2026-10-17T14:03:21Z"
      }
    ],
    "next_cursor": null
  },
  "createApiKey": {
    "id": "key_ktjege60dbvv6qrjeqjc9r2tkx",
    "name": "Production server",
    "display_prefix": "sk_test_9fK2",
    "status": "active",
    "default_api_version": "2027-02-01",
    "secret": "sk_test_9fK2mQ7vR4tY1pL8nB3xC6zA5sD0fG7h",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "rollApiKey": {
    "id": "key_ktjege60dbvv6qrjeqjc9r2tkx",
    "name": "Production server",
    "display_prefix": "sk_test_3wQ8",
    "status": "active",
    "default_api_version": "2027-02-01",
    "secret": "sk_test_3wQ8eR5tY2uI9oP6aS3dF0gH7jK4lZ1x",
    "rolled_at": "2026-10-17T14:10:00Z",
    "created_at": "2026-10-17T14:03:21Z"
  },
  "revokeApiKey": {
    "id": "key_pdgtby01k8ejkffqkpdwdv9w7b",
    "name": "Old laptop",
    "display_prefix": "sk_test_6pM4",
    "status": "revoked",
    "default_api_version": "2026-11-01",
    "created_at": "2026-10-01T09:00:00Z",
    "revoked_at": "2026-10-17T14:11:00Z"
  },
  "login": {
    "user": {
      "id": "usr_ybff16jp42x584mz6qap0dnf8d",
      "email": "demo@ledgerline.test",
      "name": "Demo Merchant",
      "role": "owner",
      "created_at": "2026-10-01T09:00:00Z"
    },
    "merchant": {
      "id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
      "name": "Ledgerline Demo",
      "fee_bps": 290,
      "fixed_fee_minor": 30,
      "default_api_version": "2027-02-01",
      "created_at": "2026-10-01T09:00:00Z"
    },
    "csrf_token": "4xC7qJ2mNp9sTzV1",
    "demo_mode": false
  },
  "getCurrentSession": {
    "user": {
      "id": "usr_ybff16jp42x584mz6qap0dnf8d",
      "email": "demo@ledgerline.test",
      "name": "Demo Merchant",
      "role": "owner",
      "created_at": "2026-10-01T09:00:00Z"
    },
    "merchant": {
      "id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
      "name": "Ledgerline Demo",
      "fee_bps": 290,
      "fixed_fee_minor": 30,
      "default_api_version": "2027-02-01",
      "created_at": "2026-10-01T09:00:00Z"
    },
    "csrf_token": "4xC7qJ2mNp9sTzV1",
    "demo_mode": false
  },
  "getSimClock": {
    "now": "2026-10-18T14:03:21Z",
    "demo_mode": true
  },
  "advanceSimClock": {
    "now": "2026-10-18T14:03:21Z",
    "advanced_seconds": 86400,
    "demo_mode": true
  },
  "runSimSettlement": {
    "settlement_date": "2026-10-17",
    "records_written": 7
  },
  "getSimFaults": {
    "decline_rate": 0.05,
    "timeout_rate": 0.02,
    "error_rate": 0.01,
    "latency_p50_ms": 120,
    "latency_p99_ms": 900,
    "settlement_drop_rate": 0,
    "settlement_duplicate_rate": 0,
    "settlement_amount_skew_minor": 0,
    "settlement_phantom_count": 0,
    "payout_failure_rate": 0,
    "seed": 20261017
  },
  "updateSimFaults": {
    "decline_rate": 0.2,
    "timeout_rate": 0.1,
    "error_rate": 0.05,
    "latency_p50_ms": 200,
    "latency_p99_ms": 1500,
    "settlement_drop_rate": 0,
    "settlement_duplicate_rate": 0,
    "settlement_amount_skew_minor": 0,
    "settlement_phantom_count": 0,
    "payout_failure_rate": 0,
    "seed": 20261017
  },
  "acceptSimRailRequest": {
    "money_request_id": "mr_3kq8w5z1t7v9x2c4b6n8m0p3rd",
    "rail_ref": "rail_4c1d90aa",
    "status": "accepted"
  },
  "declineSimRailRequest": {
    "money_request_id": "mr_3kq8w5z1t7v9x2c4b6n8m0p3rd",
    "rail_ref": "rail_4c1d90aa",
    "status": "declined",
    "decline_code": "payer_declined"
  },
  "resetDemoData": {
    "merchant_id": "mch_7c0t1q2h9f4s6x8m3v5b7n1p2z",
    "previous_merchant_id": "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    "email": "demo@ledgerline.test",
    "seeded_payment_intents": 4
  }
};

function json(value: unknown) {
  return HttpResponse.json(value as Record<string, unknown>);
}

/**
 * One handler per operation, answering with the contract's own example. Hand-written handlers
 * registered before these take precedence; anything unmocked falls through to the network.
 */
export const specHandlers: HttpHandler[] = [
  http.get("/v1/ledger/accounts", () => json(specExamples.listLedgerAccounts)),
  http.post("/v1/ledger/accounts", () => json(specExamples.createLedgerAccount)),
  http.get("/v1/ledger/accounts/:id", () => json(specExamples.getLedgerAccount)),
  http.get("/v1/ledger/accounts/:id/balances", () => json(specExamples.getLedgerAccountBalances)),
  http.get("/v1/ledger/entries", () => json(specExamples.listJournalEntries)),
  http.post("/v1/ledger/entries", () => json(specExamples.createJournalEntry)),
  http.get("/v1/ledger/entries/:id", () => json(specExamples.getJournalEntry)),
  http.post("/v1/ledger/entries/:id/reverse", () => json(specExamples.reverseJournalEntry)),
  http.post("/v1/ledger/transfers", () => json(specExamples.createTransfer)),
  http.get("/v1/ledger/holds", () => json(specExamples.listHolds)),
  http.post("/v1/ledger/holds", () => json(specExamples.createHold)),
  http.get("/v1/ledger/holds/:id", () => json(specExamples.getHold)),
  http.post("/v1/ledger/holds/:id/release", () => json(specExamples.releaseHold)),
  http.post("/v1/ledger/holds/:id/capture", () => json(specExamples.captureHold)),
  http.get("/v1/ledger/trial_balance", () => json(specExamples.getTrialBalance)),
  http.get("/v1/ledger/integrity", () => json(specExamples.getLedgerIntegrity)),
  http.get("/v1/reports/daily_summary", () => json(specExamples.getDailySummary)),
  http.get("/v1/read_models/status", () => json(specExamples.getReadModelStatus)),
  http.get("/v1/fx/quotes", () => json(specExamples.listFxQuotes)),
  http.post("/v1/fx/quotes", () => json(specExamples.createFxQuote)),
  http.post("/v1/fx/conversions", () => json(specExamples.createFxConversion)),
  http.get("/v1/payment_intents", () => json(specExamples.listPaymentIntents)),
  http.post("/v1/payment_intents", () => json(specExamples.createPaymentIntent)),
  http.get("/v1/payment_intents/:id", () => json(specExamples.getPaymentIntent)),
  http.post("/v1/payment_intents/:id/confirm", () => json(specExamples.confirmPaymentIntent)),
  http.post("/v1/payment_intents/:id/cancel", () => json(specExamples.cancelPaymentIntent)),
  http.post("/v1/payment_intents/:id/review", () => json(specExamples.reviewPaymentIntent)),
  http.get("/v1/payment_intents/:id/timeline", () => json(specExamples.getPaymentIntentTimeline)),
  http.get("/v1/refunds", () => json(specExamples.listRefunds)),
  http.post("/v1/refunds", () => json(specExamples.createRefund)),
  http.get("/v1/refunds/:id", () => json(specExamples.getRefund)),
  http.get("/v1/balances", () => json(specExamples.getMerchantBalances)),
  http.get("/v1/payouts", () => json(specExamples.listPayouts)),
  http.post("/v1/payouts", () => json(specExamples.createPayout)),
  http.get("/v1/payouts/:id", () => json(specExamples.getPayout)),
  http.get("/v1/payouts/:id/pain001", () =>
    new HttpResponse(String(specExamples.getPayoutPain001), { status: 200, headers: { "content-type": "application/xml" } }),
  ),
  http.get("/v1/payout_schedule", () => json(specExamples.getPayoutSchedule)),
  http.put("/v1/payout_schedule", () => json(specExamples.updatePayoutSchedule)),
  http.get("/v1/money_requests", () => json(specExamples.listMoneyRequests)),
  http.post("/v1/money_requests", () => json(specExamples.createMoneyRequest)),
  http.get("/v1/money_requests/:id", () => json(specExamples.getMoneyRequest)),
  http.post("/v1/money_requests/:id/cancel", () => json(specExamples.cancelMoneyRequest)),
  http.get("/v1/money_requests/:id/pacs008", () =>
    new HttpResponse(String(specExamples.getMoneyRequestPacs008), { status: 200, headers: { "content-type": "application/xml" } }),
  ),
  http.get("/v1/webhook_endpoints", () => json(specExamples.listWebhookEndpoints)),
  http.post("/v1/webhook_endpoints", () => json(specExamples.createWebhookEndpoint)),
  http.get("/v1/webhook_endpoints/:id", () => json(specExamples.getWebhookEndpoint)),
  http.patch("/v1/webhook_endpoints/:id", () => json(specExamples.updateWebhookEndpoint)),
  http.post("/v1/webhook_endpoints/:id/rotate_secret", () => json(specExamples.rotateWebhookEndpointSecret)),
  http.get("/v1/webhook_endpoints/:id/deliveries", () => json(specExamples.listWebhookEndpointDeliveries)),
  http.post("/v1/webhook_deliveries/:id/retry", () => json(specExamples.retryWebhookDelivery)),
  http.get("/v1/events", () => json(specExamples.listEvents)),
  http.get("/v1/events/:id", () => json(specExamples.getEvent)),
  http.get("/v1/risk/rules", () => json(specExamples.getRiskRules)),
  http.post("/v1/risk/backtest", () => json(specExamples.runRiskBacktest)),
  http.get("/v1/reconciliation/runs", () => json(specExamples.listReconciliationRuns)),
  http.post("/v1/reconciliation/runs", () => json(specExamples.createReconciliationRun)),
  http.get("/v1/reconciliation/runs/:id", () => json(specExamples.getReconciliationRun)),
  http.get("/v1/reconciliation/runs/:id/breaks", () => json(specExamples.listReconciliationBreaks)),
  http.get("/v1/reconciliation/runs/:id/breaks.csv", () =>
    new HttpResponse(String(specExamples.getReconciliationBreaksCsv), { status: 200, headers: { "content-type": "text/csv" } }),
  ),
  http.get("/v1/api_keys", () => json(specExamples.listApiKeys)),
  http.post("/v1/api_keys", () => json(specExamples.createApiKey)),
  http.post("/v1/api_keys/:id/roll", () => json(specExamples.rollApiKey)),
  http.post("/v1/api_keys/:id/revoke", () => json(specExamples.revokeApiKey)),
  http.post("/auth/login", () => json(specExamples.login)),
  http.post("/auth/logout", () => new HttpResponse(null, { status: 204 })),
  http.get("/auth/me", () => json(specExamples.getCurrentSession)),
  http.get("/sim-control/clock", () => json(specExamples.getSimClock)),
  http.post("/sim-control/clock/advance", () => json(specExamples.advanceSimClock)),
  http.post("/sim-control/settlement/run", () => json(specExamples.runSimSettlement)),
  http.get("/sim-control/faults", () => json(specExamples.getSimFaults)),
  http.put("/sim-control/faults", () => json(specExamples.updateSimFaults)),
  http.post("/sim-control/rail/requests/:id/accept", () => json(specExamples.acceptSimRailRequest)),
  http.post("/sim-control/rail/requests/:id/decline", () => json(specExamples.declineSimRailRequest)),
  http.post("/sim-control/demo/reset", () => json(specExamples.resetDemoData)),
];
