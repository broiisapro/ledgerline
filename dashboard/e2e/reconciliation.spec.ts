import { expect, test } from "@playwright/test";

import { signIn } from "./support";

test.describe("reconciliation against the seeded demo", () => {
  test("shows the seeded three-break run and classifies each break", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Reconciliation" }).click();
    await expect(page.getByRole("heading", { name: "Reconciliation" })).toBeVisible();

    // The seed's corrupted day is day one of thirty and the smoke's --inject-breaks day is recent,
    // so the three-break run can be on any page of runs. Page with the UI until one is visible.
    const runs = page.getByRole("region", { name: "Runs" });
    const broken = runs.locator("li").filter({ hasText: /3 break\(s\)/ }).first();
    const firstRunDate = async (): Promise<string> =>
      (await runs.locator("li").first().getByText(/^\d{4}-\d{2}-\d{2}$/).first().textContent()) ?? "";
    await expect(runs.getByText(/\d+ on this page/)).toBeVisible();

    for (let pageNumber = 1; pageNumber <= 10; pageNumber += 1) {
      if (await broken.isVisible()) {
        break;
      }
      const next = runs.getByRole("button", { name: "Next" });
      if (await next.isDisabled()) {
        break;
      }
      const before = await firstRunDate();
      const fetched = page.waitForResponse(
        (response) => response.url().includes("/v1/reconciliation/runs") && response.request().method() === "GET",
      );
      await next.click();
      await fetched;
      await expect(runs.getByText(`Page ${pageNumber + 1}`)).toBeVisible();
      // The page label changes before the new page's rows do; wait for the rows to settle.
      await expect.poll(firstRunDate, { timeout: 5_000 }).not.toBe(before);
    }

    await expect(broken).toBeVisible();
    await broken.getByRole("button", { name: "View breaks" }).click();

    const breaks = page.getByRole("table", { name: /Breaks of run/ });
    await expect(breaks.getByText("MISSING_IN_LEDGER")).toBeVisible();
    await expect(breaks.getByText("DUPLICATE")).toBeVisible();
    await expect(breaks.getByText("AMOUNT_MISMATCH")).toBeVisible();
  });
});
