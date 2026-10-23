#!/usr/bin/env node
/**
 * The PRD §12 smoke check against the compose stack.
 *
 * It provisions a fresh merchant for itself (so it is repeatable on a seeded database), then
 * exercises the public API end to end: a payment, an idempotent replay, a reused key, a signed
 * webhook delivery verified by the sink's reference Standard Webhooks verifier, a partial refund,
 * settlement reconciliation, a paid payout and a zero trial balance. With `--inject-breaks` it adds
 * a second, fresh business day with exactly one charge and turns on phantom + duplicate + skew
 * settlement corruption, expecting exactly one break of each kind.
 *
 * Every line it prints is part of the definition of done and must keep its exact shape. A mismatch
 * prints the reason and exits non-zero.
 */
import { execFileSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { randomUUID } from "node:crypto";

const BASE_URL = stripSlash(process.env.LEDGERLINE_BASE_URL ?? "http://localhost:8080");
const SINK_URL = stripSlash(
  process.env.LEDGERLINE_WEBHOOK_SINK_URL
    ?? `http://localhost:${process.env.LEDGERLINE_WEBHOOK_SINK_PORT ?? "8090"}`,
);
const WEBHOOK_ENDPOINT_URL = process.env.LEDGERLINE_WEBHOOK_ENDPOINT_URL
  ?? "http://webhook-sink:8090/hooks";
const COMPOSE_PROJECT = process.env.LEDGERLINE_COMPOSE_PROJECT ?? "ledgerline";
const DEMO_PASSWORD = process.env.LEDGERLINE_DEMO_PASSWORD ?? "demo-password";
const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const INJECT_BREAKS = process.argv.includes("--inject-breaks");
const UNKNOWN_ARGUMENT = process.argv.slice(2).find((arg) => arg !== "--inject-breaks");

function stripSlash(value) {
  return value.replace(/\/+$/, "");
}

function idempotencyKey() {
  return `ik_${randomUUID().replaceAll("-", "")}`;
}

function fail(message) {
  console.error(`[smoke] FAIL ${message}`);
  process.exit(1);
}

function assert(condition, message) {
  if (!condition) {
    fail(message);
  }
}

function sleep(milliseconds) {
  return new Promise((resolve) => setTimeout(resolve, milliseconds));
}

async function request(method, url, { body, headers = {} } = {}) {
  const init = { method, headers: { Accept: "application/json, application/problem+json", ...headers } };
  if (body !== undefined) {
    init.body = typeof body === "string" ? body : JSON.stringify(body);
    init.headers["Content-Type"] = "application/json";
  }
  const response = await fetch(url, init);
  const text = await response.text();
  let parsed;
  try {
    parsed = text === "" ? undefined : JSON.parse(text);
  } catch {
    parsed = undefined;
  }
  return {
    status: response.status,
    headers: Object.fromEntries(response.headers.entries()),
    cookies: response.headers.getSetCookie?.() ?? [],
    text,
    body: parsed,
  };
}

function api(method, path, options) {
  return request(method, `${BASE_URL}${path}`, options);
}

function expect(response, statuses, what) {
  if (!statuses.includes(response.status)) {
    const code = response.body?.code ? ` ${response.body.code}` : "";
    fail(`${what} answered ${response.status}${code}: ${response.text.slice(0, 500)}`);
  }
  return response;
}

/** A bearer-authenticated call with a fresh idempotency key for mutations. */
async function keyed(method, path, body) {
  const headers = {};
  if (method !== "GET") {
    headers["Idempotency-Key"] = idempotencyKey();
  }
  const response = await api(method, path, { body, headers });
  return expect(response, method === "GET" ? [200] : [200, 201], `${method} ${path}`);
}

function merchantHeaders(apiKey) {
  return { Authorization: `Bearer ${apiKey}` };
}

async function bearer(method, path, apiKey, body) {
  const headers = merchantHeaders(apiKey);
  if (method !== "GET") {
    headers["Idempotency-Key"] = idempotencyKey();
  }
  const response = await api(method, path, { body, headers });
  return expect(response, method === "GET" ? [200] : [200, 201], `${method} ${path}`);
}

/** Provisions a merchant through the compose seed service and logs it in for /sim-control. */
async function provision() {
  if (process.env.LEDGERLINE_SMOKE_API_KEY) {
    const email = process.env.LEDGERLINE_SMOKE_EMAIL ?? "demo@ledgerline.test";
    const password = process.env.LEDGERLINE_SMOKE_PASSWORD ?? DEMO_PASSWORD;
    return { apiKey: process.env.LEDGERLINE_SMOKE_API_KEY, email, password };
  }
  const email = `smoke+${Date.now()}-${randomUUID().slice(0, 8)}@ledgerline.test`;
  const password = `smoke-${randomUUID()}`;
  const args = [
    "compose", "-p", COMPOSE_PROJECT, "run", "--rm", "--no-deps", "-T",
    "-e", "LEDGERLINE_SEED_MODE=provision",
    "-e", `LEDGERLINE_SEED_EMAIL=${email}`,
    "-e", `LEDGERLINE_SEED_PASSWORD=${password}`,
    "seed",
  ];
  let output;
  try {
    output = execFileSync("docker", args, {
      cwd: REPO_ROOT,
      encoding: "utf8",
      env: process.env,
      maxBuffer: 16 * 1024 * 1024,
      stdio: ["ignore", "pipe", "pipe"],
    });
  } catch (error) {
    fail(`cannot provision a merchant through docker compose: ${error.stderr ?? error.message}`);
  }
  const line = output.split(/\r?\n/).reverse().find((item) => item.startsWith("SEED RESULT: "));
  if (line === undefined) {
    fail(`the seed did not print a merchant: ${output.slice(-1000)}`);
  }
  const result = JSON.parse(line.slice("SEED RESULT: ".length));
  return { apiKey: result.api_key, email: result.email, password };
}

/** Logs in and returns the cookie header plus the CSRF token mutating session calls require. */
async function login(email, password) {
  const response = expect(
    await api("POST", "/auth/login", { body: { email, password } }),
    [200],
    "POST /auth/login",
  );
  const csrfToken = response.body?.csrf_token;
  assert(typeof csrfToken === "string" && csrfToken.length > 0, "login returned no csrf_token");
  const cookies = new Map();
  for (const header of response.cookies) {
    const pair = header.split(";")[0];
    const equals = pair.indexOf("=");
    if (equals > 0) {
      cookies.set(pair.slice(0, equals).trim(), pair.slice(equals + 1).trim());
    }
  }
  assert(cookies.has("ll_session"), "login set no ll_session cookie");
  const cookieHeader = [...cookies.entries()].map(([name, value]) => `${name}=${value}`).join("; ");
  return { cookies: cookieHeader, csrfToken };
}

async function session(sessionState, method, path, body) {
  const response = await api(method, path, {
    body,
    headers: {
      Cookie: sessionState.cookies,
      "X-CSRF-Token": sessionState.csrfToken,
    },
  });
  return expect(response, [200], `${method} ${path}`);
}

async function advanceSeconds(sessionState, seconds) {
  const response = await session(sessionState, "POST", "/sim-control/clock/advance", {
    duration_seconds: seconds,
  });
  const now = new Date(response.body.now);
  // The demo's clock is ahead of wall time; the sink's reference verifier needs the same time for
  // its five-minute tolerance.
  expect(
    await request("PUT", `${SINK_URL}/config/clock`, { body: { now: now.toISOString() } }),
    [200],
    "PUT /config/clock",
  );
  return now;
}

/** The next UTC midnight plus six hours, the demo's fixed daily start. */
function nextDayAtSix(date) {
  return new Date(Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), date.getUTCDate() + 1, 6, 0, 0));
}

