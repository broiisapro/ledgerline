import { expect, test, type Page } from "@playwright/test";

import { confirmPayment, signIn } from "./support";

/** A card issued in one country and used from another is held for a person by the shipped rules. */
async function openHeldPayment(page: Page, paymentMethod?: string): Promise<string> {
  const intentId = await confirmPayment(
    page,
    4_200,
    "CAD",
    { simulated_card_country: "US", simulated_ip_country: "CA" },
    paymentMethod,
  );

  await page.goto("/payments");
  const row = page.getByRole("row", { name: new RegExp(intentId) });
  await expect(row.getByText("in review")).toBeVisible();
  await row.getByRole("link", { name: intentId }).click();
  await expect(page.getByRole("heading", { name: new RegExp(intentId) })).toBeVisible();

  const riskCheck = page.getByRole("region", { name: "Risk check" });
  await expect(riskCheck.getByText("REVIEW", { exact: true })).toBeVisible();
  const fired = riskCheck
    .getByRole("list", { name: "Rules that fired" })
    .getByRole("listitem")
    .filter({ hasText: "country_mismatch" });
  await expect(fired.getByText("US", { exact: true })).toBeVisible();
  await expect(fired.getByText("CA", { exact: true })).toBeVisible();

  // nothing has reached the processor or the books while the payment waits
  const timeline = page.getByRole("list", { name: "Payment timeline" });
  await expect(timeline).toBeVisible();
  await expect(timeline.getByText("Processor call")).toHaveCount(0);
  await expect(timeline.getByText("Ledger entry")).toHaveCount(0);
  return intentId;
}

test.describe("review of a payment held by the risk check", () => {
  test("an approved payment is charged once", async ({ page }) => {
    await signIn(page);
    const intentId = await openHeldPayment(page);

    await page.getByRole("button", { name: "Approve", exact: true }).click();
    await page
      .getByRole("dialog", { name: "Approve payment" })
      .getByRole("button", { name: "Approve and charge" })
      .click();

    await expect(page.getByText("Approved. The payment succeeded.")).toBeVisible();
    await expect(page.getByRole("button", { name: "Approve", exact: true })).toHaveCount(0);
    const timeline = page.getByRole("list", { name: "Payment timeline" });
    await expect(timeline.getByText("Processor call")).toHaveCount(1);
    await expect(timeline.getByText("Ledger entry")).toHaveCount(1);

    await page.goto("/payments");
    const row = page.getByRole("row", { name: new RegExp(intentId) });
    await expect(row.getByText("succeeded")).toBeVisible();
    await expect(row.getByText("in review")).toHaveCount(0);
  });

  test("the page follows an approved payment until the processor's answer is known", async ({ page }) => {
    await signIn(page);
    // The processor charges this card but answers too late, so the approval itself ends with the
    // payment still in processing. The API finds the charge a moment later, without the page.
    await openHeldPayment(page, "pm_test_timeout");
    const timeline = page.getByRole("list", { name: "Payment timeline" });
    let pageLoads = 0;
    page.on("load", () => {
      pageLoads += 1;
    });

    await page.getByRole("button", { name: "Approve", exact: true }).click();
    const answered = page.waitForResponse((response) => response.url().endsWith("/review"), { timeout: 30_000 });
    await page
      .getByRole("dialog", { name: "Approve payment" })
      .getByRole("button", { name: "Approve and charge" })
      .click();
    const answer = (await (await answered).json()) as { state: string; review_status: string };
    expect(answer).toMatchObject({ state: "processing", review_status: "approved" });

    // The API waits a second or more before it asks the processor, longer when it has to ask again.
    await expect(page.getByText("Approved. The payment succeeded.")).toBeVisible({ timeout: 30_000 });
    await expect(page.getByText("succeeded", { exact: true })).toBeVisible();
    await expect(timeline.getByText("processing -> succeeded")).toBeVisible();
    await expect(timeline.getByText("Processor call")).toHaveCount(1);
    await expect(timeline.getByText("Ledger entry")).toHaveCount(1);
    expect(pageLoads).toBe(0);
  });

  test("a rejected payment fails and is never charged", async ({ page }) => {
    await signIn(page);
    await openHeldPayment(page);

    await page.getByRole("button", { name: "Reject", exact: true }).click();
    await page
      .getByRole("dialog", { name: "Reject payment" })
      .getByRole("button", { name: "Reject payment" })
      .click();

    await expect(page.getByText("Rejected. The payment failed and the card was not charged.")).toBeVisible();
    await expect(page.getByRole("button", { name: "Reject", exact: true })).toHaveCount(0);

    // read again from the API, so this is what was stored and not only what the page remembers
    await page.reload();
    await expect(page.getByText("failure: risk_rejected")).toBeVisible();
    const timeline = page.getByRole("list", { name: "Payment timeline" });
    await expect(timeline).toBeVisible();
    await expect(timeline.getByText("Processor call")).toHaveCount(0);
    await expect(timeline.getByText("Ledger entry")).toHaveCount(0);
  });
});
