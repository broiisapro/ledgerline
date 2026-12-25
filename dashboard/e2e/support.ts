import type { Page } from "@playwright/test";

/** The demo merchant the compose `seed` service creates (FR-1.31, issue #126). */
export const DEMO_EMAIL = "demo@ledgerline.test";
export const DEMO_PASSWORD = process.env.LEDGERLINE_E2E_PASSWORD || "demo-password";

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
export async function confirmPayment(
  page: Page,
  amountMinor: number,
  currency = "CAD",
  metadata: Record<string, string> = {},
  paymentMethod = "pm_test_visa",
): Promise<string> {
  const intent = await apiPost<{ id: string }>(page, "/v1/payment_intents", {
    amount_minor: amountMinor,
    currency,
    metadata,
  });
  await apiPost(page, `/v1/payment_intents/${intent.id}/confirm`, { payment_method: paymentMethod });
  return intent.id;
}

/** A session-authenticated read through the browser context, for finding seeded data. */
export async function apiGet<T>(page: Page, path: string): Promise<T> {
  const response = await page.context().request.get(path, {
    headers: { Accept: "application/json", "Ledgerline-Version": API_VERSION },
  });
  if (!response.ok()) {
    throw new Error(`GET ${path} answered ${response.status()}: ${await response.text()}`);
  }
  return (await response.json()) as T;
}

interface SeededIntent {
  id: string;
  description?: string;
  state: string;
  refunds?: { total_minor: number; count: number };
}

interface SeededTimelineItem {
  type: string;
  summary: string;
  entry_id?: string;
}

/**
 * A seeded payment that has both a PENDING capture and its POSTED settlement: its description
 * starts with "Demo order" and its timeline carries two ledger entries. The newest seeded days are
 * already reconciled, so the first such intent is the one the timeline test opens.
 */
export async function seededSettledPaymentId(page: Page): Promise<string> {
  const page_ = await apiGet<{ data: SeededIntent[] }>(
    page,
    "/v1/payment_intents?status=succeeded&limit=100",
  );
  const candidates = page_.data.filter((intent) => intent.description?.startsWith("Demo order"));
  for (const candidate of candidates) {
    const timeline = await apiGet<{ data: SeededTimelineItem[] }>(
      page,
      `/v1/payment_intents/${candidate.id}/timeline`,
    );
    const entries = timeline.data.filter((item) => item.type === "ledger_entry");
    if (entries.length >= 2) {
      return candidate.id;
    }
  }
  throw new Error("the seed has no settled payment (two ledger entries) to open");
}

/** The reconciliation run with exactly three breaks, the seeded corrupted day. */
export async function seededBreakRunId(page: Page): Promise<string> {
  const runs = await apiGet<{ data: Array<{ id: string; breaks_count: number; settlement_date: string }> }>(
    page,
    "/v1/reconciliation/runs?limit=100",
  );
  const broken = runs.data.find((run) => run.breaks_count === 3);
  if (broken === undefined) {
    throw new Error("the seed has no reconciliation run with three breaks");
  }
  return broken.id;
}
