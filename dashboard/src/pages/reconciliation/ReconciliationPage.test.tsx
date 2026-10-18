import { screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

const EXAMPLE_RUN = "rr_5rzxkm8x1rs38251nw2eewgsc8";

async function renderReconciliation() {
  renderApp("/reconciliation");
  await signIn();
  await screen.findByRole("heading", { name: "Reconciliation" }, FIND_TIMEOUT);
}

async function selectExampleRun() {
  const user = setupUser();
  const runsRegion = screen.getByRole("region", { name: "Runs" });
  const runCard = await within(runsRegion).findByText(EXAMPLE_RUN, undefined, FIND_TIMEOUT);
  const card = runCard.closest("li");
  expect(card).not.toBeNull();
  if (card === null) {
    throw new Error("run card is missing");
  }
  await user.click(within(card).getByRole("button", { name: "View breaks" }));
  await screen.findByRole("table", undefined, FIND_TIMEOUT);
  return user;
}

describe("reconciliation page", () => {
  it("lists the runs with matched counts and breaks by type", async () => {
    await renderReconciliation();
    const runsRegion = screen.getByRole("region", { name: "Runs" });

    const runCard = await within(runsRegion).findByText(EXAMPLE_RUN, undefined, FIND_TIMEOUT);
    const card = runCard.closest("li");
    expect(card).not.toBeNull();
    if (card === null) {
      throw new Error("run card is missing");
    }

    expect(within(card).getByText("24 matched · 3 break(s)")).toBeInTheDocument();
    expect(within(card).getByText("missing in ledger: 1")).toBeInTheDocument();
    expect(within(card).getByText("missing in settlement: 0")).toBeInTheDocument();
    expect(within(card).getByText("duplicate: 1")).toBeInTheDocument();
    expect(within(card).getByText("amount mismatch: 1")).toBeInTheDocument();
  });

  it("shows both sides of each break and links the ledger entry", async () => {
    await renderReconciliation();
    await selectExampleRun();

    const breaksRegion = screen.getByRole("region", { name: "Breaks · 2026-10-16" });
    const mismatch = within(breaksRegion).getByRole("row", { name: /AMOUNT_MISMATCH/ });
    expect(within(mismatch).getByText("$99.00")).toBeInTheDocument();
    expect(within(mismatch).getByText("$100.00")).toBeInTheDocument();
    expect(within(mismatch).getByText("Settlement gross is 100 minor units below the ledger amount.")).toBeInTheDocument();

    const entryLink = within(mismatch).getByRole("link", { name: "je_tk70ze99cwj132w1jws193rpye" });
    expect(entryLink).toHaveAttribute("href", "/ledger?entry=je_tk70ze99cwj132w1jws193rpye");

    const missing = within(breaksRegion).getByRole("row", { name: /MISSING_IN_LEDGER/ });
    expect(within(missing).getByText("$45.00")).toBeInTheDocument();

    const csv = within(breaksRegion).getByRole("link", { name: "Download CSV" });
    expect(csv).toHaveAttribute("href", `/v1/reconciliation/runs/${EXAMPLE_RUN}/breaks.csv`);

    // The JPY duplicate renders through the exponent table, without decimals.
    const duplicate = within(breaksRegion).getByRole("row", { name: /DUPLICATE/ });
    expect(within(duplicate).getAllByText("JP¥88,000")).toHaveLength(2);
    expect(within(duplicate).queryByText(/88,000\./)).not.toBeInTheDocument();
  });

  it("filters the breaks by type", async () => {
    await renderReconciliation();
    const user = await selectExampleRun();

    const breaksRegion = screen.getByRole("region", { name: "Breaks · 2026-10-16" });
    expect(within(breaksRegion).getByRole("row", { name: /AMOUNT_MISMATCH/ })).toBeInTheDocument();
    expect(within(breaksRegion).getByRole("row", { name: /MISSING_IN_LEDGER/ })).toBeInTheDocument();
    expect(within(breaksRegion).getByRole("row", { name: /DUPLICATE/ })).toBeInTheDocument();

    await user.selectOptions(within(breaksRegion).getByLabelText("Type"), "MISSING_IN_LEDGER");
    expect(await within(breaksRegion).findByRole("row", { name: /MISSING_IN_LEDGER/ }, FIND_TIMEOUT)).toBeInTheDocument();
    expect(within(breaksRegion).queryByRole("row", { name: /AMOUNT_MISMATCH/ })).not.toBeInTheDocument();
    expect(within(breaksRegion).queryByRole("row", { name: /DUPLICATE/ })).not.toBeInTheDocument();

    await user.selectOptions(within(breaksRegion).getByLabelText("Type"), "MISSING_IN_SETTLEMENT");
    expect(
      await within(breaksRegion).findByText(/No breaks match this filter/, undefined, FIND_TIMEOUT),
    ).toBeInTheDocument();
  });

  it("shows a settlement-side-only break from another run", async () => {
    await renderReconciliation();
    const user = setupUser();
    const runsRegion = screen.getByRole("region", { name: "Runs" });

    const runCard = await within(runsRegion).findByText("rr_4t7w0z3c6f9j2m5p8s1v4y7b0e", undefined, FIND_TIMEOUT);
    const card = runCard.closest("li");
    expect(card).not.toBeNull();
    if (card === null) {
      throw new Error("run card is missing");
    }
    await user.click(within(card).getByRole("button", { name: "View breaks" }));

    const breaksRegion = screen.getByRole("region", { name: "Breaks · 2026-10-15" });
    const missing = await within(breaksRegion).findByRole("row", { name: /MISSING_IN_SETTLEMENT/ }, FIND_TIMEOUT);
    expect(within(missing).getByText("$25.00")).toBeInTheDocument();
    expect(within(missing).getByText("—")).toBeInTheDocument();
  });
});
