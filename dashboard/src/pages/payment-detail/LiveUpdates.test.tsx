import { http, HttpResponse } from "msw";
import { screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { components } from "../../api/schema";
import { problem, type PaymentIntent, type PaymentIntentTimeline } from "../../mocks/handlers";
import { server } from "../../mocks/node";
import { renderPollingPage, type PollingPage } from "../../test/polling";
import { FIND_TIMEOUT, clickWhenEnabled, setupUser } from "../../test/user";

type TimelineItem = components["schemas"]["TimelineItem"];

const ID = "pi_12cn5n7129d5cck25fqxdzjrzw";
const PAYMENT_PATH = `/v1/payment_intents/${ID}`;
const TIMELINE_PATH = `${PAYMENT_PATH}/timeline`;

const PROCESSING: PaymentIntent = {
  id: ID,
  merchant_id: "mch_v6ptrh4c51w9y14ybax0hxdgzg",
  amount_minor: 10000,
  currency: "CAD",
  state: "processing",
  review_status: "approved",
  payment_method: { brand: "visa", last4: "4242", exp_month: 12, exp_year: 2028 },
  refunds: { total_minor: 0, count: 0 },
  metadata: {},
  created_at: "2026-10-17T14:02:00Z",
  updated_at: "2026-10-17T14:03:21Z",
};
const SUCCEEDED: PaymentIntent = { ...PROCESSING, state: "succeeded" };
const HELD: PaymentIntent = { ...PROCESSING, review_status: "pending" };

const CONFIRMED: TimelineItem = {
  type: "state_transition",
  occurred_at: "2026-10-17T14:03:21Z",
  summary: "requires_payment_method -> processing",
  state_transition: { from: "requires_payment_method", to: "processing", actor: "api" },
};
const CHARGED: TimelineItem = {
  type: "state_transition",
  occurred_at: "2026-10-17T14:03:24Z",
  summary: "processing -> succeeded",
  state_transition: { from: "processing", to: "succeeded", actor: "system" },
};

/** An API with one payment, which a test changes behind the page's back. */
function mockApi(payment: PaymentIntent, items: TimelineItem[] = [CONFIRMED]) {
  const state = { payment, items, decisions: 0 };
  server.use(
    http.get("/v1/payment_intents/:id", () => HttpResponse.json(state.payment)),
    http.get("/v1/payment_intents/:id/timeline", () => {
      const timeline: PaymentIntentTimeline = { payment_intent_id: ID, data: state.items, next_cursor: null };
      return HttpResponse.json(timeline);
    }),
    http.post("/v1/payment_intents/:id/review", () => {
      state.decisions += 1;
      state.payment = { ...state.payment, review_status: "approved" };
      return HttpResponse.json(state.payment);
    }),
  );
  return state;
}

async function renderDetail() {
  const page = await renderPollingPage(`/payments/${ID}`);
  await timelineShows(CONFIRMED.summary);
  return page;
}

function timelineShows(summary: string): Promise<HTMLElement> {
  return screen.findByText(summary, undefined, FIND_TIMEOUT);
}

/** The state badge next to the payment's id. */
function badge(state: PaymentIntent["state"]): Promise<HTMLElement> {
  const header = screen.getByRole("heading", { name: ID }).parentElement;
  if (header === null) {
    throw new Error("the payment has no header");
  }
  return within(header).findByText(state, undefined, FIND_TIMEOUT);
}

async function expectNoMoreRequests({ passTime, requests }: PollingPage) {
  // The last reload of the timeline may still be on its way.
  await passTime(0);
  const before = [requests(PAYMENT_PATH), requests(TIMELINE_PATH)];
  await passTime(10 * 60_000);
  expect([requests(PAYMENT_PATH), requests(TIMELINE_PATH)]).toEqual(before);
}

afterEach(() => {
  vi.useRealTimers();
});

describe("a payment that is still processing", () => {
  it.each([
    ["succeeded", SUCCEEDED],
    ["failed", { ...PROCESSING, state: "failed", failure_code: "card_declined" }],
  ] as const)("shows by itself that it %s, with the timeline, and then stops asking", async (state, final) => {
    const api = mockApi(PROCESSING);
    const page = await renderDetail();
    const { passTime, requests } = page;
    const before = { payment: requests(PAYMENT_PATH), timeline: requests(TIMELINE_PATH) };

    await passTime(2_000);
    expect(requests(PAYMENT_PATH)).toBe(before.payment + 1);
    expect(requests(TIMELINE_PATH)).toBe(before.timeline + 1);
    expect(await badge("processing")).toBeInTheDocument();

    api.payment = final;
    api.items = [CONFIRMED, { ...CHARGED, summary: `processing -> ${state}` }];
    await passTime(2_000);
    expect(await badge(state)).toBeInTheDocument();
    expect(await timelineShows(`processing -> ${state}`)).toBeInTheDocument();

    await expectNoMoreRequests(page);
  });

  it("reads the timeline once more when its last answer came just before the end", async () => {
    const api = mockApi(PROCESSING);
    const page = await renderDetail();
    const { passTime } = page;

    // The payment succeeds right after the timeline was answered, and its own answer comes later.
    let charge = () => {};
    const charged = new Promise<void>((resolve) => {
      charge = resolve;
    });
    server.use(
      http.get("/v1/payment_intents/:id", async () => {
        await charged;
        return HttpResponse.json(api.payment);
      }),
      http.get("/v1/payment_intents/:id/timeline", () => {
        const data = api.items;
        api.payment = SUCCEEDED;
        api.items = [CONFIRMED, CHARGED];
        charge();
        return HttpResponse.json({ payment_intent_id: ID, data, next_cursor: null });
      }),
    );
    await passTime(2_000);

    expect(await badge("succeeded")).toBeInTheDocument();
    expect(await timelineShows(CHARGED.summary)).toBeInTheDocument();
    await expectNoMoreRequests(page);
  });

  it("keeps expanded postings open when new items appear in front of them", async () => {
    const entry: TimelineItem = {
      type: "ledger_entry",
      occurred_at: "2026-10-17T14:03:30Z",
      summary: "PENDING capture entry posted",
      entry_id: "je_tk70ze99cwj132w1jws193rpye",
    };
    const api = mockApi(PROCESSING, [CONFIRMED, entry]);
    const { passTime } = await renderDetail();
    await setupUser().click(screen.getByRole("button", { name: "Show postings" }));
    const postings = await screen.findByRole("table", undefined, FIND_TIMEOUT);

    api.items = [CONFIRMED, CHARGED, entry];
    await passTime(2_000);

    expect(await timelineShows(CHARGED.summary)).toBeInTheDocument();
    expect(postings).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Hide postings" })).toHaveFocus();
  });

  it("keeps the timeline on screen when one reload fails, and recovers", async () => {
    const api = mockApi(PROCESSING);
    const { passTime } = await renderDetail();

    server.use(
      http.get(
        "/v1/payment_intents/:id/timeline",
        () => HttpResponse.json(problem(429, "rate_limited", "Try again later."), { status: 429 }),
        { once: true },
      ),
    );
    await passTime(2_000);
    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "The timeline could not be reloaded and may be out of date. Try again later.",
    );
    expect(screen.getByText(CONFIRMED.summary)).toBeInTheDocument();

    api.items = [CONFIRMED, CHARGED];
    await passTime(2_000);
    expect(await timelineShows(CHARGED.summary)).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument(), FIND_TIMEOUT);
  });
});

