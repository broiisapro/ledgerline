import { expect, test } from "@playwright/test";

import { DEMO_EMAIL, FOOTER_TEXT, signIn } from "./support";

test.describe("sign-in and the dashboard shell", () => {
  test("a signed-out visitor gets the login screen and the compliance footer", async ({ page }) => {
    await page.goto("/");

    await expect(page.getByRole("heading", { name: "Sign in to Ledgerline" })).toBeVisible();
    await expect(page.getByText(FOOTER_TEXT)).toBeVisible();
  });

  test("wrong credentials surface the problem+json detail", async ({ page }) => {
    await page.goto("/");
    await page.getByLabel("Email").fill(DEMO_EMAIL);
    await page.getByLabel("Password").fill("definitely-not-the-password");
    await page.getByRole("button", { name: "Sign in" }).click();

    await expect(page.getByRole("alert")).toHaveText(/Email or password is incorrect/i);
  });

  test("the demo merchant signs in and every section is reachable", async ({ page }) => {
    await signIn(page);

    const nav = page.getByRole("navigation", { name: "Sections" });
    await expect(nav.getByRole("link", { name: "Payments" })).toBeVisible();
    await expect(nav.getByRole("link", { name: "Balances" })).toBeVisible();
    await expect(nav.getByRole("link", { name: "Ledger explorer" })).toBeVisible();
    await expect(nav.getByRole("link", { name: "Webhooks" })).toBeVisible();
    await expect(nav.getByRole("link", { name: "API keys" })).toBeVisible();
    await expect(page.getByText(FOOTER_TEXT)).toBeVisible();

    await nav.getByRole("link", { name: "Webhooks" }).click();
    await expect(page.getByRole("heading", { name: "Webhooks" })).toBeVisible();
    await expect(page.getByText(FOOTER_TEXT)).toBeVisible();
  });

  test("a signed-in request survives a page reload (the session cookie is real)", async ({ page }) => {
    await signIn(page);

    await page.reload();

    await expect(page.getByRole("navigation", { name: "Sections" })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Sign in to Ledgerline" })).toHaveCount(0);
  });
});
