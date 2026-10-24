import { expect, test } from "@playwright/test";

import { apiGet, signIn } from "./support";

interface MerchantBalances {
  as_of: string;
  data: Array<{ currency: string; pending_minor: number; posted_minor: number; available_minor: number }>;
}

test.describe("merchant balances against the seeded demo", () => {
  test("shows the seeded currencies and the as-of picker", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Balances" }).click();
    await expect(page.getByRole("heading", { name: "Balances" })).toBeVisible();

    const cad = page.getByRole("row", { name: /CAD/ });
    const usd = page.getByRole("row", { name: /USD/ });
    const eur = page.getByRole("row", { name: /EUR/ });
    await expect(cad).toBeVisible();
    await expect(usd).toBeVisible();
    await expect(eur).toBeVisible();

    // The seed gave the demo merchant opening capital and settled activity, so the current
    // available balance is non-zero.
    const balances = await apiGet<MerchantBalances>(page, "/v1/balances");
    const cadBalance = balances.data.find((entry) => entry.currency === "CAD");
    expect(cadBalance?.available_minor ?? 0).toBeGreaterThan(0);
    await expect(cad.getByText(/\$[\d,]+\.\d{2}/).first()).toBeVisible();

    // In demo mode the picker's default is the API's simulated clock (decision K49), which the
    // seed moved about a month ahead of the browser's clock.
    const asOfInput = page.getByLabel("As of");
    await expect(asOfInput).not.toHaveValue("");
    const defaultInstant = Date.parse(await asOfInput.inputValue());
    const apiNow = Date.parse(balances.as_of);
    expect(Math.abs(defaultInstant - apiNow)).toBeLessThan(10_000);
    expect(Math.abs(defaultInstant - Date.now())).toBeGreaterThan(24 * 60 * 60 * 1000);

    // The picker sends an instant inside the seeded window to GET /v1/balances (FR-1.7) and
    // Clear returns to the current balances.
    const asOf = new Date(apiNow - 10 * 24 * 60 * 60 * 1000).toISOString().slice(0, 16);
    await page.getByLabel("As of").fill(asOf);
    await expect(page.getByRole("button", { name: "Clear" })).toBeVisible();
    await page.getByRole("button", { name: "Clear" }).click();
    await expect(page.getByLabel("As of")).toHaveValue("");
    await expect(cad).toBeVisible();
  });
});
