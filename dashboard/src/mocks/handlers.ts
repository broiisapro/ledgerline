import { http, HttpResponse } from "msw";

import type { components } from "../api/schema";
import { specExamples, specHandlers } from "./handlers.generated";

export type PaymentIntent = components["schemas"]["PaymentIntent"];
export type PaymentIntentTimeline = components["schemas"]["PaymentIntentTimeline"];
export type Problem = components["schemas"]["Problem"];
export type TimelineItem = components["schemas"]["TimelineItem"];
export type Account = components["schemas"]["Account"];
export type ApiKey = components["schemas"]["ApiKey"];
export type Balances = components["schemas"]["Balances"];
export type JournalEntry = components["schemas"]["JournalEntry"];
export type MerchantBalances = components["schemas"]["MerchantBalances"];
export type Payout = components["schemas"]["Payout"];
export type PayoutSchedule = components["schemas"]["PayoutSchedule"];
export type ReconciliationBreak = components["schemas"]["ReconciliationBreak"];
export type ReconciliationRun = components["schemas"]["ReconciliationRun"];
export type WebhookDelivery = components["schemas"]["WebhookDelivery"];
export type WebhookEndpoint = components["schemas"]["WebhookEndpoint"];
type PaymentIntentState = components["schemas"]["PaymentIntentState"];

/** Credentials the login screen hints at and the compose seed uses. */
const DEMO_EMAIL = "demo@ledgerline.test";
const DEMO_PASSWORD = "demo-password";

/** The client asks for small pages so the pagination control is exercised against the mocks. */
export const MOCK_DEFAULT_LIMIT = 10;

export function problem(status: number, code: Problem["code"], detail: string): Problem {
  return {
    type: `https://ledgerline.test/problems/${code}`,
    title: code.replace(/_/g, " ").replace(/^\w/, (character) => character.toUpperCase()),
    status,
    code,
    detail,
    request_id: "req_mock",
  };
}

/**
 * The contract's session example with the dashboard's mock values: the CSRF token from
 * `GET /auth/me` (decision K14) and the `demo_mode` flag that gates the simulator console
 * (FR-1.29). The mocks always sign in as a demo merchant, so the console is visible in tests.
 */
const demoSession: components["schemas"]["Session"] = {
  ...(specExamples.getCurrentSession as components["schemas"]["Session"]),
  csrf_token: "csrf_mock_9y2m4vq7xk1p",
  demo_mode: true,
};

let session: components["schemas"]["Session"] | null = null;

const MOCK_ENDPOINT_ID = "whe_01jq8m5a7r2e4w6y8s0g3f5c9z";
export const MOCK_ENDPOINT_SECRET = "whsec_mock_endpoint_0000000000000000";
export const MOCK_API_KEY_ID = "key_01jq8m5a7r2e4w6y8s0g3f5c9z";
export const MOCK_API_KEY_SECRET = "sk_test_mock_0000000000000000000";

const SIM_CLOCK_BASE_MS = Date.parse("2026-10-17T14:03:21Z");

function seedSimFaults(): components["schemas"]["FaultInjection"] {
  return (specExamples.getSimFaults as components["schemas"]["FaultInjection"]) ?? {
    decline_rate: 0.05,
    timeout_rate: 0.02,
    error_rate: 0.01,
    latency_p50_ms: 120,
    latency_p99_ms: 900,
    settlement_drop_rate: 0,
    settlement_duplicate_rate: 0,
    settlement_amount_skew_minor: 0,
    seed: 20261017,
  };
}

function seedWebhookEndpoints(): WebhookEndpoint[] {
  return (specExamples.listWebhookEndpoints as { data: WebhookEndpoint[] }).data.map((endpoint) => ({
    ...endpoint,
  }));
}

function seedWebhookDeliveries(): WebhookDelivery[] {
  return (specExamples.listWebhookEndpointDeliveries as { data: WebhookDelivery[] }).data.map((delivery) => ({
    ...delivery,
  }));
}

function seedApiKeys(): ApiKey[] {
  const listed = (specExamples.listApiKeys as { data: ApiKey[] }).data.map((key) => ({ ...key }));
  const revoked = specExamples.revokeApiKey as ApiKey;
  return [...listed, { ...revoked }];
}

let webhookEndpoints = seedWebhookEndpoints();
let webhookDeliveries = seedWebhookDeliveries();
let apiKeys = seedApiKeys();

/** Responses never carry a secret unless the operation is create or roll. */
function withoutSecret<T extends { secret?: string }>(value: T): Omit<T, "secret"> {
  const copy: T = { ...value };
  delete copy.secret;
  return copy;
}

/** Signed-out state and fresh mutable collections; tests call this in `afterEach`. */
export function resetMockState(): void {
  session = null;
  webhookEndpoints = seedWebhookEndpoints();
  webhookDeliveries = seedWebhookDeliveries();
  apiKeys = seedApiKeys();
  payoutSchedule = seedPayoutSchedule();
  simClockMs = SIM_CLOCK_BASE_MS;
  simFaults = seedSimFaults();
  mockIntentCounter = 0;
  mockRunCounter = 0;
  mockIntents.clear();
  reconciliationRuns = seedReconciliationRuns();
}

/** Marks the mock session as signed in without exercising the form. */
export function signInMockSession(): void {
  session = demoSession;
}

