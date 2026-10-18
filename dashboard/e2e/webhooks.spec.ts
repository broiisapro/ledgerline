import { expect, test } from "@playwright/test";

import { confirmPayment, signIn } from "./support";

test.describe("webhook endpoints and deliveries", () => {
  test("create an endpoint, receive a delivery and resend it", async ({ page }) => {
    await signIn(page);
    const endpointUrl = `http://webhook-sink:8090/hooks?id=${Date.now()}`;

    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Webhooks" }).click();
    await expect(page.getByRole("heading", { name: "Webhooks" })).toBeVisible();

    await page.getByRole("button", { name: "Create endpoint" }).click();
    const create = page.getByRole("dialog", { name: "Create webhook endpoint" });
    await create.getByLabel("Endpoint URL").fill(endpointUrl);
    await create.getByLabel("payment_intent.succeeded").check();
    await create.getByRole("button", { name: "Create endpoint" }).click();

    // the whsec_ secret is shown once and gone after closing
    const reveal = page.getByRole("dialog", { name: "Signing secret" });
    await expect(reveal).toBeVisible();
    const secret = await reveal.locator("code").innerText();
    expect(secret).toMatch(/^whsec_/);
    await reveal.getByRole("button", { name: "Close" }).click();
    await expect(page.getByText(secret)).toHaveCount(0);

    // a confirmed payment makes the outbox relay fan out to the endpoint; the compose sink
    // accepts or rejects it, and either way the attempt is logged
    await confirmPayment(page, 7_500);

    const endpointCard = page.getByRole("list", { name: "Webhook endpoints" }).getByRole("listitem").first();
    await expect(endpointCard.getByText(endpointUrl)).toBeVisible();
    await endpointCard.getByRole("button", { name: "View deliveries" }).click();

    const deliveries = page.getByRole("list", { name: "Webhook deliveries" });
    const delivery = deliveries.getByRole("listitem").first();
    await expect(delivery).toBeVisible({ timeout: 30_000 });
    await expect(delivery.getByText("payment_intent.succeeded")).toBeVisible();

    await delivery.getByRole("button", { name: "Resend" }).click();
    await expect(page.getByText(/queued for another attempt/)).toBeVisible();
  });
});
