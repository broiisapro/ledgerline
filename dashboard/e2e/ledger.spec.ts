import { expect, test } from "@playwright/test";

import { signIn } from "./support";

test.describe("the ledger explorer against the compose stack", () => {
  test("shows the provisioned chart of accounts and an all-zero trial balance", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Ledger explorer" }).click();
    await expect(page.getByRole("heading", { name: "Ledger explorer" })).toBeVisible();

    // the demo merchant's chart of accounts arrived through the provisioning step; the list is
    // cursor-paged, so the USD twin of merchant_balance is one page further
    const accounts = page.getByRole("region", { name: "Accounts" });
    await expect(accounts.getByRole("row", { name: /merchant_balance.*CAD/ })).toBeVisible();
    await accounts.getByRole("button", { name: "Next" }).click();
    await expect(accounts.getByRole("row", { name: /merchant_balance.*USD/ })).toBeVisible();
    await accounts.getByRole("button", { name: "Previous" }).click();
    await expect(accounts.getByRole("row", { name: /merchant_balance.*CAD/ })).toBeVisible();

    // no entries: the books are empty and every layer nets to zero
    const trial = page.getByRole("region", { name: "Trial balance" });
    await expect(trial.getByText("All layers balance")).toBeVisible();
  });
});
