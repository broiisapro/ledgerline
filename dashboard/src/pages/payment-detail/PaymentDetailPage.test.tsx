import { delay, http, HttpResponse } from "msw";
import { screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { specExamples } from "../../mocks/handlers.generated";
import { problem, type PaymentIntent } from "../../mocks/handlers";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

const INTENT_ID = "pi_12cn5n7129d5cck25fqxdzjrzw";
const JPY_INTENT_ID = "pi_x5ey3x2r1vxpf1drv6v6aftnx4";

async function renderDetail(id: string = INTENT_ID) {
  renderApp(`/payments/${id}`);
  await signIn();
  await screen.findByRole("heading", { name: "Timeline" }, FIND_TIMEOUT);
}

describe("payment detail header", () => {
  it("renders the amount, state, payment method and references", async () => {
    renderApp(`/payments/${INTENT_ID}`);
    await signIn();

    const heading = await screen.findByRole("heading", { name: INTENT_ID }, FIND_TIMEOUT);
    const page = heading.closest("section");
    expect(page).not.toBeNull();
    if (page === null) {
      throw new Error("the detail page section is missing");
    }

    expect(within(page).getByText("$100.00")).toBeInTheDocument();
    expect(within(page).getByText("succeeded")).toBeInTheDocument();
    expect(within(page).getByText(/visa ···· 4242/)).toBeInTheDocument();
    expect(within(page).getByText("ch_9f2b71c4")).toBeInTheDocument();
    expect(within(page).getByText("$25.00 (1)")).toBeInTheDocument();
  });

  it("renders a JPY amount through the zero-decimal exponent table", async () => {
    renderApp(`/payments/${JPY_INTENT_ID}`);
    await signIn();

    const heading = await screen.findByRole("heading", { name: JPY_INTENT_ID }, FIND_TIMEOUT);
    const page = heading.closest("section");
    expect(page).not.toBeNull();
    if (page === null) {
      throw new Error("the detail page section is missing");
    }

    expect(within(page).getByText(/88,000/)).toBeInTheDocument();
    expect(within(page).queryByText(/88,000\./)).not.toBeInTheDocument();
  });
});

describe("payment timeline", () => {
  it("renders every item type in chronological order with its details", async () => {
    await renderDetail();
    const timeline = screen.getByRole("region", { name: "Timeline" });

    expect(within(timeline).getAllByText("State transition")).toHaveLength(3);
    expect(within(timeline).getByText("requires_payment_method -> processing")).toBeInTheDocument();
    expect(
      within(timeline).getByText("requires_payment_method → processing · actor api · Confirmation accepted"),
    ).toBeInTheDocument();
    expect(within(timeline).getByText("Attempt 1 · approved · 214 ms · ch_9f2b71c4")).toBeInTheDocument();
    expect(within(timeline).getByText("PENDING capture entry posted")).toBeInTheDocument();
    expect(within(timeline).getByText("payment_intent.succeeded delivered")).toBeInTheDocument();
    expect(within(timeline).getByText("Refund of $25.00 requested by the customer")).toBeInTheDocument();
    expect(within(timeline).getByText("Dispute opened by the cardholder")).toBeInTheDocument();

    const rows = within(timeline).getAllByRole("listitem");
    expect(rows[0]).toHaveTextContent("requires_payment_method -> processing");
    expect(rows.at(-1)).toHaveTextContent("Dispute opened by the cardholder");
  });

  it("expands a ledger entry with the keyboard and presents postings by normal side", async () => {
    await renderDetail();
    const user = setupUser();
    const timeline = screen.getByRole("region", { name: "Timeline" });
    const toggle = within(timeline).getByRole("button", { name: "Show postings" });

    expect(toggle).toHaveAttribute("aria-expanded", "false");
    toggle.focus();
    expect(toggle).toHaveFocus();
    await user.keyboard("{Enter}");
    expect(toggle).toHaveAttribute("aria-expanded", "true");

    const table = await within(timeline).findByRole("table", undefined, FIND_TIMEOUT);
    expect(within(table).getByText("merchant_balance")).toBeInTheDocument();
    expect(within(table).getByText("processor_receivable")).toBeInTheDocument();
    expect(within(table).getAllByText("POSTED")).toHaveLength(2);
    // On the wire the entry is processor_receivable +1000, merchant_balance -1000 (debit
    // positive); presented by each account's normal side both read as +$10.00.
    expect(within(table).getByTitle("1000 minor units, debit positive on the wire")).toBeInTheDocument();
    expect(within(table).getByTitle("-1000 minor units, debit positive on the wire")).toBeInTheDocument();
    expect(within(table).getAllByText("$10.00")).toHaveLength(2);

    toggle.focus();
    await user.keyboard("{Enter}");
    expect(toggle).toHaveAttribute("aria-expanded", "false");
    expect(within(timeline).queryByRole("table")).not.toBeInTheDocument();
  });

  it("expands a webhook delivery to its attempts", async () => {
    await renderDetail();
    const user = setupUser();
    const timeline = screen.getByRole("region", { name: "Timeline" });

    await user.click(within(timeline).getByRole("button", { name: "Show delivery attempts" }));

    expect(
      await within(timeline).findByText("Status succeeded · 1 attempt(s)", undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(within(timeline).getByText("Attempt 1")).toBeInTheDocument();
    expect(within(timeline).getByText("HTTP 204")).toBeInTheDocument();
    expect(within(timeline).getByText("38 ms")).toBeInTheDocument();
  });

  it("expands a refund to its details", async () => {
    await renderDetail();
    const user = setupUser();
    const timeline = screen.getByRole("region", { name: "Timeline" });

    await user.click(within(timeline).getByRole("button", { name: "Show refund details" }));

    expect(
      await within(timeline).findByText("requested_by_customer", undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(within(timeline).getByText("$25.00")).toBeInTheDocument();
    expect(
      within(timeline).getByText("re_sv6zxrfv4em7dbpmgvzze8vmh9"),
    ).toBeInTheDocument();
  });

  it("shows local time in the text and UTC in the tooltip", async () => {
    await renderDetail();
    const timeline = screen.getByRole("region", { name: "Timeline" });

    const first = within(timeline).getAllByTitle(/UTC$/)[0];
    expect(first).toBeDefined();
    expect(first).toHaveTextContent(/\d/);
    expect(first).toHaveAttribute("title", expect.stringContaining("14:03:21 UTC"));
    expect(first).toHaveAttribute("dateTime", "2026-10-17T14:03:21Z");
    expect(first?.tagName).toBe("TIME");
  });
});

describe("payment detail states", () => {
  it("shows a loading state while the payment is fetched", async () => {
    server.use(
      http.get("/v1/payment_intents/:id", async () => {
        await delay(200);
        return HttpResponse.json(specExamples.getPaymentIntent as PaymentIntent);
      }),
    );
    renderApp(`/payments/${INTENT_ID}`);
    await signIn();

    expect(await screen.findByText("Loading payment…", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(await screen.findByRole("heading", { name: INTENT_ID }, FIND_TIMEOUT)).toBeInTheDocument();
  });

  it("shows the empty state when the timeline has no items", async () => {
    server.use(
      http.get("/v1/payment_intents/:id/timeline", () =>
        HttpResponse.json({ payment_intent_id: INTENT_ID, data: [], next_cursor: null }),
      ),
    );
    renderApp(`/payments/${INTENT_ID}`);
    await signIn();

    expect(await screen.findByText("No timeline items yet.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
  });

  it("shows the problem+json detail when the payment cannot be loaded", async () => {
    server.use(
      http.get("/v1/payment_intents/:id", () =>
        HttpResponse.json(problem(404, "not_found", "No payment intent with that id."), { status: 404 }),
      ),
    );
    renderApp("/payments/pi_01jq8m5a7r2e4w6y8s0g3f5c9z");
    await signIn();

    expect(await screen.findByRole("alert", undefined, FIND_TIMEOUT)).toHaveTextContent(
      "No payment intent with that id.",
    );
  });
});