/**
 * The payments list served by the mock: the contract's own example rows plus synthesized rows so
 * the cursor pagination and the status/currency filters have something to page and filter. The
 * shapes are the generated `PaymentIntent` type, so a contract change breaks this file at
 * typecheck time.
 */
function seedPaymentIntents(): PaymentIntent[] {
  const example = specExamples.listPaymentIntents as { data: PaymentIntent[]; next_cursor: string | null };
  const shared = {
    merchant_id: example.data[0]?.merchant_id ?? "mch_v6ptrh4c51w9y14ybax0hxdgzg",
    metadata: {},
  };
  const extra: PaymentIntent[] = [
    {
      ...shared,
      id: "pi_m7stgck9wg12qxjhj9kq3qgrt0",
      amount_minor: 1599,
      currency: "CAD",
      description: "Order #1043",
      state: "succeeded",
      processor_ref: "ch_1a77c204",
      refunds: { total_minor: 0, count: 0 },
      created_at: "2026-10-16T18:22:10Z",
      updated_at: "2026-10-16T18:22:12Z",
    },
    {
      ...shared,
      id: "pi_gqjynq1k05j6qnnren7z29yr4b",
      amount_minor: 800,
      currency: "USD",
      state: "failed",
      failure_code: "card_declined",
      refunds: { total_minor: 0, count: 0 },
      created_at: "2026-10-16T15:05:44Z",
      updated_at: "2026-10-16T15:05:47Z",
    },
    {
      ...shared,
      id: "pi_4hb5n45x6xyrmm60dcyg3tz5n6",
      amount_minor: 250000,
      currency: "CAD",
      description: "Invoice 2026-101",
      state: "requires_payment_method",
      refunds: { total_minor: 0, count: 0 },
      created_at: "2026-10-15T09:41:02Z",
      updated_at: "2026-10-15T09:41:02Z",
    },
    {
      ...shared,
      id: "pi_4wx8983kvvv31p3bjxq7zg9bgm",
      amount_minor: 3200,
      currency: "EUR",
      state: "canceled",
      refunds: { total_minor: 0, count: 0 },
      created_at: "2026-10-14T20:12:59Z",
      updated_at: "2026-10-14T20:20:00Z",
    },
    {
      ...shared,
      id: "pi_01jq8m5a7r2e4w6y8s0g3f5c9z",
      amount_minor: 12500,
      currency: "JPY",
      description: "Test of the zero-decimal currency path",
      state: "processing",
      refunds: { total_minor: 0, count: 0 },
      created_at: "2026-10-13T11:00:00Z",
      updated_at: "2026-10-13T11:00:00Z",
    },
    {
      ...shared,
      id: "pi_tk70ze99cwj132w1jws193rpye",
      amount_minor: 999,
      currency: "USD",
      description: "Subscription renewal",
      state: "succeeded",
      processor_ref: "ch_5c31d918",
      refunds: { total_minor: 999, count: 1 },
      created_at: "2026-10-12T08:15:00Z",
      updated_at: "2026-10-12T08:20:00Z",
    },
    {
      ...shared,
      id: "pi_cy6pqtxvqyzyy8pw0wj51zpjpq",
      amount_minor: 145000,
      currency: "CAD",
      state: "partially_refunded",
      processor_ref: "ch_77aa21f3",
      refunds: { total_minor: 45000, count: 1 },
      created_at: "2026-10-11T19:30:12Z",
      updated_at: "2026-10-12T10:02:00Z",
    },
    {
      ...shared,
      id: "pi_bve7nfxeetkbstsfvqmvp4xjrr",
      amount_minor: 6200,
      currency: "CAD",
      description: "Order #1039",
      state: "disputed",
      refunds: { total_minor: 0, count: 0 },
      created_at: "2026-10-10T13:55:41Z",
      updated_at: "2026-10-13T09:00:00Z",
    },
    {
      ...shared,
      id: "pi_wrryq78ck77vvncxg4xxvssyhv",
      amount_minor: 780,
      currency: "EUR",
      state: "refunded",
      processor_ref: "ch_1f8e0b45",
      refunds: { total_minor: 780, count: 1 },
      created_at: "2026-10-09T07:20:05Z",
      updated_at: "2026-10-10T07:21:00Z",
    },
    {
      ...shared,
      id: "pi_x5ey3x2r1vxpf1drv6v6aftnx4",
      amount_minor: 88000,
      currency: "JPY",
      state: "succeeded",
      processor_ref: "ch_90bb7d16",
      refunds: { total_minor: 0, count: 0 },
      created_at: "2026-10-08T22:44:18Z",
      updated_at: "2026-10-08T22:44:20Z",
    },
  ];
  return [...example.data, ...extra].sort((a, b) => b.created_at.localeCompare(a.created_at));
}

const paymentIntents = seedPaymentIntents();

const EXAMPLE_REFUND_ID = "re_sv6zxrfv4em7dbpmgvzze8vmh9";

/**
 * The timeline served by the mock: the contract's own example items plus a refund and a dispute,
 * so every `TimelineItem` type the page renders is exercisable. The refund's id and the ledger
 * entry's id are the ones the contract's `getRefund` and `getJournalEntry` examples use, so the
 * follow-up fetches the page makes resolve against the generated handlers.
 */