async function advanceTo(sessionState, from, target) {
  const seconds = Math.round((target.getTime() - from.getTime()) / 1000);
  assert(seconds >= 1, `cannot move the simulated clock backwards to ${target.toISOString()}`);
  return advanceSeconds(sessionState, seconds);
}

function businessDate(date) {
  return date.toISOString().slice(0, 10);
}

async function waitForApi() {
  let last = "";
  for (let attempt = 0; attempt < 60; attempt++) {
    try {
      const response = await api("GET", "/actuator/health");
      if (response.status === 200 && response.body?.status === "UP") {
        return;
      }
      last = `status ${response.status} ${response.text.slice(0, 200)}`;
    } catch (error) {
      last = String(error);
    }
    await sleep(1000);
  }
  fail(`the API is not healthy: ${last}`);
}

async function accountId(apiKey, name) {
  const page = await bearer("GET", "/v1/ledger/accounts?currency=CAD&limit=100", apiKey);
  const account = page.body.data.find((item) => item.name === name);
  assert(account !== undefined, `the chart of accounts has no ${name}`);
  return account.id;
}

/** A balanced opening entry that gives the fresh merchant available funds for its refund. */
async function fundMerchant(apiKey) {
  const capital = await bearer("POST", "/v1/ledger/accounts", apiKey, {
    type: "ASSET",
    currency: "CAD",
    name: "smoke_capital",
    overdraft_limit_minor: 0,
    metadata: { purpose: "smoke" },
  });
  const balance = await accountId(apiKey, "merchant_balance");
  await bearer("POST", "/v1/ledger/entries", apiKey, {
    type: "OPENING",
    description: "smoke opening capital",
    postings: [
      { account_id: capital.body.id, amount_minor: 1_000_000, currency: "CAD", layer: "POSTED" },
      { account_id: balance, amount_minor: -1_000_000, currency: "CAD", layer: "POSTED" },
    ],
  });
}

