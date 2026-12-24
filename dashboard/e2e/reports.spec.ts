import { expect, test, type Locator, type Page } from "@playwright/test";

import { apiGet, confirmPayment, signIn } from "./support";

interface DailySummary {
  data: Array<{ date: string; currency: string; gross_minor: number; net_minor: number; payments_count: number }>;
}

const cad = (minor: number): string =>
  new Intl.NumberFormat("en-CA", { style: "currency", currency: "CAD" }).format(minor / 100);

function total(page: Page, block: Locator, label: string): Locator {
  return block.locator("dl > div").filter({ has: page.getByText(label, { exact: true }) }).locator("dd");
}

test.describe("reports against the seeded demo", () => {
  test("shows the API's totals and counts a new payment", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Reports" }).click();
    const block = page.getByRole("region", { name: "CAD", exact: true });
    await expect(block).toBeVisible();

    const from = await page.getByLabel("From (UTC)").inputValue();
    const to = await page.getByLabel("To (UTC)").inputValue();
    const summary = await apiGet<DailySummary>(page, `/v1/reports/daily_summary?from=${from}&to=${to}&currency=CAD`);
    const sum = (value: (row: DailySummary["data"][number]) => number): number =>
      summary.data.reduce((total_, row) => total_ + value(row), 0);
    expect(summary.data.length).toBeGreaterThan(1);
    await expect(total(page, block, "Gross")).toHaveText(cad(sum((row) => row.gross_minor)));
    await expect(total(page, block, "Net")).toHaveText(cad(sum((row) => row.net_minor)));
    await expect(block.getByRole("img", { name: "Net per day in CAD" })).toBeVisible();
    // one row per day the API returned, below the header
    await expect(block.getByRole("row")).toHaveCount(summary.data.length + 1);

    await confirmPayment(page, 4_321);
    await page.getByRole("button", { name: "Show report" }).click();

    await expect(total(page, block, "Gross")).toHaveText(cad(sum((row) => row.gross_minor) + 4_321));
    await expect(total(page, block, "Payments")).toHaveText(
      (sum((row) => row.payments_count) + 1).toLocaleString("en-CA"),
    );
  });

  test("shows no delay while the read models are off", async ({ page }) => {
    await signIn(page);
    const answered = page.waitForResponse((response) => response.url().endsWith("/v1/read_models/status"));
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Reports" }).click();

    // the stack runs without a broker, so its reports come straight from the source tables
    const status = await answered;
    expect(status.status()).toBe(200);
    expect(await status.json()).toEqual({ enabled: false, consumers: [] });
    await expect(page.getByRole("region", { name: "CAD", exact: true })).toBeVisible();
    await expect(page.getByText(/Up to date|Data is about/)).toHaveCount(0);
  });
});