function seedTimeline(intentId: string): PaymentIntentTimeline {
  const example = specExamples.getPaymentIntentTimeline as PaymentIntentTimeline;
  const extra: TimelineItem[] = [
    {
      type: "state_transition",
      occurred_at: "2026-10-17T14:06:00Z",
      summary: "succeeded -> partially_refunded",
      state_transition: {
        from: "succeeded",
        to: "partially_refunded",
        actor: "dashboard",
        reason: "Refund accepted",
      },
    },
    {
      type: "refund",
      occurred_at: "2026-10-17T14:06:00Z",
      summary: "Refund of $25.00 requested by the customer",
      refund_id: EXAMPLE_REFUND_ID,
    },
    {
      type: "dispute",
      occurred_at: "2026-10-17T14:10:00Z",
      summary: "Dispute opened by the cardholder",
    },
  ];
  return {
    payment_intent_id: intentId,
    data: [...example.data, ...extra].sort((a, b) => a.occurred_at.localeCompare(b.occurred_at)),
    next_cursor: null,
  };
}

const exampleIntent = specExamples.getPaymentIntent as PaymentIntent;

const MERCHANT_ID = "mch_v6ptrh4c51w9y14ybax0hxdgzg";
const ACCOUNT_CREATED_AT = "2026-10-01T09:00:00Z";

function ledgerAccount(
  id: string,
  currency: "CAD" | "USD" | "EUR" | "JPY",
  type: Account["type"],
  normal_side: Account["normal_side"],
  name: string,
): Account {
  return {
    id,
    merchant_id: MERCHANT_ID,
    type,
    normal_side,
    currency,
    name,
    overdraft_limit_minor: 0,
    metadata: {},
    created_at: ACCOUNT_CREATED_AT,
  };
}

/**
 * The mock chart of accounts: the contract's two CAD examples first (the timeline and postings
 * mocks reference them), then enough rows to exercise the accounts table's cursor pagination.
 */
const ledgerAccounts: Account[] = [
  ledgerAccount("acct_h1wb7znbys5bbagmw80mb05qmr", "CAD", "LIABILITY", "credit", "merchant_balance"),
  ledgerAccount("acct_nzrafkmpsmvkq48bptr2jjkakv", "CAD", "ASSET", "debit", "processor_receivable"),
  ledgerAccount("acct_9t3k7w2p5v8z1m4q6n0r3b7d2s", "CAD", "REVENUE", "credit", "fee_revenue"),
  ledgerAccount("acct_4d8g2j6m9q3t7w1z5c0f8h2k6r", "CAD", "EXPENSE", "debit", "processor_cost"),
  ledgerAccount("acct_7x1v4b8n2m6q0w3e9r5t1y7c4s", "CAD", "ASSET", "debit", "payout_clearing"),
  ledgerAccount("acct_2s6d9g3j7m1p5t8w2z6c0f4h8k", "CAD", "ASSET", "debit", "fx_position"),
  ledgerAccount("acct_5f9h3k7n1q5t9w3z7c1f5j9m3p", "CAD", "EQUITY", "credit", "platform_equity"),
  ledgerAccount("acct_8k2n6q0t4w8z2c6f0j4m8p2s6v", "USD", "LIABILITY", "credit", "merchant_balance"),
  ledgerAccount("acct_3m7p1s5v9y3b7e1h5k9n3q7t1w", "USD", "ASSET", "debit", "processor_receivable"),
  ledgerAccount("acct_6q0t4w8z2c6f0j4m8p2s6v0y4b", "USD", "REVENUE", "credit", "fee_revenue"),
  ledgerAccount("acct_1w5z9c3f7j1m5p9s3v7y1b5e9h", "JPY", "LIABILITY", "credit", "merchant_balance"),
  ledgerAccount("acct_9c3f7j1m5p9s3v7y1b5e9h3k7n", "JPY", "ASSET", "debit", "processor_receivable"),
];

const ACCOUNT_BALANCES: Record<string, { posted: number; pending: number; available: number }> = {
  acct_h1wb7znbys5bbagmw80mb05qmr: { posted: 125000, pending: 142500, available: 125000 },
  acct_nzrafkmpsmvkq48bptr2jjkakv: { posted: 143500, pending: 143500, available: 143500 },
  acct_9t3k7w2p5v8z1m4q6n0r3b7d2s: { posted: 3500, pending: 3500, available: 3500 },
  acct_4d8g2j6m9q3t7w1z5c0f8h2k6r: { posted: 1200, pending: 1200, available: 1200 },
  acct_7x1v4b8n2m6q0w3e9r5t1y7c4s: { posted: 0, pending: 0, available: 0 },
  acct_2s6d9g3j7m1p5t8w2z6c0f4h8k: { posted: 0, pending: 0, available: 0 },
  acct_5f9h3k7n1q5t9w3z7c1f5j9m3p: { posted: -126000, pending: -126000, available: -126000 },
  acct_8k2n6q0t4w8z2c6f0j4m8p2s6v: { posted: 7132, pending: 7132, available: 7132 },
  acct_3m7p1s5v9y3b7e1h5k9n3q7t1w: { posted: 7132, pending: 7132, available: 7132 },
  acct_6q0t4w8z2c6f0j4m8p2s6v0y4b: { posted: 352, pending: 352, available: 352 },
  acct_1w5z9c3f7j1m5p9s3v7y1b5e9h: { posted: 88000, pending: 88000, available: 88000 },
  acct_9c3f7j1m5p9s3v7y1b5e9h3k7n: { posted: 88000, pending: 88000, available: 88000 },
};