async function registerWebhook(apiKey) {
  const endpoint = await bearer("POST", "/v1/webhook_endpoints", apiKey, {
    url: WEBHOOK_ENDPOINT_URL,
    enabled_events: ["payment_intent.succeeded"],
    api_version: "2027-02-01",
  });
  const secret = endpoint.body.secret;
  assert(typeof secret === "string" && secret.startsWith("whsec_"), "the endpoint returned no secret");
  expect(
    await request("PUT", `${SINK_URL}/config/secret`, { body: { secret } }),
    [200],
    "PUT /config/secret",
  );
}

async function captureFee(apiKey, paymentIntentId) {
  const timeline = await bearer("GET", `/v1/payment_intents/${paymentIntentId}/timeline`, apiKey);
  const ledgerItem = timeline.body.data.find((item) => item.type === "ledger_entry");
  assert(ledgerItem !== undefined && ledgerItem.entry_id, "the payment timeline has no ledger entry");
  const entry = await bearer("GET", `/v1/ledger/entries/${ledgerItem.entry_id}`, apiKey);
  const feeAccount = await accountId(apiKey, "fee_revenue");
  const posting = entry.body.postings.find((item) => item.account_id === feeAccount);
  assert(posting !== undefined, "the capture entry has no fee_revenue posting");
  return -posting.amount_minor;
}

async function waitForWebhook(paymentIntentId) {
  let last = "no delivery";
  for (let attempt = 0; attempt < 60; attempt++) {
    const received = await request("GET", `${SINK_URL}/received`);
    if (received.status === 200) {
      const delivery = received.body.deliveries.find((item) =>
        item.event?.type === "payment_intent.succeeded"
        && item.event?.data?.object?.id === paymentIntentId);
      if (delivery !== undefined) {
        return;
      }
      last = `received ${received.body.count} deliveries, none for ${paymentIntentId}`;
    } else {
      last = `GET /received answered ${received.status}`;
    }
    await sleep(500);
  }
  fail(`the webhook sink did not deliver payment_intent.succeeded: ${last}`);
}

async function confirm(apiKey, intentId) {
  const response = await bearer("POST", `/v1/payment_intents/${intentId}/confirm`, apiKey, {
    payment_method: "pm_test_visa",
  });
  assert(response.body.state === "succeeded", `the payment did not succeed: ${response.body.state}`);
  return response;
}

