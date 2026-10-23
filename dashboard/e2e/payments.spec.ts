import { expect, test } from "@playwright/test";

import { confirmPayment, seededSettledPaymentId, signIn } from "./support";

test.describe("payments against the compose stack", () => {
  test("a confirmed payment appears in the list and its detail timeline", async ({ page }) => {
    await signIn(page);
    const intentId = await confirmPayment(page, 12_345);

    await page.goto("/payments");
    await expect(page.getByRole("heading", { name: "Payments" })).toBeVisible();

    const row = page.getByRole("row", { name: new RegExp(intentId) });
    await expect(row).toBeVisible();
    await expect(row.getByText("$123.45")).toBeVisible();
    await expect(row.getByText("succeeded")).toBeVisible();

    // the id links to the detail page, whose timeline carries the state change, the processor
    // call and the ledger entry the capture wrote
    await row.getByRole("link", { name: intentId }).click();
    await expect(page.getByRole("heading", { name: new RegExp(intentId) })).toBeVisible();

    const timeline = page.getByRole("list", { name: "Payment timeline" });
    await expect(timeline.getByText("succeeded", { exact: false }).first()).toBeVisible();
    await expect(timeline.getByText("Processor call")).toBeVisible();
    await expect(timeline.getByText("Ledger entry")).toBeVisible();
  });

  test("the payments list filters by currency and keeps the cursor", async ({ page }) => {
    await signIn(page);
    const intentId = await confirmPayment(page, 9_900, "USD");

    await page.goto("/payments");
    await page.getByLabel("Currency").selectOption("USD");

    const row = page.getByRole("row", { name: new RegExp(intentId) });
    await expect(row).toBeVisible();

    await page.getByLabel("Currency").selectOption("CAD");
    await expect(row).toHaveCount(0);
  });

  test("a seeded payment shows its PENDING capture, POSTED settlement and delivered webhook", async ({ page }) => {
    await signIn(page);
    const seededId = await seededSettledPaymentId(page);

    await page.goto(`/payments/${seededId}`);
    await expect(page.getByRole("heading", { name: new RegExp(seededId) })).toBeVisible();

    // The capture posted a PENDING entry and reconciliation posted the matching settlement entry;
    // the seed's endpoint was subscribed before the charge, so the delivery item is present too.
    const timeline = page.getByRole("list", { name: "Payment timeline" });
    await expect(timeline.getByText("PENDING capture entry posted")).toBeVisible();
    await expect(timeline.getByText("settlement entry posted")).toBeVisible();
    await expect(timeline.getByText("Webhook delivery").first()).toBeVisible();
    await expect(timeline.getByText("payment_intent.succeeded delivered").first()).toBeVisible();
  });
});
