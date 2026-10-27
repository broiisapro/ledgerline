import { http, HttpResponse, passthrough } from "msw";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { problem, type JournalEntry } from "../../mocks/handlers";
import { specExamples } from "../../mocks/handlers.generated";
import { server } from "../../mocks/node";
import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, clickWhenEnabled, setupUser } from "../../test/user";

const JPY_MERCHANT_ACCOUNT = "acct_1w5z9c3f7j1m5p9s3v7y1b5e9h";

async function renderExplorer() {
  renderApp("/ledger");
  await signIn();
  await screen.findByRole("heading", { name: "Ledger explorer" }, FIND_TIMEOUT);
}

describe("ledger explorer", () => {
  it("pages through the accounts with the cursor", async () => {
    await renderExplorer();
    const user = setupUser();
    const accountsRegion = screen.getByRole("region", { name: "Accounts" });

    expect(
      await within(accountsRegion).findByRole("row", { name: /merchant_balance LIABILITY credit CAD/ }, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(
      within(accountsRegion).queryByRole("row", { name: /merchant_balance LIABILITY credit JPY/ }),
    ).not.toBeInTheDocument();

    await clickWhenEnabled(user, within(accountsRegion).getByRole("button", { name: "Next" }));

    expect(
      await within(accountsRegion).findByRole("row", { name: /merchant_balance LIABILITY credit JPY/ }, FIND_TIMEOUT),
    ).toBeInTheDocument();
    expect(within(accountsRegion).getByText("Page 2")).toBeInTheDocument();

    await clickWhenEnabled(user, within(accountsRegion).getByRole("button", { name: "Previous" }));
    expect(
      await within(accountsRegion).findByRole(
        "row",
        { name: /processor_receivable ASSET debit USD/ },
        FIND_TIMEOUT,
      ),
    ).toBeInTheDocument();
    expect(within(accountsRegion).getByText("Page 1")).toBeInTheDocument();
  });

  it("shows a selected account's balances and refetches them with as_of", async () => {
    await renderExplorer();
    const user = setupUser();
    const accountsRegion = screen.getByRole("region", { name: "Accounts" });

    const cadRow = await within(accountsRegion).findByRole(
      "row",
      { name: /merchant_balance LIABILITY credit CAD/ },
      FIND_TIMEOUT,
    );
    await user.click(within(cadRow).getByRole("button", { name: "merchant_balance" }));

    expect(await within(accountsRegion).findByText("$1,425.00", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(within(accountsRegion).getAllByText("$1,250.00")).toHaveLength(2);

    fireEvent.change(within(accountsRegion).getByLabelText("As of"), { target: { value: "2026-10-16T00:00" } });

    expect(await within(accountsRegion).findAllByText("$625.00", undefined, FIND_TIMEOUT)).toHaveLength(3);
    expect(
      within(accountsRegion).getByText(new Date("2026-10-16T00:00").toISOString()),
    ).toBeInTheDocument();

    const entriesRegion = screen.getByRole("region", { name: "Journal entries" });
    expect(within(entriesRegion).getByText(/Filtered by account merchant_balance/)).toBeInTheDocument();
  });

  it("expands an entry's postings with the keyboard", async () => {
    await renderExplorer();
    const user = setupUser();
    const entriesRegion = screen.getByRole("region", { name: "Journal entries" });

    const toggles = await within(entriesRegion).findAllByRole("button", { name: "Show postings" }, FIND_TIMEOUT);
    const toggle = toggles[0];
    expect(toggle).toBeDefined();
    if (toggle === undefined) {
      throw new Error("no postings toggle rendered");
    }

    toggle.focus();
    expect(toggle).toHaveFocus();
    await user.keyboard("{Enter}");
    expect(toggle).toHaveAttribute("aria-expanded", "true");

    const table = await within(entriesRegion).findByRole("table", undefined, FIND_TIMEOUT);
    expect(within(table).getAllByText("PENDING")).toHaveLength(2);
    // processor_receivable +17500 (debit-normal) and merchant_balance -17500 (credit-normal)
    // both read +¥?? no: CAD, so +$175.00 by normal side.
    expect(within(table).getAllByText("$175.00")).toHaveLength(2);

    toggle.focus();
    await user.keyboard("{Enter}");
    expect(toggle).toHaveAttribute("aria-expanded", "false");
    expect(within(entriesRegion).queryByRole("table")).not.toBeInTheDocument();
  });

  it("shows All layers balance when every net is zero", async () => {
    await renderExplorer();
    const trialRegion = screen.getByRole("region", { name: "Trial balance" });

    expect(await within(trialRegion).findByText("All layers balance", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(within(trialRegion).queryByRole("alert")).not.toBeInTheDocument();
    expect(within(trialRegion).getByRole("row", { name: /CAD POSTED/ })).toBeInTheDocument();
  });

  it("names the offending currency and layer when the trial balance is not balanced", async () => {
    server.use(
      http.get("/v1/ledger/trial_balance", () =>
        HttpResponse.json({
          as_of: "2026-10-17T14:03:21Z",
          balanced: false,
          rows: [
            { currency: "CAD", layer: "POSTED", debits_minor: 143500, credits_minor: 143500, net_minor: 0 },
            { currency: "USD", layer: "PENDING", debits_minor: 1000, credits_minor: 500, net_minor: 500 },
          ],
        }),
      ),
    );

    await renderExplorer();
    const trialRegion = screen.getByRole("region", { name: "Trial balance" });

    const alert = await within(trialRegion).findByRole("alert", undefined, FIND_TIMEOUT);
    expect(alert).toHaveTextContent("Out of balance:");
    expect(alert).toHaveTextContent("USD PENDING net 500");
    expect(within(trialRegion).queryByText("All layers balance")).not.toBeInTheDocument();
  });

  it("reverses an entry behind a confirmation dialog with a reason and an Idempotency-Key", async () => {
    let idempotencyKey: string | null = null;
    let body: unknown = null;
    server.use(
      http.post("/v1/ledger/entries/:id/reverse", async ({ request }) => {
        idempotencyKey = request.headers.get("Idempotency-Key");
        body = await request.json();
        return HttpResponse.json(specExamples.reverseJournalEntry as JournalEntry, { status: 201 });
      }),
    );

    await renderExplorer();
    const user = setupUser();
    const entriesRegion = screen.getByRole("region", { name: "Journal entries" });

    const reverseButtons = await within(entriesRegion).findAllByRole("button", { name: "Reverse" }, FIND_TIMEOUT);
    const reverseButton = reverseButtons[0];
    expect(reverseButton).toBeDefined();
    if (reverseButton === undefined) {
      throw new Error("no reverse button rendered");
    }
    await user.click(reverseButton);

    const dialog = await screen.findByRole("dialog", { name: "Reverse journal entry" }, FIND_TIMEOUT);
    const submit = within(dialog).getByRole("button", { name: "Reverse entry" });
    expect(submit).toBeDisabled();

    await user.type(within(dialog).getByLabelText("Reason"), "Duplicate of the capture entry");
    expect(submit).toBeEnabled();
    await user.click(submit);

    expect(await screen.findByText(/was reversed by je_cy6pqtxvqyzyy8pw0wj51zpjpq/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    }, FIND_TIMEOUT);
    expect(idempotencyKey).not.toBeNull();
    expect(body).toEqual({ reason: "Duplicate of the capture entry" });
  });

  it("shows the 409 already_reversed problem in the dialog", async () => {
    server.use(
      http.post("/v1/ledger/entries/:id/reverse", () =>
        HttpResponse.json(
          problem(
            409,
            "already_reversed",
            "Entry je_nb3w6y9c2f5h8k1m4p7s0v3y6b was already reversed by je_cy6pqtxvqyzyy8pw0wj51zpjpq.",
          ),
          { status: 409 },
        ),
      ),
    );

    await renderExplorer();
    const user = setupUser();
    const entriesRegion = screen.getByRole("region", { name: "Journal entries" });

    const reverseButtons = await within(entriesRegion).findAllByRole("button", { name: "Reverse" }, FIND_TIMEOUT);
    const reverseButton = reverseButtons[0];
    expect(reverseButton).toBeDefined();
    if (reverseButton === undefined) {
      throw new Error("no reverse button rendered");
    }
    await user.click(reverseButton);

    const dialog = await screen.findByRole("dialog", { name: "Reverse journal entry" }, FIND_TIMEOUT);
    await user.type(within(dialog).getByLabelText("Reason"), "Duplicate entry");
    await user.click(within(dialog).getByRole("button", { name: "Reverse entry" }));

    const alert = await within(dialog).findByRole("alert", undefined, FIND_TIMEOUT);
    expect(alert).toHaveTextContent("already reversed");
    expect(screen.getByRole("dialog", { name: "Reverse journal entry" })).toBeInTheDocument();
  });

  it("shows the entry linked through the entry search parameter", async () => {
    renderApp("/ledger?entry=je_tk70ze99cwj132w1jws193rpye");
    await signIn();

    const linkedRegion = await screen.findByRole("region", { name: "Linked entry" }, FIND_TIMEOUT);
    expect(within(linkedRegion).getByText("je_tk70ze99cwj132w1jws193rpye")).toBeInTheDocument();
    const table = await within(linkedRegion).findByRole("table", undefined, FIND_TIMEOUT);
    expect(within(table).getByText("merchant_balance")).toBeInTheDocument();
    expect(within(linkedRegion).getByRole("link", { name: "Clear" })).toHaveAttribute("href", "/ledger");
  });

  it("renders JPY without decimals and keeps negative signs", async () => {
    server.use(
      http.get("/v1/ledger/accounts/:id/balances", ({ params }) => {
        if (String(params.id) !== JPY_MERCHANT_ACCOUNT) {
          return passthrough();
        }
        return HttpResponse.json({
          account_id: JPY_MERCHANT_ACCOUNT,
          currency: "JPY",
          posted_minor: 88000,
          pending_minor: 88000,
          available_minor: -5000,
          version: 1,
          as_of: "2026-10-17T14:03:21Z",
        });
      }),
    );

    await renderExplorer();
    const user = setupUser();
    const accountsRegion = screen.getByRole("region", { name: "Accounts" });

    await clickWhenEnabled(user, within(accountsRegion).getByRole("button", { name: "Next" }));
    const jpyRow = await within(accountsRegion).findByRole(
      "row",
      { name: /merchant_balance LIABILITY credit JPY/ },
      FIND_TIMEOUT,
    );
    await user.click(within(jpyRow).getByRole("button", { name: "merchant_balance" }));

    expect(await within(accountsRegion).findByText("-JP¥5,000", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(within(accountsRegion).getAllByText("JP¥88,000")).toHaveLength(2);
    expect(within(accountsRegion).queryByText(/88,000\./)).not.toBeInTheDocument();
  });
});
