import { screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { renderApp, signIn } from "../../test/app";
import { FIND_TIMEOUT, setupUser } from "../../test/user";

const EXAMPLE_PAYOUT = "po_5yhdp2e08er1nvtq9r7eh79rsw";

async function renderPayouts() {
  renderApp("/payouts");
  await signIn();
  await screen.findByRole("heading", { name: "Payouts" }, FIND_TIMEOUT);
}

describe("payouts page", () => {
  it("lists payouts with status, currency, amount and payout date", async () => {
    await renderPayouts();

    const row = await screen.findByRole("row", { name: new RegExp(EXAMPLE_PAYOUT) }, FIND_TIMEOUT);
    expect(within(row).getByText("$1,250.00")).toBeInTheDocument();
    expect(within(row).getByText("paid")).toBeInTheDocument();
    expect(within(row).getByText("2026-10-17")).toBeInTheDocument();
  });

  it("filters by status and currency", async () => {
    await renderPayouts();
    const user = setupUser();

    await screen.findByRole("row", { name: new RegExp(EXAMPLE_PAYOUT) }, FIND_TIMEOUT);

    await user.selectOptions(screen.getByLabelText("Status"), "failed");
    await waitFor(() => {
      expect(screen.queryByRole("row", { name: new RegExp(EXAMPLE_PAYOUT) })).not.toBeInTheDocument();
    }, FIND_TIMEOUT);
    const failed = screen.getByRole("row", { name: /po_3w6z9c2f5j8m1p4s7v0y3b6e9h/ });
    expect(within(failed).getByText("€32.00")).toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText("Status"), "");
    await user.selectOptions(screen.getByLabelText("Currency"), "JPY");
    const jpy = await screen.findByRole("row", { name: /po_8e1h4k7n0q3t6w9z2c5f8j1m4p/ }, FIND_TIMEOUT);
    expect(within(jpy).getByText("JP¥88,000")).toBeInTheDocument();
    expect(within(jpy).queryByText(/88,000\./)).not.toBeInTheDocument();
  });

  it("opens the payout detail drawer with the processor reference and ledger entry", async () => {
    await renderPayouts();
    const user = setupUser();

    const row = await screen.findByRole("row", { name: new RegExp(EXAMPLE_PAYOUT) }, FIND_TIMEOUT);
    await user.click(within(row).getByRole("button", { name: "View details" }));

    const drawer = await screen.findByRole("dialog", { name: "Payout detail" }, FIND_TIMEOUT);
    expect(within(drawer).getByText("bank_7c41aa02")).toBeInTheDocument();
    const entryLink = within(drawer).getByRole("link", { name: "je_cy6pqtxvqyzyy8pw0wj51zpjpq" });
    expect(entryLink).toHaveAttribute("href", "/ledger?entry=je_cy6pqtxvqyzyy8pw0wj51zpjpq");

    await user.click(within(drawer).getByRole("button", { name: "Close" }));
    expect(screen.queryByRole("dialog", { name: "Payout detail" })).not.toBeInTheDocument();
  });

  it("views and edits the payout schedule", async () => {
    await renderPayouts();
    const user = setupUser();

    const scheduleRegion = screen.getByRole("region", { name: "Payout schedule" });
    expect(await within(scheduleRegion).findByText(/Daily at 06:00 UTC/, undefined, FIND_TIMEOUT)).toBeInTheDocument();

    await user.click(within(scheduleRegion).getByRole("button", { name: "Edit schedule" }));
    const dialog = await screen.findByRole("dialog", { name: "Payout schedule" }, FIND_TIMEOUT);
    expect(within(dialog).getByLabelText("Hour (UTC)")).toHaveValue(6);

    await user.selectOptions(within(dialog).getByLabelText("Mode"), "manual");
    expect(within(dialog).getByLabelText("Hour (UTC)")).toBeDisabled();
    await user.click(within(dialog).getByRole("button", { name: "Save schedule" }));

    expect(await screen.findByText("Payout schedule set to manual.", undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(await within(scheduleRegion).findByText(/Manual/, undefined, FIND_TIMEOUT)).toBeInTheDocument();
    expect(within(scheduleRegion).queryByText(/Daily at/)).not.toBeInTheDocument();
  });
});
