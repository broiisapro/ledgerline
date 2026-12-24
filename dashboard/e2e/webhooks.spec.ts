import { expect, isSignedWith, test } from "./receiver";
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

    // the receiver really got the signed payload: the outbox relay, the dispatcher and the HTTP
    // attempt all ran, and the Standard Webhooks id identifies the event
    await expect.poll(() => receiver.received().length, { timeout: 60_000 }).toBeGreaterThan(0);
    expect(receiver.received()[0]?.webhookId).toMatch(/^evt_/);
    expect(receiver.received()[0]?.body).toContain("payment_intent.succeeded");

    // the delivery log is fetched when the endpoint is opened, so reload until the card shows the
    // delivered state; the retry API refuses a delivery that is still pending
    await expect(async () => {
      await page.reload();
      const endpoints = page.getByRole("list", { name: "Webhook endpoints" });
      await expect(endpoints.getByText(endpointUrl)).toBeVisible();
      await endpoints.getByRole("button", { name: "View deliveries" }).first().click();
      const delivery = page
        .getByRole("list", { name: "Webhook deliveries" })
        .getByRole("listitem")
        .filter({ hasText: "payment_intent.succeeded" })
        .first();
      await expect(delivery.getByText("succeeded", { exact: true })).toBeVisible({ timeout: 5_000 });
    }).toPass({ timeout: 60_000, intervals: [2_000] });

    const delivery = page
      .getByRole("list", { name: "Webhook deliveries" })
      .getByRole("listitem")
      .filter({ hasText: "payment_intent.succeeded" })
      .first();
    await delivery.getByRole("button", { name: "Resend" }).click();
    await expect(page.getByText(/queued for another attempt/)).toBeVisible();
  });
  test("rotate the signing secret: deliveries are signed with the old and the new one", async ({ page, receiver }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Webhooks" }).click();
    await page.getByRole("button", { name: "Create endpoint" }).click();
    const create = page.getByRole("dialog", { name: "Create webhook endpoint" });
    await create.getByLabel("Endpoint URL").fill(receiver.url);
    await create.getByRole("button", { name: "Create endpoint" }).click();
    const first = page.getByRole("dialog", { name: "Signing secret", exact: true });
    const oldSecret = await first.locator("code").innerText();
    await first.getByRole("button", { name: "Close" }).click();

    const endpoint = page
      .getByRole("list", { name: "Webhook endpoints" })
      .getByRole("listitem")
      .filter({ hasText: receiver.url });
    await endpoint.getByRole("button", { name: "Rotate secret" }).click();
    await page
      .getByRole("dialog", { name: "Rotate signing secret" })
      .getByRole("button", { name: "Rotate secret" })
      .click();
    const reveal = page.getByRole("dialog", { name: "New signing secret" });
    const newSecret = await reveal.locator("code").innerText();
    expect(newSecret).toMatch(/^whsec_/);
    expect(newSecret).not.toBe(oldSecret);
    await expect(reveal.getByText(/The previous secret works until/)).toBeVisible();
    await reveal.getByRole("button", { name: "Close" }).click();
    await expect(page.getByText(newSecret)).toHaveCount(0);

    await confirmPayment(page, 6_400);
    await expect.poll(() => receiver.received().length, { timeout: 60_000 }).toBeGreaterThan(0);
    const delivery = receiver.received()[0];
    if (delivery === undefined) {
      throw new Error("no delivery arrived");
    }
    expect(isSignedWith(delivery, newSecret)).toBe(true);
    expect(isSignedWith(delivery, oldSecret)).toBe(true);
  });

  test("the seeded endpoint shows a delivered payment_intent.succeeded", async ({ page }) => {
    await signIn(page);
    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Webhooks" }).click();
    await expect(page.getByRole("heading", { name: "Webhooks" })).toBeVisible();

    // The seed registered this endpoint before the first charge and registered its whsec_ with
    // the compose sink, so at least one signed delivery succeeded.
    const endpoints = page.getByRole("list", { name: "Webhook endpoints" });
    const seeded = endpoints.getByRole("listitem").filter({ hasText: "http://webhook-sink:8090/hooks" });
    await expect(seeded.first()).toBeVisible();
    await seeded.first().getByRole("button", { name: "View deliveries" }).click();

    const deliveries = page.getByRole("list", { name: "Webhook deliveries" });
    await expect(deliveries).toContainText("payment_intent.succeeded");
    await expect(deliveries.getByText("succeeded", { exact: true }).first()).toBeVisible({ timeout: 30_000 });
  });
});