/** Current mock ledger entries, newest first; the transfer is the contract's referenced example. */
const ledgerEntries: JournalEntry[] = [
  {
    id: "je_nb3w6y9c2f5h8k1m4p7s0v3y6b",
    merchant_id: MERCHANT_ID,
    type: "PAYMENT_CAPTURE",
    description: "PENDING capture for payment intent",
    effective_at: "2026-10-17T15:00:00Z",
    created_at: "2026-10-17T15:00:00Z",
    postings: [
      { account_id: "acct_nzrafkmpsmvkq48bptr2jjkakv", currency: "CAD", layer: "PENDING", amount_minor: 17500 },
      { account_id: "acct_h1wb7znbys5bbagmw80mb05qmr", currency: "CAD", layer: "PENDING", amount_minor: -17500 },
    ],
    metadata: {},
  },
  {
    id: "je_tk70ze99cwj132w1jws193rpye",
    merchant_id: MERCHANT_ID,
    type: "TRANSFER",
    description: "Move 10.00 CAD from receivable to merchant balance",
    effective_at: "2026-10-17T14:03:21Z",
    created_at: "2026-10-17T14:03:21Z",
    postings: [
      { account_id: "acct_nzrafkmpsmvkq48bptr2jjkakv", currency: "CAD", layer: "POSTED", amount_minor: 1000 },
      { account_id: "acct_h1wb7znbys5bbagmw80mb05qmr", currency: "CAD", layer: "POSTED", amount_minor: -1000 },
    ],
    metadata: {},
  },
  {
    id: "je_qd2t5w8z1c4f7j0m3p6s9v2y5b",
    merchant_id: MERCHANT_ID,
    type: "REFUND",
    description: "Refund of 25.00 CAD",
    effective_at: "2026-10-16T09:30:00Z",
    created_at: "2026-10-16T09:30:00Z",
    postings: [
      { account_id: "acct_h1wb7znbys5bbagmw80mb05qmr", currency: "CAD", layer: "POSTED", amount_minor: 2500 },
      { account_id: "acct_nzrafkmpsmvkq48bptr2jjkakv", currency: "CAD", layer: "POSTED", amount_minor: -2500 },
    ],
    metadata: {},
  },
];

const MERCHANT_BALANCES: MerchantBalances = {
  as_of: "2026-10-17T14:03:21Z",
  data: [
    { currency: "CAD", pending_minor: 142500, posted_minor: 125000, available_minor: 125000 },
    { currency: "USD", pending_minor: 7132, posted_minor: 7132, available_minor: 7132 },
    { currency: "JPY", pending_minor: 88000, posted_minor: 88000, available_minor: 88000 },
  ],
};

/** Payouts: the contract's example plus synthesized rows so the filters and statuses have range. */
function seedPayouts(): Payout[] {
  const example = (specExamples.listPayouts as { data: Payout[] }).data;
  const extra: Payout[] = [
    {
      id: "po_2k5n8q1t4w7z0c3f6j9m2p5s8v",
      merchant_id: MERCHANT_ID,
      currency: "CAD",
      amount_minor: 50000,
      status: "pending",
      payout_date: "2026-10-18",
      hold_id: "hl_mpejjah645t5cddvrtqav51936",
      created_at: "2026-10-17T15:00:00Z",
    },
    {
      id: "po_7s0v3y6b9e2h5k8n1q4t7w0z3c",
      merchant_id: MERCHANT_ID,
      currency: "USD",
      amount_minor: 7132,
      status: "in_transit",
      payout_date: "2026-10-17",
      processor_ref: "bank_31bd90e4",
      created_at: "2026-10-16T15:00:00Z",
    },
    {
      id: "po_3w6z9c2f5j8m1p4s7v0y3b6e9h",
      merchant_id: MERCHANT_ID,
      currency: "EUR",
      amount_minor: 3200,
      status: "failed",
      payout_date: "2026-10-15",
      failure_code: "bank_rejected",
      created_at: "2026-10-14T15:00:00Z",
    },
    {
      id: "po_8e1h4k7n0q3t6w9z2c5f8j1m4p",
      merchant_id: MERCHANT_ID,
      currency: "JPY",
      amount_minor: 88000,
      status: "paid",
      payout_date: "2026-10-14",
      processor_ref: "bank_9c22f7b1",
      entry_id: "je_qd2t5w8z1c4f7j0m3p6s9v2y5b",
      created_at: "2026-10-13T15:00:00Z",
      paid_at: "2026-10-13T15:00:09Z",
    },
  ];
  return [...example, ...extra].sort((a, b) => b.created_at.localeCompare(a.created_at));
}

const payouts = seedPayouts();

function seedPayoutSchedule(): PayoutSchedule {
  return { mode: "daily", hour_utc: 6, updated_at: "2026-10-16T09:12:00Z" };
}

let payoutSchedule = seedPayoutSchedule();

/**
 * Reconciliation runs and their breaks. The first run and its three breaks are the contract's
 * examples; the extra rows give the type filter and the both-sides rendering something to show.
 */
