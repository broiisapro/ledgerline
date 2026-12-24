import { expect, test, type Locator, type Page } from "@playwright/test";

import { signIn } from "./support";

/** Asks for money through the form and returns the new request's id, from its own page. */
async function askForMoney(page: Page, payer: string, amount: string): Promise<string> {
  await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Money requests" }).click();
  await page.getByRole("button", { name: "New request" }).click();
  const form = page.getByRole("dialog", { name: "New money request" });
  await form.getByLabel("Payer").fill(payer);
  await form.getByLabel("Amount").fill(amount);
  await form.getByLabel(/^Memo/).fill("Lunch");
  await form.getByRole("button", { name: "Send request" }).click();

  await expect(page.getByText(`Asked ${payer} for`)).toBeVisible();
  await expect(page.getByRole("row", { name: new RegExp(payer) }).getByText("requested", { exact: true })).toBeVisible();
  await page.getByRole("link", { name: "View the request" }).click();
  const title = page.getByRole("heading", { level: 1, name: /^mr_/ });
  await expect(title).toBeVisible();
  return title.innerText();
}

/** Answers as the payer in the simulator and waits until the API has heard it from the rail. */
async function answerAsPayer(page: Page, id: string, answer: "Accept" | "Decline", status: string): Promise<void> {
  await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Simulator" }).click();
  await page.getByRole("button", { name: `${answer} ${id}` }).click();
  const answers = page.getByRole("list", { name: "Answers sent" });
  await expect(answers.getByText(`is now ${status}`)).toBeVisible({ timeout: 30_000 });
  await answers.getByRole("link", { name: id }).click();
  await expect(page.getByRole("heading", { level: 1, name: id })).toBeVisible();
}

function field(page: Page, label: string): Locator {
  return page.locator("dl > div").filter({ has: page.getByText(label, { exact: true }) }).locator("dd");
}

test.describe("money requests over the simulated rail", () => {
  test("an accepted request reaches the books", async ({ page }) => {
    await signIn(page);
    const id = await askForMoney(page, `accepts-${crypto.randomUUID()}@example.test`, "25.10");
    await expect(page.getByText("$25.10")).toBeVisible();
    await expect(field(page, "Pending ledger entry")).toHaveText("—");

    await answerAsPayer(page, id, "Accept", "accepted");

    await expect(page.getByText("accepted", { exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: "Cancel request" })).toHaveCount(0);
    await field(page, "Pending ledger entry").getByRole("link").click();
    await expect(page).toHaveURL(/\/ledger\?entry=/);
    await expect(page.getByText("$25.10").first()).toBeVisible();
  });

  test("a declined request books nothing", async ({ page }) => {
    await signIn(page);
    const id = await askForMoney(page, `declines-${crypto.randomUUID()}@example.test`, "12");

    await answerAsPayer(page, id, "Decline", "declined");

    await expect(page.getByText(/^declined: \w+/)).toBeVisible();
    await expect(field(page, "Pending ledger entry")).toHaveText("—");
  });

  test("a cancelled request can no longer be answered", async ({ page }) => {
    await signIn(page);
    const id = await askForMoney(page, `cancelled-${crypto.randomUUID()}@example.test`, "8.05");

    await page.getByRole("button", { name: "Cancel request" }).click();
    await page
      .getByRole("dialog", { name: "Cancel this money request?" })
      .getByRole("button", { name: "Cancel request" })
      .click();
    await expect(page.getByText("Money request cancelled.")).toBeVisible();
    await expect(page.getByText("cancelled", { exact: true })).toBeVisible();

    await page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name: "Simulator" }).click();
    const payersBank = page.getByRole("region", { name: "Payer's bank" });
    await expect(payersBank.getByText("Loading the waiting requests…")).toHaveCount(0);
    await expect(payersBank.getByRole("alert")).toHaveCount(0);
    await expect(payersBank.getByRole("button", { name: `Accept ${id}` })).toHaveCount(0);
  });
});
