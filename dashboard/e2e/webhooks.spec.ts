import { expect, test } from "./receiver";
import { confirmPayment, signIn } from "./support";

test.describe("webhook endpoints and deliveries", () => {
  test("create an endpoint, receive a delivery and resend it", async ({ page, receiver }) => {
    await signIn(page);
    const endpointUrl = receiver.url;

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

    // the outbox relay and the dispatcher run in the background; the delivery log is fetched when
    // the endpoint is opened, so reload until the fan-out row appears (the payment itself already
    // succeeded through the API)
    await expect(async () => {
      await page.reload();
      const endpoints = page.getByRole("list", { name: "Webhook endpoints" });
      await expect(endpoints.getByText(endpointUrl)).toBeVisible();
      await endpoints.getByRole("button", { name: "View deliveries" }).first().click();
      await expect(page.getByRole("list", { name: "Webhook deliveries" })).toContainText(
        "payment_intent.succeeded",
        { timeout: 5_000 },
      );
    }).toPass({ timeout: 60_000, intervals: [2_000] });

    // the receiver really got the signed payload: the outbox relay, the dispatcher and the HTTP
    // attempt all ran, and the Standard Webhooks id identifies the event
    await expect.poll(() => receiver.received().length, { timeout: 30_000 }).toBeGreaterThan(0);
    expect(receiver.received()[0]?.webhookId).toMatch(/^evt_/);
    expect(receiver.received()[0]?.body).toContain("payment_intent.succeeded");

    const delivery = page
      .getByRole("list", { name: "Webhook deliveries" })
      .getByRole("listitem")
      .filter({ hasText: "payment_intent.succeeded" })
      .first();
    // the dispatcher records the attempt after the receiver answers; the retry API refuses a
    // delivery that is still pending, so wait for the delivered state first
    await expect(delivery.getByText("succeeded", { exact: true })).toBeVisible({ timeout: 30_000 });
    await delivery.getByRole("button", { name: "Resend" }).click();
    await expect(page.getByText(/queued for another attempt/)).toBeVisible();
  });
});
