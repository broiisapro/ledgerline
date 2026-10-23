import { expect, test } from "@playwright/test";

import { signIn } from "./support";

test.describe("reconciliation against the seeded demo", () => {
  test("shows the seeded three-break run and classifies each break", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Reconciliation" }).click();
    await expect(page.getByRole("heading", { name: "Reconciliation" })).toBeVisible();

    // The seed's corrupted day and the smoke's --inject-breaks day both have exactly three breaks;
    // both are recent enough to be on the first page of runs.
    const broken = page.locator("li").filter({ hasText: /3 break\(s\)/ }).first();
    await expect(broken).toBeVisible();
    await broken.getByRole("button", { name: "View breaks" }).click();

    const breaks = page.getByRole("table", { name: /Breaks of run/ });
    await expect(breaks.getByText("MISSING_IN_LEDGER")).toBeVisible();
    await expect(breaks.getByText("DUPLICATE")).toBeVisible();
    await expect(breaks.getByText("AMOUNT_MISMATCH")).toBeVisible();
  });
});