function seedReconciliationRuns(): ReconciliationRun[] {
  return [
    (specExamples.listReconciliationRuns as { data: ReconciliationRun[] }).data[0] as ReconciliationRun,
    {
      id: "rr_4t7w0z3c6f9j2m5p8s1v4y7b0e",
      settlement_date: "2026-10-15",
      status: "completed",
      started_at: "2026-10-16T06:00:00Z",
      completed_at: "2026-10-16T06:00:01Z",
      matched_count: 8,
      breaks_count: 1,
      breaks_by_type: {
        missing_in_ledger: 0,
        missing_in_settlement: 1,
        duplicate: 0,
        amount_mismatch: 0,
        total: 1,
      },
    },
    {
      id: "rr_6n9q2t5w8z1c4f7j0m3p6s9v2y",
      settlement_date: "2026-10-14",
      status: "running",
      started_at: "2026-10-15T06:00:00Z",
      matched_count: 0,
      breaks_count: 0,
      breaks_by_type: {
        missing_in_ledger: 0,
        missing_in_settlement: 0,
        duplicate: 0,
        amount_mismatch: 0,
        total: 0,
      },
    },
  ];
}

let reconciliationRuns = seedReconciliationRuns();

/** Simulator state: the mutable clock, the fault settings, and created-intent ids. */
let simClockMs = SIM_CLOCK_BASE_MS;
let simFaults = seedSimFaults();
let mockIntentCounter = 0;
let mockRunCounter = 0;
const mockIntents = new Map<string, PaymentIntent>();

function nextMockIntentId(): string {
  mockIntentCounter += 1;
  return `pi_mock${String(mockIntentCounter).padStart(22, "0")}`;
}

const reconciliationBreaks: ReconciliationBreak[] = [
  {
    id: "brk_4wd8xk2nqv7t1mz6bp3cy5rs9a",
    run_id: "rr_5rzxkm8x1rs38251nw2eewgsc8",
    type: "AMOUNT_MISMATCH",
    record_type: "CHARGE",
    processor_ref: "ch_9f2b71c4",
    idempotency_key: "pi_12cn5n7129d5cck25fqxdzjrzw:attempt_1",
    ledgerline_object_id: "pi_12cn5n7129d5cck25fqxdzjrzw",
    currency: "CAD",
    settlement_gross_minor: 9900,
    ledger_gross_minor: 10000,
    detail: "Settlement gross is 100 minor units below the ledger amount.",
    entry_id: "je_tk70ze99cwj132w1jws193rpye",
  },
  {
    id: "brk_7t1mz6bp3cy5rs9a4wd8xk2nqv",
    run_id: "rr_5rzxkm8x1rs38251nw2eewgsc8",
    type: "MISSING_IN_LEDGER",
    record_type: "CHARGE",
    processor_ref: "ch_6a11b0de",
    idempotency_key: "ch_6a11b0de",
    currency: "CAD",
    settlement_gross_minor: 4500,
    detail: "The settlement file has a charge the ledger never saw.",
  },
  {
    id: "brk_2nqv7t1mz6bp3cy5rs9a4wd8xk",
    run_id: "rr_5rzxkm8x1rs38251nw2eewgsc8",
    type: "DUPLICATE",
    record_type: "CHARGE",
    processor_ref: "ch_90bb7d16",
    idempotency_key: "pi_x5ey3x2r1vxpf1drv6v6aftnx4:attempt_1",
    ledgerline_object_id: "pi_x5ey3x2r1vxpf1drv6v6aftnx4",
    currency: "JPY",
    settlement_gross_minor: 88000,
    ledger_gross_minor: 88000,
    detail: "The same processor reference appears twice in the settlement file.",
    entry_id: "je_nb3w6y9c2f5h8k1m4p7s0v3y6b",
  },
  {
    id: "brk_5rs9a4wd8xk2nqv7t1mz6bp3cy",
    run_id: "rr_4t7w0z3c6f9j2m5p8s1v4y7b0e",
    type: "MISSING_IN_SETTLEMENT",
    record_type: "REFUND",
    processor_ref: "ch_1f8e0b45",
    idempotency_key: "re_sv6zxrfv4em7dbpmgvzze8vmh9",
    ledgerline_object_id: "re_sv6zxrfv4em7dbpmgvzze8vmh9",
    currency: "CAD",
    ledger_gross_minor: 2500,
    detail: "The ledger refunds a charge the settlement file does not contain.",
    entry_id: "je_qd2t5w8z1c4f7j0m3p6s9v2y5b",
  },
];