async function waitForPayout(apiKey, sessionState, payoutId) {
  const clock = await advanceSeconds(sessionState, 3600);
  let last = "pending";
  for (let attempt = 0; attempt < 120; attempt++) {
    const payout = await bearer("GET", `/v1/payouts/${payoutId}`, apiKey);
    last = payout.body.status;
    if (last === "paid") {
      return clock;
    }
    assert(last !== "failed", `the payout failed: ${payout.text}`);
    await sleep(500);
  }
  fail(`the payout did not become paid: ${last}`);
}

async function assertTrialBalanceZero(apiKey) {
  const trial = await bearer("GET", "/v1/ledger/trial_balance", apiKey);
  assert(trial.body.balanced === true, `the trial balance is not zero: ${trial.text.slice(0, 500)}`);
  for (const row of trial.body.rows) {
    assert(row.net_minor === 0, `trial balance row is not zero: ${JSON.stringify(row)}`);
  }
  const integrity = await bearer("GET", "/v1/ledger/integrity", apiKey);
  assert(integrity.body.ok === true, `the ledger integrity check failed: ${integrity.text.slice(0, 500)}`);
}

function setFaults(sessionState, { phantom, duplicate, skew }) {
  return session(sessionState, "PUT", "/sim-control/faults", {
    decline_rate: 0,
    timeout_rate: 0,
    error_rate: 0,
    latency_p50_ms: 0,
    latency_p99_ms: 0,
    settlement_drop_rate: 0,
    settlement_duplicate_rate: duplicate,
    settlement_amount_skew_minor: skew,
    settlement_phantom_count: phantom,
    payout_failure_rate: 0,
    seed: 20261017,
  });
}

