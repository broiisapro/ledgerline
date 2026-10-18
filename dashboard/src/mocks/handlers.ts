import { http, HttpResponse } from "msw";

import type { components } from "../api/schema";
import { specExamples, specHandlers } from "./handlers.generated";

export type PaymentIntent = components["schemas"]["PaymentIntent"];
export type PaymentIntentTimeline = components["schemas"]["PaymentIntentTimeline"];
export type Problem = components["schemas"]["Problem"];
export type TimelineItem = components["schemas"]["TimelineItem"];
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

const demoSession = specExamples.getCurrentSession as components["schemas"]["Session"];

let session: components["schemas"]["Session"] | null = null;

/** Signed-out state; tests call this in `afterEach`. */
export function resetMockState(): void {
  session = null;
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

export const handlers = [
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
    const limit = Number.parseInt(url.searchParams.get("limit") ?? String(MOCK_DEFAULT_LIMIT), 10);
    const offset = Number.parseInt(url.searchParams.get("cursor") ?? "0", 10) || 0;

    let matches = paymentIntents;
    if (status !== null) {
      matches = matches.filter((intent) => intent.state === status);
    }
    if (currency !== null) {
      matches = matches.filter((intent) => intent.currency === currency);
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

  // Everything else answers with the contract's own examples.
  ...specHandlers,
];
