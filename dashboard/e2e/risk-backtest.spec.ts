import { expect, test, type Page } from "@playwright/test";

import { confirmPayment, signIn } from "./support";

async function runBacktest(page: Page): Promise<{ hold: number; block: number }> {
  await page.getByRole("button", { name: "Run backtest" }).click();
  await expect(page.getByText(/^The backtest is done\./)).toBeVisible();
  await expect(page.getByText(/belongs to an earlier input/)).toHaveCount(0);
  const count = async (decision: string): Promise<number> => {
    const row = page.getByRole("row").filter({ has: page.getByRole("rowheader", { name: decision, exact: true }) });
    return Number((await row.getByRole("cell").first().innerText()).replace(/,/g, ""));
  };
  return { hold: await count("Hold for review"), block: await count("Block") };
}

test.describe("risk backtest on past payments", () => {
  test("stricter rules block a payment that was only held, and broken rules are explained", async ({ page }) => {
    await signIn(page);
    await confirmPayment(page, 4_200, "CAD", { simulated_card_country: "US", simulated_ip_country: "CA" });

    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Risk backtest" }).click();
    const rules = page.getByLabel("Rules (YAML)");
    await expect(rules).toHaveValue(/country_mismatch:/);
    const active = await rules.inputValue();
    const before = await runBacktest(page);
    expect(before.hold).toBeGreaterThan(0);

    const stricter = active.replace(/(country_mismatch:\s+weight: )\d+/, (_, start: string) => `${start}100`);
    expect(stricter).not.toBe(active);
    await rules.fill(stricter);
    const after = await runBacktest(page);
    expect(after.block).toBeGreaterThan(before.block);
    expect(after.hold).toBeLessThan(before.hold);

    await rules.fill(active.replace(/max_attempts: \d+/, "max_attempts: 0"));
    await page.getByRole("button", { name: "Run backtest" }).click();
    await expect(page.getByRole("alert")).toContainText("rules.velocity_card_fingerprint.max_attempts");

    // trying rules must not change the ones in use
    await page.reload();
    await expect(rules).toHaveValue(active);
  });
});
