import { expect, test } from "@playwright/test";

import { signIn } from "./support";

test.describe("API keys", () => {
  test("create reveals the secret exactly once", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "API keys" }).click();
    await expect(page.getByRole("heading", { name: "API keys" })).toBeVisible();

    const keyName = `e2e key ${Date.now()}`;
    await page.getByRole("button", { name: "Create key" }).click();
    const create = page.getByRole("dialog", { name: "Create API key" });
    await create.getByLabel("Name").fill(keyName);
    await create.getByRole("button", { name: "Create key" }).click();

    const reveal = page.getByRole("dialog", { name: "API key secret" });
    await expect(reveal).toBeVisible();
    const secret = await reveal.locator("code").innerText();
    expect(secret).toMatch(/^sk_test_[0-9A-Za-z]+$/);
    await expect(reveal.getByText(/You won't see this again/i)).toBeVisible();
    await reveal.getByRole("button", { name: "Close" }).click();

    // the list keeps only the display prefix, and the secret is gone from the DOM
    const row = page.getByRole("row", { name: new RegExp(keyName) });
    await expect(row).toBeVisible();
    await expect(row.getByText(secret)).toHaveCount(0);
    await expect(page.getByText(secret)).toHaveCount(0);
  });

  test("roll reveals a new secret and revoke ends the key", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "API keys" }).click();

    const keyName = `e2e roll ${Date.now()}`;
    await page.getByRole("button", { name: "Create key" }).click();
    await page.getByRole("dialog", { name: "Create API key" }).getByLabel("Name").fill(keyName);
    await page.getByRole("dialog", { name: "Create API key" }).getByRole("button", { name: "Create key" }).click();
    await page.getByRole("dialog", { name: "API key secret" }).getByRole("button", { name: "Close" }).click();

    const row = page.getByRole("row", { name: new RegExp(keyName) });
    await row.getByRole("button", { name: "Roll" }).click();
    const roll = page.getByRole("dialog", { name: "Roll API key" });
    await roll.getByRole("button", { name: "Roll key" }).click();
    const rolled = page.getByRole("dialog", { name: "API key secret" });
    await expect(rolled).toBeVisible();
    expect(await rolled.locator("code").innerText()).toMatch(/^sk_test_/);
    await rolled.getByRole("button", { name: "Close" }).click();
    await expect(page.getByText(/rolled; the previous secret no longer works/)).toBeVisible();

    await row.getByRole("button", { name: "Revoke" }).click();
    const revoke = page.getByRole("dialog", { name: "Revoke API key" });
    await revoke.getByRole("button", { name: "Revoke key" }).click();
    await expect(page.getByText(/revoked\./)).toBeVisible();
    await expect(page.getByRole("row", { name: new RegExp(keyName) }).getByText("revoked", { exact: true })).toBeVisible();
  });
});
