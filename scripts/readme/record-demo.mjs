#!/usr/bin/env node
/**
 * Records the README's demo story with Playwright and writes one
 * WebM video to the directory given as the first argument. The wrapper `record-demo.sh` converts
 * it to `assets/readme/ledgerline-demo.gif`.
 *
 * The story is performed against a freshly seeded compose stack: sign in, create a test payment in
 * the Simulator console, watch its timeline fill in, see the webhook delivery the reference sink
 * accepted after verifying the signature, approve a payment the risk check held, ask a payer for
 * money and accept the request as their bank, advance the simulated clock, reconcile the payment's
 * business day, see its settlement entry POSTED, see the scheduled payout paid, open the daily
 * report, and end on the trial balance's "All layers balance".
 *
 * The recorder never reads or prints the demo password: it signs in through the real
 * `POST /auth/login` endpoint with the browser context's request client, so no credential is typed
 * on camera and the login screen's documented-credential hint never appears. It adds a caption
 * banner to the page (a recording overlay, not product UI) so the GIF explains itself.
 */
import { mkdirSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";

const repoRoot = process.env.LEDGERLINE_REPO_ROOT ?? fileURLToPath(new URL("../../", import.meta.url));
const require = createRequire(path.join(repoRoot, "dashboard/package.json"));
const { chromium } = require("@playwright/test");

const BASE_URL = (process.env.LEDGERLINE_BASE_URL ?? "http://localhost:8080").replace(/\/+$/, "");
const SINK_URL = (process.env.LEDGERLINE_WEBHOOK_SINK_URL ?? "").replace(/\/+$/, "");
const EMAIL = process.env.LEDGERLINE_DEMO_EMAIL ?? "demo@ledgerline.test";
const PASSWORD = process.env.LEDGERLINE_DEMO_PASSWORD ?? "demo-password";
const OUT_DIR = process.argv[2];

if (OUT_DIR === undefined) {
  console.error("[readme] usage: record-demo.mjs <video-dir>");
  process.exit(1);
}
mkdirSync(OUT_DIR, { recursive: true });

const VIEWPORT = { width: 1280, height: 800 };
const PAUSE = 1100;

function sleep(page, milliseconds) {
  return page.waitForTimeout(milliseconds);
}

/** The recording-only caption bar, above the always-present compliance footer. */
async function caption(page, text) {
  await page.evaluate((value) => {
    let element = document.getElementById("readme-caption");
    if (element === null) {
      element = document.createElement("div");
      element.id = "readme-caption";
      Object.assign(element.style, {
        position: "fixed",
        left: "50%",
        bottom: "56px",
        transform: "translateX(-50%)",
        zIndex: "9999",
        background: "rgba(15, 23, 42, 0.94)",
        color: "#f8fafc",
        font: "600 20px/1.35 ui-sans-serif, system-ui, -apple-system, sans-serif",
        padding: "12px 22px",
        borderRadius: "10px",
        boxShadow: "0 8px 24px rgba(0, 0, 0, 0.28)",
        maxWidth: "900px",
        textAlign: "center",
        pointerEvents: "none",
      });
      document.body.appendChild(element);
      // room to scroll the last item of a page above the caption
      document.body.style.paddingBottom = "360px";
    }
    element.textContent = value;
  }, text);
}

/** Scrolls to the top of an element, so the caption bar at the bottom doesn't cover it. */
async function show(locator) {
  await locator.evaluate((element) => {
    element.style.scrollMarginTop = "24px";
    element.scrollIntoView({ block: "start" });
  });
}

async function apiJson(page, route) {
  const response = await page.context().request.get(`${BASE_URL}${route}`, {
    headers: { Accept: "application/json", "Ledgerline-Version": "2027-02-01" },
  });
  if (!response.ok()) {
    throw new Error(`GET ${route} answered ${response.status()}: ${await response.text()}`);
  }
  return response.json();
}

async function apiPost(page, route, data) {
  const cookies = await page.context().cookies();
  const response = await page.context().request.post(`${BASE_URL}${route}`, {
    headers: {
      "Content-Type": "application/json",
      "Idempotency-Key": `ik_${crypto.randomUUID()}`,
      "Ledgerline-Version": "2027-02-01",
      "X-CSRF-Token": cookies.find((cookie) => cookie.name === "ll_csrf")?.value ?? "",
    },
    data,
  });
  if (!response.ok()) {
    throw new Error(`POST ${route} answered ${response.status()}: ${await response.text()}`);
  }
  return response.json();
}

async function waitFor(page, what, check, timeoutMs = 45_000) {
  const deadline = Date.now() + timeoutMs;
  let last = "not ready";
  while (Date.now() < deadline) {
    try {
      if (await check()) {
        return;
      }
    } catch (error) {
      last = String(error);
    }
    await sleep(page, 500);
  }
  throw new Error(`${what} did not happen within ${timeoutMs} ms: ${last}`);
}

const browser = await chromium.launch({ headless: false });
const context = await browser.newContext({
  viewport: VIEWPORT,
  recordVideo: { dir: OUT_DIR, size: VIEWPORT },
  baseURL: BASE_URL,
});

try {
  const page = await context.newPage();
  const videoStart = Date.now();
  page.setDefaultTimeout(30_000);

  // Sign in through the real endpoint; the cookie jar is shared with the browser context.
  const login = await context.request.post(`${BASE_URL}/auth/login`, {
    headers: { Accept: "application/json", "Content-Type": "application/json" },
    data: { email: EMAIL, password: PASSWORD },
  });
  if (!login.ok()) {
    throw new Error(`POST /auth/login answered ${login.status()}: ${await login.text()}`);
  }

  await page.goto("/");
  await page.getByRole("navigation", { name: "Sections" }).waitFor();
  await page.getByRole("row", { name: /pi_/ }).first().waitFor();
  await caption(page, "Signed in as the demo merchant");
  // the wrapper cuts the blank page the video starts with
  writeFileSync(path.join(OUT_DIR, "lead-seconds"), ((Date.now() - videoStart) / 1000).toFixed(2));
  await sleep(page, 2200);

  // 0. The demo's payout schedule is manual; turn on the daily run so the flow can end on a paid
  //    payout without a scripted API call.
  await page.getByRole("link", { name: "Payouts" }).click();
  await page.getByRole("heading", { name: "Payouts" }).waitFor();
  await page.getByRole("button", { name: "Edit schedule" }).click();
  await page.getByLabel("Mode").selectOption("daily");
  await page.getByLabel("Hour (UTC)").fill("6");
  await caption(page, "Payout schedule: daily at 06:00 UTC");
  await sleep(page, PAUSE);
  await page.getByRole("button", { name: "Save schedule" }).click();
  await page.getByText(/Daily at 06:00 UTC/).waitFor();
  await sleep(page, 600);

  // 1. Create a payment in the Simulator console.
  await page.getByRole("link", { name: "Simulator" }).click();
  await page.getByRole("heading", { name: "Simulator console" }).waitFor();
  await page.getByLabel("Amount (minor units)").fill("4250");
  await page.getByLabel("Test payment method").selectOption("pm_test_visa");
  await caption(page, "Create a test payment in the Simulator console");
  await sleep(page, PAUSE);
  await page.getByRole("button", { name: "Create payment" }).click();

  const paymentLink = page.getByRole("link", { name: /^pi_/ });
  await paymentLink.waitFor();
  const paymentId = (await paymentLink.textContent()).trim();
  const intent = await apiJson(page, `/v1/payment_intents/${paymentId}`);
  const businessDate = String(intent.created_at).slice(0, 10);

  // 2. The timeline fills in: processing -> succeeded, PENDING capture entry.
  await paymentLink.click();
  const timeline = page.getByRole("list", { name: "Payment timeline" });
  await timeline.waitFor();
  await page.getByText("PENDING capture entry posted").waitFor();
  await caption(page, "The timeline fills in: processing → succeeded, PENDING capture");
  await show(timeline);
  await sleep(page, PAUSE);

  const pendingEntry = timeline
    .locator("li")
    .filter({ hasText: "PENDING capture entry posted" })
    .first();
  await pendingEntry.getByRole("button", { name: /Show postings/ }).click();
  await sleep(page, PAUSE);

  // 3. The webhook delivery, verified by the reference sink.
  await waitFor(page, "the delivered webhook", async () => {
    const body = await apiJson(page, `/v1/payment_intents/${paymentId}/timeline`);
    return body.data.some(
      (item) => item.type === "webhook_delivery" && String(item.summary).includes("delivered"),
    );
  });
  await page.reload();
  await page.getByRole("list", { name: "Payment timeline" }).waitFor();
  const delivery = page
    .getByRole("list", { name: "Payment timeline" })
    .locator("li")
    .filter({ hasText: /payment_intent\.succeeded delivered/ })
    .first();
  await delivery.getByRole("button", { name: /Show delivery attempts/ }).click();
  await delivery.getByText("HTTP 204").waitFor();
  await caption(page, "Webhook delivered — the reference sink verified the signature (HTTP 204)");
  await show(delivery);
  await sleep(page, 2400);

  // 4. A payment the risk check holds: the card's country and the buyer's country differ. The
  //    simulator console has no fields for them, so the payment comes from the API.
  const held = await apiPost(page, "/v1/payment_intents", {
    amount_minor: 4200,
    currency: "CAD",
    metadata: { simulated_card_country: "US", simulated_ip_country: "CA" },
  });
  await apiPost(page, `/v1/payment_intents/${held.id}/confirm`, { payment_method: "pm_test_visa" });
  await page.getByRole("link", { name: "Payments", exact: true }).click();
  const heldRow = page.getByRole("row", { name: new RegExp(held.id) });
  await heldRow.getByText("in review").waitFor();
  await caption(page, "A US card used from Canada: the risk check holds the payment");
  await sleep(page, 1600);
  await heldRow.getByRole("link", { name: held.id }).click();
  const riskCheck = page.getByRole("region", { name: "Risk check" });
  await riskCheck.getByText("REVIEW", { exact: true }).waitFor();
  await caption(page, "The rule that fired, with its inputs. Nothing has been charged yet");
  await show(riskCheck);
  await sleep(page, 2400);
  await caption(page, "A person decides");
  await page.getByRole("button", { name: "Approve", exact: true }).click();
  await sleep(page, 700);
  await page
    .getByRole("dialog", { name: "Approve payment" })
    .getByRole("button", { name: "Approve and charge" })
    .click();
  const approved = page.getByText("Approved. The payment succeeded.");
  await approved.waitFor();
  await caption(page, "Approved, then charged once");
  await sleep(page, 2000);

  // 5. Ask a payer for money and accept as their bank.
  await page.getByRole("link", { name: "Money requests" }).click();
  await caption(page, "Ask a payer for money over the simulated bank rail");
  await page.getByRole("button", { name: "New request" }).click();
  const requestForm = page.getByRole("dialog", { name: "New money request" });
  await requestForm.getByLabel("Payer").fill("payer@example.test");
  await requestForm.getByLabel("Amount").fill("25.10");
  await requestForm.getByLabel(/^Memo/).fill("Lunch");
  await sleep(page, PAUSE);
  await requestForm.getByRole("button", { name: "Send request" }).click();
  await page.getByRole("link", { name: "View the request" }).click();
  const requestTitle = page.getByRole("heading", { level: 1, name: /^mr_/ });
  await requestTitle.waitFor();
  const requestId = (await requestTitle.innerText()).trim();
  await sleep(page, PAUSE);
  await page.getByRole("link", { name: "Simulator" }).click();
  const accept = page.getByRole("button", { name: `Accept ${requestId}` });
  await accept.waitFor();
  await accept.evaluate((element) => element.scrollIntoView({ block: "center" }));
  await caption(page, "Accept it as the payer's bank");
  await sleep(page, PAUSE);
  await accept.click();
  const answers = page.getByRole("list", { name: "Answers sent" });
  await answers.getByText("is now accepted").waitFor();
  await sleep(page, 700);
  await answers.getByRole("link", { name: requestId }).click();
  await requestTitle.waitFor();
  await page.getByText("accepted", { exact: true }).waitFor();
  await caption(page, "Accepted: the money is in the ledger");
  await sleep(page, 2200);

  // 6. Advance the simulated clock.
  await page.getByRole("link", { name: "Simulator" }).click();
  await page.getByRole("heading", { name: "Simulated clock" }).waitFor();
  await caption(page, "Advance the simulated clock");
  await page.getByRole("button", { name: "1 hour" }).click();
  await sleep(page, 500);
  await page.getByRole("button", { name: "Advance clock" }).click();
  await page.getByText(/Clock advanced by 3600 s/).waitFor();
  await sleep(page, 1200);

  // 7. Reconcile the payment's business day.
  await page.getByLabel("Settlement date (UTC)").fill(businessDate);
  await caption(page, `Reconcile the payment's business day (${businessDate})`);
  await page.getByRole("button", { name: "Run settlement" }).click();
  await page.getByText(`Settlement file for ${businessDate}`).waitFor();
  await page.getByRole("button", { name: "Run reconciliation" }).click();
  const reconciliation = page.getByText(/Reconciliation rr_/);
  await reconciliation.waitFor();
  await reconciliation.evaluate((element) => element.scrollIntoView({ block: "center" }));
  const summary = (await reconciliation.textContent()) ?? "";
  const matched = Number(/(\d+) matched/.exec(summary)?.[1] ?? "0");
  if (matched < 1) {
    throw new Error(`reconciliation matched no records: ${summary}`);
  }
  await sleep(page, 2400);

  // 8. The settlement entry is POSTED.
  await page.goto(`/payments/${paymentId}`);
  const postedTimeline = page.getByRole("list", { name: "Payment timeline" });
  await postedTimeline.waitFor();
  const settlement = postedTimeline
    .locator("li")
    .filter({ hasText: "settlement entry posted" })
    .first();
  await settlement.getByRole("button", { name: /Show postings/ }).click();
  await settlement.getByText("POSTED").first().waitFor();
  await caption(page, "The settlement entry is POSTED");
  await show(settlement);
  await sleep(page, 2400);

  // 9. The scheduled payout is paid.
  await page.getByRole("link", { name: "Simulator" }).click();
  await page.getByRole("heading", { name: "Simulated clock" }).waitFor();
  await caption(page, "Advance to the next payout run");
  await page.getByRole("button", { name: "1 day" }).click();
  await sleep(page, 500);
  await page.getByRole("button", { name: "Advance clock" }).click();
  const advanced = page.getByText(/Clock advanced by 86400 s/);
  await advanced.waitFor();
  const advancedAt = Date.parse(
    (await advanced.locator("time").getAttribute("datetime")) ?? new Date().toISOString(),
  );
  await sleep(page, 1200);

  await page.getByRole("link", { name: "Payouts" }).click();
  await page.getByRole("heading", { name: "Payouts" }).waitFor();
  await caption(page, "The daily payout run starts");
  await waitFor(page, "a payout created by the advance and paid", async () => {
    const body = await apiJson(page, "/v1/payouts?status=paid&limit=20");
    return body.data.some((payout) => Date.parse(payout.created_at) >= advancedAt - 60_000);
  });
  await page.getByLabel("Status").selectOption("paid");
  await sleep(page, 600);
  const paid = page.getByRole("row", { name: /paid/ }).first();
  await paid.scrollIntoViewIfNeeded();
  await caption(page, "Payout paid");
  await sleep(page, 2400);

  // 10. The daily report.
  await page.getByRole("link", { name: "Reports" }).click();
  const chart = page.getByRole("img", { name: "Net per day in CAD" });
  await chart.waitFor();
  await caption(page, "The daily report: totals, net per day and a table");
  await show(page.getByRole("region", { name: "CAD", exact: true }));
  await sleep(page, 2600);

  // 11. The trial balance still balances across every layer.
  await page.getByRole("link", { name: "Ledger explorer" }).click();
  await caption(page, "The trial balance nets to zero in every layer");
  const balance = page.getByRole("status").filter({ hasText: /^All layers balance$/ });
  await balance.waitFor();
  await show(balance);
  await sleep(page, 5000);

  const sink = SINK_URL === "" ? "" : `; sink ${SINK_URL}`;
  console.log(`[readme] recorded ${paymentId} on ${businessDate}${sink}`);
} finally {
  await context.close();
  await browser.close();
}