describe("a payment held for review", () => {
  it("looks for a decision every 15 seconds and leaves the timeline alone until there is one", async () => {
    const api = mockApi(HELD);
    const page = await renderDetail();
    const { passTime, requests } = page;
    const before = { payment: requests(PAYMENT_PATH), timeline: requests(TIMELINE_PATH) };

    await passTime(14_000);
    expect(requests(PAYMENT_PATH)).toBe(before.payment);
    await passTime(1_000);
    expect(requests(PAYMENT_PATH)).toBe(before.payment + 1);
    expect(requests(TIMELINE_PATH)).toBe(before.timeline);

    api.payment = SUCCEEDED;
    api.items = [CONFIRMED, CHARGED];
    await passTime(15_000);
    expect(await badge("succeeded")).toBeInTheDocument();
    expect(await timelineShows(CHARGED.summary)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Approve" })).not.toBeInTheDocument();

    await expectNoMoreRequests(page);
  });

  it("corrects the message about an approval when the charge is done, without taking the focus", async () => {
    const api = mockApi(HELD);
    const page = await renderDetail();
    const { passTime } = page;
    const user = setupUser();
    await clickWhenEnabled(user, screen.getByRole("button", { name: "Approve" }));
    await user.click(await screen.findByRole("button", { name: "Approve and charge" }, FIND_TIMEOUT));
    expect(
      await screen.findByText(/^Approved\. The payment is still processing/, undefined, FIND_TIMEOUT),
    ).toHaveFocus();
    const elsewhere = screen.getByRole("link", { name: "← All payments" });
    elsewhere.focus();
    // The page reads the payment again right after the decision, and the change must come later.
    await passTime(0);

    api.payment = SUCCEEDED;
    api.items = [CONFIRMED, CHARGED];
    await passTime(2_000);

    expect(await screen.findByText("Approved. The payment succeeded.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.queryByText(/still processing/)).not.toBeInTheDocument();
    expect(await timelineShows(CHARGED.summary)).toBeInTheDocument();
    expect(elsewhere).toHaveFocus();
    await expectNoMoreRequests(page);
  });

  it("keeps an open dialog, and says so when somebody else decides first", async () => {
    const api = mockApi(HELD);
    const { passTime } = await renderDetail();
    const user = setupUser();
    await clickWhenEnabled(user, screen.getByRole("button", { name: "Approve" }));
    const dialog = await screen.findByRole("dialog", { name: "Approve payment" }, FIND_TIMEOUT);
    const confirm = within(dialog).getByRole("button", { name: "Approve and charge" });
    confirm.focus();

    api.payment = { ...HELD, description: "Order 1042" };
    await passTime(15_000);
    expect(await screen.findByText("Order 1042", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(dialog).toBeInTheDocument();
    expect(confirm).toHaveFocus();

    api.payment = { ...HELD, state: "failed", review_status: "rejected", failure_code: "risk_rejected" };
    await passTime(15_000);
    const notice = await screen.findByText(/^This payment was decided somewhere else/, undefined, FIND_TIMEOUT);
    expect(notice).toHaveFocus();
    expect(dialog).not.toBeInTheDocument();
    expect(api.decisions).toBe(0);
  });
});