export const handlers = [
  // The free-tier wake-up probe; same origin, outside /v1 and outside the contract.
  http.get("/actuator/health", () => HttpResponse.json({ status: "OK" })),
  http.post("/auth/login", async ({ request }) => {
    const body = (await request.json()) as { email?: string; password?: string };
    if (body.email !== DEMO_EMAIL || body.password !== DEMO_PASSWORD) {
      return HttpResponse.json(problem(401, "invalid_credentials", "Email or password is incorrect."), {
        status: 401,
      });
    }
    session = demoSession;
    return HttpResponse.json(demoSession, { status: 200 });
  }),

  http.post("/auth/logout", () => {
    session = null;
    return new HttpResponse(null, { status: 204 });
  }),

  http.get("/auth/me", () => {
    if (session === null) {
      return HttpResponse.json(problem(401, "unauthenticated", "No session cookie was sent."), { status: 401 });
    }
    return HttpResponse.json(session, { status: 200 });
  }),

  /**
   * Cursor-paginated and filterable payments list. The mock's cursor is the offset of the next
   * page as a decimal string; the client only ever echoes `next_cursor` back.
   */
  http.get("/v1/payment_intents", ({ request }) => {
    const url = new URL(request.url);
    const status = url.searchParams.get("status") as PaymentIntentState | null;
    const currency = url.searchParams.get("currency");
    const createdFrom = url.searchParams.get("created_from");
    const createdTo = url.searchParams.get("created_to");
    const query = url.searchParams.get("q");
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;

    let matches = paymentIntents;
    if (status !== null) {
      matches = matches.filter((intent) => intent.state === status);
    }
    if (currency !== null) {
      matches = matches.filter((intent) => intent.currency === currency);
    }
    if (createdFrom !== null) {
      matches = matches.filter((intent) => intent.created_at >= createdFrom);
    }
    if (createdTo !== null) {
      matches = matches.filter((intent) => intent.created_at <= createdTo);
    }
    if (query !== null) {
      matches = matches.filter(
        (intent) => intent.id.includes(query) || (intent.description ?? "").includes(query),
      );
    }

    const page = matches.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page,
      next_cursor: nextOffset < matches.length ? String(nextOffset) : null,
    });
  }),

  /**
   * The intent detail: the seeded row when the id is known (the list links to those ids), and the
   * contract's example as a fallback so a hand-typed id still renders something.
   */
  http.get("/v1/payment_intents/:id", ({ params }) => {
    const id = String(params.id);
    const found = paymentIntents.find((intent) => intent.id === id);
    return HttpResponse.json(found ?? exampleIntent);
  }),

  http.get("/v1/payment_intents/:id/timeline", ({ params }) => {
    return HttpResponse.json(seedTimeline(String(params.id)));
  }),

  /**
   * The chart of accounts, cursor-paginated and filterable like the contract allows. The
   * synthesized rows give the explorers table enough data to page through.
   */
  http.get("/v1/ledger/accounts", ({ request }) => {
    const url = new URL(request.url);
    const currency = url.searchParams.get("currency");
    const type = url.searchParams.get("type");
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;

    let matches = ledgerAccounts;
    if (currency !== null) {
      matches = matches.filter((account) => account.currency === currency);
    }
    if (type !== null) {
      matches = matches.filter((account) => account.type === type);
    }
    const page = matches.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page,
      next_cursor: nextOffset < matches.length ? String(nextOffset) : null,
    });
  }),

  /** Per-account balances; with `as_of` the mock answers the half of the current figures. */
  http.get("/v1/ledger/accounts/:id/balances", ({ params, request }) => {
    const account = ledgerAccounts.find((candidate) => candidate.id === String(params.id));
    if (account === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No account with that id."), { status: 404 });
    }
    const asOf = new URL(request.url).searchParams.get("as_of");
    const seed = ACCOUNT_BALANCES[account.id] ?? { posted: 0, pending: 0, available: 0 };
    const balances: Balances =
      asOf === null
        ? {
            account_id: account.id,
            currency: account.currency,
            posted_minor: seed.posted,
            pending_minor: seed.pending,
            available_minor: seed.available,
            version: 7,
            as_of: "2026-10-17T14:03:21Z",
          }
        : {
            account_id: account.id,
            currency: account.currency,
            posted_minor: Math.trunc(seed.posted / 2),
            pending_minor: Math.trunc(seed.posted / 2),
            available_minor: Math.trunc(seed.posted / 2),
            version: 3,
            as_of: asOf,
          };
    return HttpResponse.json(balances);
  }),

  /** Merchant balances per currency; an `as_of` request before the mock clock answers half. */
  http.get("/v1/balances", ({ request }) => {
    const asOf = new URL(request.url).searchParams.get("as_of");
    const now = new Date(simClockMs);
    if (asOf === null || Date.parse(asOf) >= now.getTime()) {
      return HttpResponse.json({ ...MERCHANT_BALANCES, as_of: now.toISOString() });
    }
    return HttpResponse.json({
      as_of: asOf,
      data: MERCHANT_BALANCES.data.map((entry) => ({
        ...entry,
        pending_minor: Math.trunc(entry.posted_minor / 2),
        posted_minor: Math.trunc(entry.posted_minor / 2),
        available_minor: Math.trunc(entry.posted_minor / 2),
      })),
    });
  }),

  /** Journal entries, cursor-paginated and filterable by account. */
  http.get("/v1/ledger/entries", ({ request }) => {
    const url = new URL(request.url);
    const accountId = url.searchParams.get("account_id");
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;

    let matches = ledgerEntries;
    if (accountId !== null) {
      matches = matches.filter((entry) => entry.postings.some((posting) => posting.account_id === accountId));
    }
    const page = matches.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page,
      next_cursor: nextOffset < matches.length ? String(nextOffset) : null,
    });
  }),

  /**
   * Webhook endpoints are mutable in the mock so create and edit are visible after the page
   * refetches. The delivery log and its attempts come from the contract's own example.
   */
  http.get("/v1/webhook_endpoints", ({ request }) => {
    const url = new URL(request.url);
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;
    const page = webhookEndpoints.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page.map((endpoint) => withoutSecret(endpoint)),
      next_cursor: nextOffset < webhookEndpoints.length ? String(nextOffset) : null,
    });
  }),

  http.post("/v1/webhook_endpoints", async ({ request }) => {
    const body = (await request.json()) as {
      url: string;
      enabled_events: WebhookEndpoint["enabled_events"];
      api_version?: string;
    };
    const endpoint: WebhookEndpoint = {
      id: MOCK_ENDPOINT_ID,
      url: body.url,
      enabled_events: body.enabled_events,
      api_version: body.api_version ?? "2027-02-01",
      status: "enabled",
      secret: MOCK_ENDPOINT_SECRET,
      created_at: "2026-10-17T16:00:00Z",
    };
    webhookEndpoints = [endpoint, ...webhookEndpoints.filter((candidate) => candidate.id !== endpoint.id)];
    return HttpResponse.json(endpoint, { status: 201 });
  }),

  http.get("/v1/webhook_endpoints/:id", ({ params }) => {
    const endpoint = webhookEndpoints.find((candidate) => candidate.id === String(params.id));
    if (endpoint === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No webhook endpoint with that id."), { status: 404 });
    }
    return HttpResponse.json(withoutSecret(endpoint));
  }),

  http.patch("/v1/webhook_endpoints/:id", async ({ params, request }) => {
    const endpoint = webhookEndpoints.find((candidate) => candidate.id === String(params.id));
    if (endpoint === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No webhook endpoint with that id."), { status: 404 });
    }
    const body = (await request.json()) as {
      url?: string;
      enabled_events?: WebhookEndpoint["enabled_events"];
      enabled?: boolean;
    };
    if (body.url !== undefined) {
      endpoint.url = body.url;
    }
    if (body.enabled_events !== undefined) {
      endpoint.enabled_events = body.enabled_events;
    }
    if (body.enabled !== undefined) {
      endpoint.status = body.enabled ? "enabled" : "disabled";
    }
    return HttpResponse.json(withoutSecret(endpoint));
  }),

  http.get("/v1/webhook_endpoints/:id/deliveries", ({ params, request }) => {
    const url = new URL(request.url);
    const status = url.searchParams.get("status");
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;

    let matches = webhookDeliveries.filter((delivery) => delivery.endpoint_id === String(params.id));
    if (status !== null) {
      matches = matches.filter((delivery) => delivery.status === status);
    }
    const page = matches.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page,
      next_cursor: nextOffset < matches.length ? String(nextOffset) : null,
    });
  }),

  http.post("/v1/webhook_deliveries/:id/retry", ({ params }) => {
    const delivery = webhookDeliveries.find((candidate) => candidate.id === String(params.id));
    if (delivery === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No webhook delivery with that id."), { status: 404 });
    }
    delivery.status = "pending";
    delivery.next_attempt_at = "2026-10-17T14:04:25Z";
    return HttpResponse.json(delivery, { status: 202 });
  }),

  /** API keys: mutable in the mock so roll and revoke are visible after the page refetches. */
  http.get("/v1/api_keys", ({ request }) => {
    const url = new URL(request.url);
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;
    const page = apiKeys.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page.map((key) => withoutSecret(key)),
      next_cursor: nextOffset < apiKeys.length ? String(nextOffset) : null,
    });
  }),

  http.post("/v1/api_keys", async ({ request }) => {
    const body = (await request.json()) as { name: string };
    const key: ApiKey = {
      id: MOCK_API_KEY_ID,
      name: body.name,
      display_prefix: "sk_test_mock",
      status: "active",
      default_api_version: "2027-02-01",
      secret: MOCK_API_KEY_SECRET,
      created_at: "2026-10-17T16:10:00Z",
    };
    apiKeys = [key, ...apiKeys.filter((candidate) => candidate.id !== key.id)];
    return HttpResponse.json(key, { status: 201 });
  }),

  http.post("/v1/api_keys/:id/roll", ({ params }) => {
    const key = apiKeys.find((candidate) => candidate.id === String(params.id));
    if (key === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No API key with that id."), { status: 404 });
    }
    key.display_prefix = "sk_test_roll";
    key.rolled_at = "2026-10-17T16:20:00Z";
    key.secret = `${MOCK_API_KEY_SECRET}_rolled`;
    return HttpResponse.json(key);
  }),

  http.post("/v1/api_keys/:id/revoke", ({ params }) => {
    const key = apiKeys.find((candidate) => candidate.id === String(params.id));
    if (key === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No API key with that id."), { status: 404 });
    }
    key.status = "revoked";
    key.revoked_at = "2026-10-17T16:30:00Z";
    return HttpResponse.json(key);
  }),

  /** Payouts: filters, pagination and detail; the schedule is mutable so edits are visible. */
  http.get("/v1/payouts", ({ request }) => {
    const url = new URL(request.url);
    const status = url.searchParams.get("status");
    const currency = url.searchParams.get("currency");
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;

    let matches = payouts;
    if (status !== null) {
      matches = matches.filter((payout) => payout.status === status);
    }
    if (currency !== null) {
      matches = matches.filter((payout) => payout.currency === currency);
    }
    const page = matches.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page,
      next_cursor: nextOffset < matches.length ? String(nextOffset) : null,
    });
  }),

  http.get("/v1/payouts/:id", ({ params }) => {
    const payout = payouts.find((candidate) => candidate.id === String(params.id));
    if (payout === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No payout with that id."), { status: 404 });
    }
    return HttpResponse.json(payout);
  }),

  http.get("/v1/payout_schedule", () => HttpResponse.json(payoutSchedule)),

  http.put("/v1/payout_schedule", async ({ request }) => {
    const body = (await request.json()) as { mode: PayoutSchedule["mode"]; hour_utc?: number };
    payoutSchedule = {
      mode: body.mode,
      hour_utc: body.mode === "daily" ? (body.hour_utc ?? 6) : undefined,
      updated_at: "2026-10-17T16:40:00Z",
    };
    return HttpResponse.json(payoutSchedule);
  }),

  /** Reconciliation runs, their detail and their breaks with the type filter. */
  http.get("/v1/reconciliation/runs", ({ request }) => {
    const url = new URL(request.url);
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;
    const page = reconciliationRuns.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page,
      next_cursor: nextOffset < reconciliationRuns.length ? String(nextOffset) : null,
    });
  }),

  http.get("/v1/reconciliation/runs/:id", ({ params }) => {
    const run = reconciliationRuns.find((candidate) => candidate.id === String(params.id));
    if (run === undefined) {
      return HttpResponse.json(problem(404, "not_found", "No reconciliation run with that id."), { status: 404 });
    }
    return HttpResponse.json(run);
  }),

  http.get("/v1/reconciliation/runs/:id/breaks", ({ params, request }) => {
    const url = new URL(request.url);
    const type = url.searchParams.get("type");
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;

    let matches = reconciliationBreaks.filter((entry) => entry.run_id === String(params.id));
    if (type !== null) {
      matches = matches.filter((entry) => entry.type === type);
    }
    const page = matches.slice(offset, offset + limit);
    const nextOffset = offset + limit;
    return HttpResponse.json({
      data: page,
      next_cursor: nextOffset < matches.length ? String(nextOffset) : null,
    });
  }),

  /**
   * The simulator console's paths. Payment creation mirrors the contract's flow (create then
   * confirm with a documented test token) and maps each token to its documented outcome; the
   * clock and fault settings are mutable so the console visibly changes something.
   */
  http.post("/v1/payment_intents", async ({ request }) => {
    const body = (await request.json()) as { amount_minor: number; currency: PaymentIntent["currency"] };
    const intent: PaymentIntent = {
      id: nextMockIntentId(),
      merchant_id: MERCHANT_ID,
      amount_minor: body.amount_minor,
      currency: body.currency,
      state: "requires_payment_method",
      refunds: { total_minor: 0, count: 0 },
      metadata: {},
      created_at: "2026-10-17T16:50:00Z",
      updated_at: "2026-10-17T16:50:00Z",
    };
    mockIntents.set(intent.id, intent);
    return HttpResponse.json(intent, { status: 201 });
  }),

  http.post("/v1/payment_intents/:id/confirm", async ({ params, request }) => {
    const id = String(params.id);
    const body = (await request.json()) as { payment_method: string };
    const outcomes: Record<string, { state: PaymentIntentState; failure_code?: string }> = {
      pm_test_visa: { state: "succeeded" },
      pm_test_dispute: { state: "succeeded" },
      pm_test_timeout: { state: "processing" },
      pm_test_decline_generic: { state: "failed", failure_code: "card_declined" },
      pm_test_decline_insufficient_funds: { state: "failed", failure_code: "insufficient_funds" },
    };
    const outcome = outcomes[body.payment_method] ?? { state: "failed", failure_code: "card_declined" };
    const created = mockIntents.get(id);
    const intent: PaymentIntent = {
      id,
      merchant_id: created?.merchant_id ?? MERCHANT_ID,
      amount_minor: created?.amount_minor ?? 1000,
      currency: created?.currency ?? "CAD",
      state: outcome.state,
      ...(outcome.failure_code !== undefined ? { failure_code: outcome.failure_code } : {}),
      payment_method: { brand: "visa", last4: "4242", exp_month: 12, exp_year: 2028 },
      refunds: { total_minor: 0, count: 0 },
      metadata: {},
      created_at: created?.created_at ?? "2026-10-17T16:50:00Z",
      updated_at: "2026-10-17T16:50:01Z",
    };
    mockIntents.set(id, intent);
    return HttpResponse.json(intent);
  }),

  http.post("/sim-control/clock/advance", async ({ request }) => {
    const body = (await request.json()) as { duration_seconds: number };
    simClockMs += body.duration_seconds * 1000;
    return HttpResponse.json({
      now: new Date(simClockMs).toISOString(),
      advanced_seconds: body.duration_seconds,
      demo_mode: true,
    });
  }),

  http.post("/sim-control/settlement/run", async ({ request }) => {
    const body = (await request.json()) as { settlement_date: string };
    return HttpResponse.json({ settlement_date: body.settlement_date, records_written: 7 });
  }),

  http.get("/sim-control/faults", () => HttpResponse.json(simFaults)),

  http.put("/sim-control/faults", async ({ request }) => {
    simFaults = (await request.json()) as components["schemas"]["FaultInjection"];
    return HttpResponse.json(simFaults);
  }),

  http.post("/v1/reconciliation/runs", async ({ request }) => {
    const body = (await request.json()) as { settlement_date: string };
    mockRunCounter += 1;
    const run: ReconciliationRun = {
      id: `rr_mock${String(mockRunCounter).padStart(22, "0")}`,
      settlement_date: body.settlement_date,
      status: "completed",
      started_at: "2026-10-17T16:55:00Z",
      completed_at: "2026-10-17T16:55:02Z",
      matched_count: 24,
      breaks_count: 3,
      breaks_by_type: {
        missing_in_ledger: 1,
        missing_in_settlement: 0,
        duplicate: 1,
        amount_mismatch: 1,
        total: 3,
      },
    };
    reconciliationRuns = [run, ...reconciliationRuns];
    return HttpResponse.json(run, { status: 201 });
  }),

  // Everything else answers with the contract's own examples.
  ...specHandlers,
];
