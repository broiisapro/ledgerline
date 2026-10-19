import type { Page } from "@playwright/test";

/** The merchant `e2e/fixtures/demo-merchant.sql` provisions; the Wave 3 seed replaces it. */
export const DEMO_EMAIL = "demo@ledgerline.test";
export const DEMO_PASSWORD = process.env.LEDGERLINE_E2E_PASSWORD ?? "demo-password";

export const FOOTER_TEXT = "Simulation only. No real card data. Not PCI scope.";
export const API_VERSION = "2027-02-01";

/** Signs the demo merchant in through the real login screen and waits for the shell. */
export async function signIn(page: Page): Promise<void> {
  await page.goto("/");
  await page.getByLabel("Email").fill(DEMO_EMAIL);
  await page.getByLabel("Password").fill(DEMO_PASSWORD);
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.getByRole("navigation", { name: "Sections" }).waitFor();
}

/** The session CSRF token, which the dashboard's own client uses on every mutation. */
export async function csrfToken(page: Page): Promise<string> {
  const cookies = await page.context().cookies();
  return cookies.find((cookie) => cookie.name === "ll_csrf")?.value ?? "";
}

/**
 * A session-authenticated API request through the browser context: the `ll_session` cookie comes
 * from the context jar, and the CSRF header from the token login set. Used to build fixtures (a
 * confirmed payment) that the UI then has to show.
 */
export async function apiPost<T = Record<string, unknown>>(page: Page, path: string, data: unknown): Promise<T> {
  const response = await page.context().request.post(path, {
    headers: {
      "Content-Type": "application/json",
      "Idempotency-Key": `ik_${crypto.randomUUID()}`,
      "Ledgerline-Version": API_VERSION,
      "X-CSRF-Token": await csrfToken(page),
    },
    data,
  });
  if (!response.ok()) {
    throw new Error(`POST ${path} answered ${response.status()}: ${await response.text()}`);
  }
  return (await response.json()) as T;
}

/** Creates and confirms one payment intent, the way the simulator console will. */
export async function confirmPayment(page: Page, amountMinor: number, currency = "CAD"): Promise<string> {
  const intent = await apiPost<{ id: string }>(page, "/v1/payment_intents", {
    amount_minor: amountMinor,
    currency,
  });
  await apiPost(page, `/v1/payment_intents/${intent.id}/confirm`, { payment_method: "pm_test_visa" });
  return intent.id;
}