async function main() {
  if (UNKNOWN_ARGUMENT) {
    fail(`unknown argument ${UNKNOWN_ARGUMENT} (only --inject-breaks is accepted)`);
  }

  await waitForApi();
  console.log("[smoke] api healthy");

  const merchant = await provision();
  const sessionState = await login(merchant.email, merchant.password);

  // Start the smoke on a fresh simulated business day so its reconciliation file contains exactly
  // its own charge and refund, never the seeded data or another merchant's payout.
  const opening = await bearer("GET", "/v1/balances", merchant.apiKey);
  let clock = new Date(opening.body.as_of);
  clock = await advanceTo(sessionState, clock, nextDayAtSix(clock));
  const cleanDate = businessDate(clock);

  await fundMerchant(merchant.apiKey);
  await registerWebhook(merchant.apiKey);

  const key = idempotencyKey();
  const paymentBody = JSON.stringify({
    amount_minor: 10_000,
    currency: "CAD",
    description: "smoke payment",
  });
  const created = expect(
    await api("POST", "/v1/payment_intents", {
      body: paymentBody,
      headers: { ...merchantHeaders(merchant.apiKey), "Idempotency-Key": key },
    }),
    [201],
    "POST /v1/payment_intents",
  );
  const paymentIntentId = created.body.id;

  const replay = expect(
    await api("POST", "/v1/payment_intents", {
      body: paymentBody,
      headers: { ...merchantHeaders(merchant.apiKey), "Idempotency-Key": key },
    }),
    [201],
    "replay POST /v1/payment_intents",
  );
  const identical = replay.text === created.text;
  const replayedHeader = replay.headers["idempotent-replayed"] === "true";
  assert(identical, "the replay body differs from the original");
  assert(replayedHeader, "the replay did not carry Idempotent-Replayed: true");
  console.log(`[smoke] idempotent replay identical=${identical} replayed_header=${replayedHeader}`);

  const reused = await api("POST", "/v1/payment_intents", {
    body: JSON.stringify({ amount_minor: 9_999, currency: "CAD", description: "different" }),
    headers: { ...merchantHeaders(merchant.apiKey), "Idempotency-Key": key },
  });
  assert(reused.status === 422, `a reused key answered ${reused.status}`);
  assert(reused.body?.code === "idempotency_key_reused",
    `a reused key answered ${reused.body?.code ?? reused.text}`);
  console.log("[smoke] key reuse with different body -> 422 idempotency_key_reused");

  const confirmed = await confirm(merchant.apiKey, paymentIntentId);
  const fee = await captureFee(merchant.apiKey, paymentIntentId);
  assert(fee === 320, `the capture booked a fee of ${fee}, expected 320`);
  console.log(`[smoke] payment ${paymentIntentId} ${confirmed.body.state} gross=${confirmed.body.amount_minor} `
    + `${confirmed.body.currency} fee=${fee}`);

  await waitForWebhook(paymentIntentId);
  console.log("[smoke] webhook payment_intent.succeeded delivered; signature verified by standardwebhooks");

  const refund = await bearer("POST", "/v1/refunds", merchant.apiKey, {
    payment_intent: paymentIntentId,
    amount_minor: 2_500,
    reason: "requested_by_customer",
  });
  const refundedIntent = await bearer("GET", `/v1/payment_intents/${paymentIntentId}`, merchant.apiKey);
  assert(refundedIntent.body.state === "partially_refunded",
    `the refund left the intent in ${refundedIntent.body.state}`);
  console.log(`[smoke] refund ${refund.body.id} amount=${refund.body.amount_minor} `
    + `${refund.body.currency} -> ${refundedIntent.body.state}`);

  const run = await bearer("POST", "/v1/reconciliation/runs", merchant.apiKey, {
    settlement_date: cleanDate,
  });
  assert(run.body.matched_count === 2, `the clean reconciliation matched ${run.body.matched_count}, expected 2`);
  assert(run.body.breaks_count === 0, `the clean reconciliation has ${run.body.breaks_count} break(s)`);
  if (!INJECT_BREAKS) {
    console.log(`[smoke] reconciliation ${cleanDate} matched=${run.body.matched_count} `
      + `breaks=${run.body.breaks_count}`);
  }

  const payout = await bearer("POST", "/v1/payouts", merchant.apiKey, { currency: "CAD" });
  clock = await waitForPayout(merchant.apiKey, sessionState, payout.body.id);
  console.log(`[smoke] payout ${payout.body.id} paid`);

  await assertTrialBalanceZero(merchant.apiKey);
  console.log("[smoke] trial balance zero: CAD USD EUR x POSTED PENDING ENCUMBERED");

  if (INJECT_BREAKS) {
    clock = await advanceTo(sessionState, clock, nextDayAtSix(clock));
    const breakDate = businessDate(clock);
    const breakIntent = expect(
      await api("POST", "/v1/payment_intents", {
        body: JSON.stringify({ amount_minor: 10_000, currency: "CAD", description: "smoke break day" }),
        headers: { ...merchantHeaders(merchant.apiKey), "Idempotency-Key": idempotencyKey() },
      }),
      [201],
      "POST /v1/payment_intents (break day)",
    );
    await confirm(merchant.apiKey, breakIntent.body.id);
    // Set the corruption before the clock moves so the API's own scheduler sees the same file.
    await setFaults(sessionState, { phantom: 1, duplicate: 1.0, skew: 250 });
    clock = await advanceTo(sessionState, clock, nextDayAtSix(clock));
    const breakRun = await bearer("POST", "/v1/reconciliation/runs", merchant.apiKey, {
      settlement_date: breakDate,
    });
    assert(breakRun.body.breaks_count === 3, `the corrupted run has ${breakRun.body.breaks_count} breaks`);
    assert(breakRun.body.breaks_by_type.missing_in_ledger === 1, "expected one MISSING_IN_LEDGER");
    assert(breakRun.body.breaks_by_type.duplicate === 1, "expected one DUPLICATE");
    assert(breakRun.body.breaks_by_type.amount_mismatch === 1, "expected one AMOUNT_MISMATCH");
    console.log(`[smoke] reconciliation ${breakDate} breaks=3 MISSING_IN_LEDGER=1 DUPLICATE=1 `
      + "AMOUNT_MISMATCH=1");
    await setFaults(sessionState, { phantom: 0, duplicate: 0, skew: 0 });
  }

  console.log("SMOKE OK");
}

main().catch((error) => {
  fail(error instanceof Error ? error.stack ?? error.message : String(error));
});
