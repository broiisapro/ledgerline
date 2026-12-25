import { expect, test } from "@playwright/test";

import { signIn } from "./support";

test.describe("pages loaded on demand", () => {
  test("a page whose file is gone after a deployment offers a reload that brings it back", async ({ page }) => {
    await signIn(page);
    await expect(page.getByRole("heading", { name: "Payments" })).toBeVisible();

    // An open tab asks for the old file name; the server really answers for a file it does not have.
    const oldFile = "**/assets/WebhooksPage-*.js";
    await page.route(oldFile, (route) =>
      route.continue({ url: route.request().url().replace(/WebhooksPage-[^/]*$/, "WebhooksPage-gone.js") }),
    );
    const missing = page.waitForResponse(oldFile);
    const link = page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Webhooks" });
    await link.focus();
    await link.press("Enter");

    expect((await missing).status()).toBe(404);
    await expect(page.getByRole("alert")).toContainText("This page could not be loaded");
    await expect(page).toHaveURL(/\/webhooks$/);
    await expect(link).toBeFocused();

    await page.unroute(oldFile);
    await page.getByRole("button", { name: "Reload page" }).click();

    await expect(page.getByRole("heading", { name: "Webhooks" })).toBeVisible();
    await expect(page.getByRole("alert")).toHaveCount(0);
  });
});
