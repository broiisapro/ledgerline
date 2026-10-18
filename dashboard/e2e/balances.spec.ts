import { expect, test } from "@playwright/test";

import { signIn } from "./support";

test.describe("merchant balances", () => {
  test("shows every provisioned currency and recovers when the as-of picker clears", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Balances" }).click();
    await expect(page.getByRole("heading", { name: "Balances" })).toBeVisible();

    const cad = page.getByRole("row", { name: /CAD/ });
    const usd = page.getByRole("row", { name: /USD/ });
    await expect(cad).toBeVisible();
    await expect(usd).toBeVisible();
    // a fresh demo merchant has seen no money yet: pending, posted and available are all zero
    await expect(cad.getByText("$0.00").first()).toBeVisible();
    await expect(usd.getByText("$0.00").first()).toBeVisible();

    // the picker sends the chosen instant to GET /v1/balances (FR-1.7) and clears back
    await page.getByLabel("As of").fill("2026-10-16T00:00");
    const clear = page.getByRole("button", { name: "Clear" });
    await expect(clear).toBeVisible();
    await clear.click();
    await expect(page.getByLabel("As of")).toHaveValue("");
    await expect(cad.getByText("$0.00").first()).toBeVisible();
  });
});
