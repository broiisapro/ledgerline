import { expect, test } from "@playwright/test";

import { signIn } from "./support";

test.describe("the ledger explorer against the seeded demo", () => {
  test("shows the chart of accounts and an all-zero trial balance", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Ledger explorer" }).click();
    await expect(page.getByRole("heading", { name: "Ledger explorer" })).toBeVisible();

    // The seed created the demo merchant's chart and its opening capital through the public API,
    // so there are real accounts to show. The list is newest first and the chart is older than the
    // seeded activity, so assert on the region rather than on one specific row.
    const accounts = page.getByRole("region", { name: "Accounts" });
    await expect(accounts.getByRole("row").nth(1)).toBeVisible();

    // The seeded journal, refunds, disputes and payouts all balance: every currency and layer
    // nets to zero.
    const trial = page.getByRole("region", { name: "Trial balance" });
    await expect(trial.getByText("All layers balance")).toBeVisible();
  });
});
