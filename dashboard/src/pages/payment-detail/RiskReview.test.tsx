import { http, HttpResponse } from "msw";
import { act, screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import type { components } from "../../api/schema";
import { problem, type PaymentIntent, type PaymentIntentTimeline } from "../../mocks/handlers";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { expectNoA11yViolations } from "../../test/axe";
import { FIND_TIMEOUT, clickWhenEnabled, setupUser } from "../../test/user";

type RiskDecision = components["schemas"]["RiskDecision"];
type RiskReason = components["schemas"]["RiskReason"];

const INTENT_ID = "pi_12cn5n7129d5cck25fqxdzjrzw";

const HELD: PaymentIntent = {
  id: INTENT_ID,
  merchant_id: "mch_v6ptrh4c51w9y14ybax0hxdgzg",
  amount_minor: 10000,
  currency: "CAD",
  state: "processing",
  review_status: "pending",
  payment_method: { brand: "visa", last4: "4242", exp_month: 12, exp_year: 2028 },
  refunds: { total_minor: 0, count: 0 },
  metadata: {},
  created_at: "2026-10-17T14:02:00Z",
  updated_at: "2026-10-17T14:03:21Z",
};
const APPROVED: PaymentIntent = { ...HELD, state: "succeeded", review_status: "approved" };
const REJECTED: PaymentIntent = {
  ...HELD,
  state: "failed",
  review_status: "rejected",
  failure_code: "risk_rejected",
};

const COUNTRY: RiskReason = {
  rule: "country_mismatch",
  inputs: { card_country: "CA", ip_country: "US" },
  thresholds: {},
  fired: true,
};
const VELOCITY: RiskReason = {
  rule: "velocity",
  inputs: { attempts: 1 },
  thresholds: { window_seconds: 60, max_attempts: 5 },
  fired: false,
};

function riskOf(overrides: Partial<RiskDecision> = {}): RiskDecision {
  return {
    decision_id: "rd_01jq8m5a7r2e4w6y8s0g3f5c9z",
    action: "REVIEW",
    score: 50,
    reasons: [VELOCITY, COUNTRY],
    decided_at: "2026-10-17T14:03:21Z",
    ...overrides,
  };
}

interface Sent {
  body: unknown;
  csrf: string | null;
  key: string | null;
}

/** An API with one payment. `review` answers a decision and may move the stored payment on. */
function mockApi({
  payment = HELD,
  risk,
  review,
}: {
  payment?: PaymentIntent;
  risk?: RiskDecision;
  review?: (api: { payment: PaymentIntent }) => Response | Promise<Response>;
} = {}) {
  const state = { payment, sent: [] as Sent[], intentReads: 0, timelineReads: 0 };
  server.use(
    http.get("/v1/payment_intents/:id", () => {
      state.intentReads += 1;
      return HttpResponse.json(state.payment);
    }),
    http.get("/v1/payment_intents/:id/timeline", () => {
      state.timelineReads += 1;
      const timeline: PaymentIntentTimeline = { payment_intent_id: INTENT_ID, data: [], next_cursor: null };
      return HttpResponse.json(risk === undefined ? timeline : { ...timeline, risk });
    }),
    http.post("/v1/payment_intents/:id/review", async ({ request }) => {
      state.sent.push({
        body: await request.json(),
        csrf: request.headers.get("X-CSRF-Token"),
        key: request.headers.get("Idempotency-Key"),
      });
      if (review === undefined) {
        throw new Error("this test did not expect a decision");
      }
      return review(state);
    }),
  );
  return state;
}

/** Answers with `next`, which is also what later reads return. */
function decideTo(next: PaymentIntent) {
  return (state: { payment: PaymentIntent }) => {
    state.payment = next;
    return HttpResponse.json(next);
  };
}

/** Waits for the timeline too, because the risk check arrives with it. */
async function renderDetail() {
  renderApp(`/payments/${INTENT_ID}`);
  await signIn();
  await screen.findByText("No timeline items yet.", undefined, FIND_TIMEOUT);
}

async function openDialog(user: ReturnType<typeof setupUser>, action: "Approve" | "Reject") {
  await clickWhenEnabled(user, screen.getByRole("button", { name: action }));
  return screen.findByRole("dialog", { name: `${action} payment` }, FIND_TIMEOUT);
}

function reviewSection() {
  return screen.getByRole("region", { name: "Review" });
}

describe("risk check", () => {
  it.each(["ALLOW", "REVIEW", "BLOCK"] as const)("shows a %s decision with its score and time", async (action) => {
    mockApi({ payment: APPROVED, risk: riskOf({ action, score: 73 }) });
    await renderDetail();

    const section = screen.getByRole("region", { name: "Risk check" });
    expect(within(section).getByText(action)).toBeInTheDocument();
    expect(within(section).getByText("73")).toBeInTheDocument();
    expect(within(section).getByTitle(/14:03:21 UTC$/)).toBeInTheDocument();
  });

  it("sits between the payment and the timeline", async () => {
    mockApi({ risk: riskOf() });
    await renderDetail();

    const headings = screen.getAllByRole("heading").map((heading) => heading.textContent);
    expect(headings.indexOf("Risk check")).toBeGreaterThan(headings.indexOf(INTENT_ID));
    expect(headings.indexOf("Risk check")).toBeLessThan(headings.indexOf("Timeline"));
  });

  it("lists the rules that fired first, with inputs and limits", async () => {
    mockApi({ risk: riskOf() });
    await renderDetail();

    const section = screen.getByRole("region", { name: "Risk check" });
    expect(within(section).getAllByRole("heading", { level: 4 }).map((heading) => heading.textContent)).toEqual([
      "country_mismatch",
      "velocity",
    ]);

    const fired = within(section).getByRole("list", { name: "Rules that fired" });
    expect(within(fired).getByText("fired")).toBeInTheDocument();
    expect(within(fired).getByText("ip_country").parentElement).toHaveTextContent("ip_countryUS");
    expect(within(fired).getByText("This rule has no limits.")).toBeInTheDocument();

    const notFired = within(section).getByRole("list", { name: "Rules that did not fire" });
    expect(within(notFired).getByText("not fired")).toBeInTheDocument();
    expect(within(notFired).getByText("max_attempts").parentElement).toHaveTextContent("max_attempts5");
  });

  it("renders every kind of value without crashing", async () => {
    const longText = "x".repeat(5000);
    const odd: RiskReason = {
      rule: "odd_rule",
      fired: true,
      inputs: {
        nothing: null,
        flag: false,
        zero: 0,
        ratio: 0.25,
        blank: "",
        long: longText,
        no_items: [],
        items: ["a", null, 3, { inner: true }],
        no_fields: {},
        nested: { level: { two: { three: { four: ["deep"] } } } },
      },
      thresholds: { limits: { CAD: 500 } },
    };
    mockApi({ risk: riskOf({ reasons: [odd] }) });
    await renderDetail();

    const section = screen.getByRole("region", { name: "Risk check" });
    const shown = (name: string) => within(section).getByText(name).parentElement;
    expect(shown("nothing")).toHaveTextContent("nothingno value");
    expect(shown("flag")).toHaveTextContent("flagfalse");
    expect(shown("zero")).toHaveTextContent("zero0");
    expect(shown("ratio")).toHaveTextContent("ratio0.25");
    expect(shown("blank")).toHaveTextContent("blankempty text");
    expect(shown("long")).toHaveTextContent(longText);
    expect(shown("no_items")).toHaveTextContent("no_itemsempty list");
    expect(within(shown("items") as HTMLElement).getAllByRole("listitem").map((item) => item.textContent)).toEqual([
      "a",
      "no value",
      "3",
      "innertrue",
    ]);
    expect(shown("no_fields")).toHaveTextContent("no_fieldsempty object");
    expect(shown("nested")).toHaveTextContent('{"four":["deep"]}');
    expect(shown("limits")).toHaveTextContent("CAD500");
    expect(section).not.toHaveTextContent("[object Object]");
    await expectNoA11yViolations();
  });

  it("shows amounts as money in the currency of the inputs, and as numbers when it is unknown", async () => {
    mockApi({
      risk: riskOf({
        reasons: [
          {
            rule: "yen",
            fired: true,
            inputs: { amount_minor: 88000, currency: "JPY" },
            thresholds: { max_amount_minor: 50000 },
          },
          { rule: "average", fired: true, inputs: { mean_minor: 8123.4567 }, thresholds: {} },
          { rule: "unknown", fired: false, inputs: { odd_minor: 77, currency: "not a currency" }, thresholds: {} },
        ],
      }),
    });
    await renderDetail();

    expect(screen.getByText(/88,000 \(88000 minor units\)/)).toBeInTheDocument();
    expect(screen.getByText(/50,000 \(50000 minor units\)/)).toBeInTheDocument();
    expect(screen.getByText("$81.23 (8123.4567 minor units)")).toBeInTheDocument();
    expect(screen.getByText("77")).toBeInTheDocument();
  });

  it("says nothing about risk when the payment was never checked", async () => {
    mockApi({ payment: { ...HELD, state: "succeeded", review_status: undefined } });
    await renderDetail();

    expect(screen.queryByRole("region", { name: "Risk check" })).not.toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Review" })).not.toBeInTheDocument();
    // only the page itself: the navigation has a link to the risk backtest
    expect(within(screen.getByRole("main")).queryByText(/risk|allow/i)).not.toBeInTheDocument();
  });

  it("keeps the risk check of the first page when the next page has none", async () => {
    mockApi();
    server.use(
      http.get("/v1/payment_intents/:id/timeline", ({ request }) => {
        const first = new URL(request.url).searchParams.get("cursor") === null;
        const item = {
          type: "dispute",
          occurred_at: "2026-10-17T14:10:00Z",
          summary: first ? "On page one" : "On page two",
        };
        return HttpResponse.json({
          payment_intent_id: INTENT_ID,
          data: [item],
          next_cursor: first ? "cur_2" : null,
          ...(first ? { risk: riskOf() } : {}),
        });
      }),
    );
    renderApp(`/payments/${INTENT_ID}`);
    await signIn();

    await setupUser().click(await screen.findByRole("button", { name: "Load more" }, FIND_TIMEOUT));
    expect(await screen.findByText("On page two", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.getAllByRole("region", { name: "Risk check" })).toHaveLength(1);
  });
});

describe("review", () => {
  it("offers both decisions on a held payment without a risk check", async () => {
    mockApi();
    await renderDetail();

    expect(within(reviewSection()).getByText("in review")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Approve" })).toBeEnabled();
    expect(screen.getByRole("button", { name: "Reject" })).toBeEnabled();
    expect(screen.queryByRole("region", { name: "Risk check" })).not.toBeInTheDocument();
  });

  it.each([
    ["approved", APPROVED],
    ["rejected", REJECTED],
    [undefined, { ...HELD, review_status: undefined }],
  ])("offers no decision when the review status is %s", async (status, payment) => {
    mockApi({ payment, risk: riskOf() });
    await renderDetail();

    expect(screen.queryByRole("button", { name: "Approve" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Reject" })).not.toBeInTheDocument();
    if (status !== undefined) {
      expect(within(reviewSection()).getByText(status)).toBeInTheDocument();
    }
  });

  it("approves after a confirmation and reloads the payment and its timeline", async () => {
    const state = mockApi({ risk: riskOf(), review: decideTo(APPROVED) });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Approve");
    expect(dialog).toHaveTextContent("This charges the card once, for $100.00.");
    expect(state.sent).toHaveLength(0);
    await expectNoA11yViolations();
    const { intentReads, timelineReads } = state;
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));

    const answer = await screen.findByText("Approved. The payment succeeded.", undefined, FIND_TIMEOUT);
    expect(answer).toHaveAttribute("role", "status");
    expect(answer).toHaveFocus();
    expect(state.sent).toEqual([
      { body: { decision: "approve" }, csrf: "csrf_mock_9y2m4vq7xk1p", key: expect.stringMatching(/^ik_/) },
    ]);
    expect(within(reviewSection()).getByText("approved")).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Approve" })).not.toBeInTheDocument();
    await waitFor(() => {
      expect(state.intentReads).toBeGreaterThan(intentReads);
      expect(state.timelineReads).toBeGreaterThan(timelineReads);
    }, FIND_TIMEOUT);
  });

  it("rejects after a confirmation and explains the failure code", async () => {
    const state = mockApi({ review: decideTo(REJECTED) });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Reject");
    expect(dialog).toHaveTextContent("The processor is never called and the card is not charged.");
    await expectNoA11yViolations();
    await user.click(within(dialog).getByRole("button", { name: "Reject payment" }));

    expect(
      await screen.findByText("Rejected. The payment failed and the card was not charged.", undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(state.sent).toEqual([
      { body: { decision: "reject" }, csrf: "csrf_mock_9y2m4vq7xk1p", key: expect.stringMatching(/^ik_/) },
    ]);
    expect(within(reviewSection()).getByText("rejected")).toBeInTheDocument();
    expect(screen.getByText("failure: risk_rejected")).toBeInTheDocument();
    expect(screen.getByText("A reviewer rejected this payment. The card was not charged.")).toBeInTheDocument();
  });

  it("refreshes the payments list after a decision", async () => {
    const state = mockApi({ review: decideTo(APPROVED) });
    server.use(
      http.get("/v1/payment_intents", () => HttpResponse.json({ data: [state.payment], next_cursor: null })),
    );
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    const held = await screen.findByRole("row", { name: new RegExp(INTENT_ID) }, FIND_TIMEOUT);
    expect(within(held).getByText("in review")).toBeInTheDocument();
    await user.click(within(held).getByRole("link", { name: INTENT_ID }));
    await screen.findByText("No timeline items yet.", undefined, FIND_TIMEOUT);
    const dialog = await openDialog(user, "Approve");
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));
    await screen.findByText("Approved. The payment succeeded.", undefined, FIND_TIMEOUT);

    await user.click(screen.getByRole("link", { name: "← All payments" }));
    await waitFor(() => {
      const row = screen.getByRole("row", { name: new RegExp(INTENT_ID) });
      expect(within(row).getByText("succeeded")).toBeInTheDocument();
      expect(within(row).queryByText("in review")).not.toBeInTheDocument();
    }, FIND_TIMEOUT);
  });

  it("shows an approval that comes back failed as a failure", async () => {
    mockApi({ review: decideTo({ ...APPROVED, state: "failed", failure_code: "card_declined" }) });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Approve");
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "Approved, but the payment failed: card_declined.",
    );
    expect(within(reviewSection()).getByText("approved")).toBeInTheDocument();
    expect(screen.queryByText(/succeeded/)).not.toBeInTheDocument();
  });

  it("promises nothing when the approved payment is still processing", async () => {
    mockApi({ review: decideTo({ ...APPROVED, state: "processing" }) });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Approve");
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));

    expect(
      await screen.findByText(
        "Approved. The payment is still processing, so the result is not known yet.",
        undefined,
        FIND_TIMEOUT,
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText(/succeeded/)).not.toBeInTheDocument();
  });

  it.each([
    ["Approve", "Approve and charge", "approve", APPROVED],
    ["Reject", "Reject payment", "reject", REJECTED],
  ] as const)("sends one request for a double click on %s", async (action, confirm, decision, next) => {
    let answer: () => void = () => undefined;
    const held = new Promise<void>((resolve) => {
      answer = resolve;
    });
    const state = mockApi({
      review: async (api) => {
        await held;
        return decideTo(next)(api);
      },
    });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, action);
    const button = within(dialog).getByRole("button", { name: confirm });
    // Both clicks land before the next render, so a disabled button alone would not stop the second.
    act(() => {
      button.click();
      button.click();
    });
    await waitFor(() => expect(within(dialog).getByRole("button", { name: /ing…$/ })).toBeDisabled(), FIND_TIMEOUT);
    await waitFor(() => expect(state.sent).toHaveLength(1), FIND_TIMEOUT);
    answer();

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument(), FIND_TIMEOUT);
    expect(state.sent.map((request) => request.body)).toEqual([{ decision }]);
  });

  it("shows the detail of a 409 and what the other person decided", async () => {
    mockApi({
      review: (state) => {
        state.payment = REJECTED;
        return HttpResponse.json(problem(409, "invalid_state_transition", "The payment was already rejected."), {
          status: 409,
        });
      },
    });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Approve");
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));

    const alert = await screen.findByText("The payment was already rejected.", undefined, FIND_TIMEOUT);
    expect(alert).toHaveAttribute("role", "alert");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(await within(reviewSection()).findByText("rejected", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Approve" })).not.toBeInTheDocument();
    expect(screen.getByText("The payment was already rejected.")).toHaveFocus();
  });

  it("keeps the dialog open on another error and starts clean when it is opened again", async () => {
    mockApi({
      review: () => HttpResponse.json(problem(501, "not_implemented", "Reviews are not built yet."), { status: 501 }),
    });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Approve");
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));
    expect(await within(dialog).findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "Reviews are not built yet.",
    );
    await clickWhenEnabled(user, within(dialog).getByRole("button", { name: "Cancel" }));

    const reopened = await openDialog(user, "Reject");
    expect(within(reopened).queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByText("Reviews are not built yet.")).not.toBeInTheDocument();
  });

  it("shows the saved decision when its answer was lost", async () => {
    mockApi({
      review: (state) => {
        state.payment = APPROVED;
        return HttpResponse.error();
      },
    });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Approve");
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));

    expect(await screen.findByText("approved", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent("No answer arrived");
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument(), FIND_TIMEOUT);
  });

  it("keeps the answer on screen when the reload fails", async () => {
    mockApi({
      review: () => {
        server.use(
          http.get("/v1/payment_intents/:id", () =>
            HttpResponse.json(problem(429, "rate_limited", "Try again later."), { status: 429 }),
          ),
        );
        return HttpResponse.json(APPROVED);
      },
    });
    await renderDetail();
    const user = setupUser();

    const dialog = await openDialog(user, "Approve");
    await user.click(within(dialog).getByRole("button", { name: "Approve and charge" }));

    expect(await screen.findByText(/could not be reloaded/, undefined, FIND_TIMEOUT)).toHaveTextContent(
      "Try again later.",
    );
    expect(screen.getByText("Approved. The payment succeeded.")).toBeInTheDocument();
  });

  it("explains a payment that the risk check blocked", async () => {
    mockApi({
      payment: { ...HELD, state: "failed", review_status: undefined, failure_code: "risk_blocked" },
      risk: riskOf({ action: "BLOCK", score: 100 }),
    });
    await renderDetail();

    expect(screen.getByText("failure: risk_blocked")).toBeInTheDocument();
    expect(screen.getByText("The risk check blocked this payment. The card was not charged.")).toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Review" })).not.toBeInTheDocument();
  });
});
