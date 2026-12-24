/**
 * What every smoke mode needs to talk to the stack: configuration from the environment, HTTP calls
 * that fail the run on an unexpected answer, a fresh merchant, and the simulated clock.
 */
import { execFileSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { randomUUID } from "node:crypto";

export const BASE_URL = stripSlash(process.env.LEDGERLINE_BASE_URL ?? "http://localhost:8080");
export const SINK_URL = stripSlash(
  process.env.LEDGERLINE_WEBHOOK_SINK_URL
    ?? `http://localhost:${process.env.LEDGERLINE_WEBHOOK_SINK_PORT ?? "8090"}`,
);
export const WEBHOOK_ENDPOINT_URL = process.env.LEDGERLINE_WEBHOOK_ENDPOINT_URL
  ?? "http://webhook-sink:8090/hooks";
export const COMPOSE_PROJECT = process.env.LEDGERLINE_COMPOSE_PROJECT ?? "ledgerline";
const DEMO_PASSWORD = process.env.LEDGERLINE_DEMO_PASSWORD ?? "demo-password";
export const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");

/** Prints one `[smoke]` line. */
export function log(message) {
  console.log(`[smoke] ${message}`);
}

function stripSlash(value) {
  return value.replace(/\/+$/, "");
}

export function idempotencyKey() {
  return `ik_${randomUUID().replaceAll("-", "")}`;
}

export function fail(message) {
  console.error(`[smoke] FAIL ${message}`);
  process.exit(1);
}

export function assert(condition, message) {
  if (!condition) {
    fail(message);
  }
}

export function sleep(milliseconds) {
  return new Promise((resolve) => setTimeout(resolve, milliseconds));
}

export async function request(method, url, { body, headers = {} } = {}) {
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

export function api(method, path, options) {
  return request(method, `${BASE_URL}${path}`, options);
}

export function expect(response, statuses, what) {
  if (!statuses.includes(response.status)) {
    const code = response.body?.code ? ` ${response.body.code}` : "";
    fail(`${what} answered ${response.status}${code}: ${response.text.slice(0, 500)}`);
  }
  return response;
}

export function merchantHeaders(apiKey) {
  return { Authorization: `Bearer ${apiKey}` };
}

export async function bearer(method, path, apiKey, body) {
  const headers = merchantHeaders(apiKey);
  if (method !== "GET") {
    headers["Idempotency-Key"] = idempotencyKey();
  }
  const response = await api(method, path, { body, headers });
  return expect(response, method === "GET" ? [200] : [200, 201], `${method} ${path}`);
}

/** Provisions a merchant through the compose seed service and logs it in for /sim-control. */
export async function provision() {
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
export async function login(email, password) {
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

export async function session(sessionState, method, path, body) {
  const response = await api(method, path, {
    body,
    headers: {
      Cookie: sessionState.cookies,
      "X-CSRF-Token": sessionState.csrfToken,
    },
  });
  return expect(response, [200], `${method} ${path}`);
}

export async function advanceSeconds(sessionState, seconds) {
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
export function nextDayAtSix(date) {
  return new Date(Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), date.getUTCDate() + 1, 6, 0, 0));
}

/**
 * The start of the first day nobody has used: normally the day after the clock's. When the clock is
 * behind the newest reconciled day, the days up to that one answer with their stored report instead
 * of a run over the new payments, and the day after it can hold payments that are not reconciled
 * yet, because a day is reconciled on the next one.
 */
export function freshDay(clock, lastReconciledDate) {
  if (lastReconciledDate === undefined || businessDate(clock) >= lastReconciledDate) {
    return nextDayAtSix(clock);
  }
  return nextDayAtSix(nextDayAtSix(new Date(`${lastReconciledDate}T00:00:00Z`)));
}

export async function advanceTo(sessionState, from, target) {
  const seconds = Math.round((target.getTime() - from.getTime()) / 1000);
  assert(seconds >= 1, `cannot move the simulated clock backwards to ${target.toISOString()}`);
  return advanceSeconds(sessionState, seconds);
}

export function businessDate(date) {
  return date.toISOString().slice(0, 10);
}

export async function waitForApi() {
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

export async function accountId(apiKey, name) {
  const page = await bearer("GET", "/v1/ledger/accounts?currency=CAD&limit=100", apiKey);
  const account = page.body.data.find((item) => item.name === name);
  assert(account !== undefined, `the chart of accounts has no ${name}`);
  return account.id;
}

/**
 * What a mode's `run(ctx)` receives: where the stack is, a fresh merchant with its key and a
 * signed-in session, and helpers that fail the run. The two `advance` helpers move the simulated
 * clock and return its new time.
 */
export async function modeContext() {
  const merchant = await provision();
  const signedIn = await login(merchant.email, merchant.password);
  return {
    baseUrl: BASE_URL,
    sinkUrl: SINK_URL,
    composeProject: COMPOSE_PROJECT,
    repoRoot: REPO_ROOT,
    merchant,
    log,
    fail,
    assert,
    sleep,
    idempotencyKey,
    /** Any request to the API; returns the answer without checking its status. */
    api,
    /** A call with the merchant's key and a new idempotency key; fails unless it answers 200 or 201. */
    call: (method, path, body) => bearer(method, path, merchant.apiKey, body),
    /** A call with the merchant's dashboard session, for `/sim-control` and session-only paths. */
    session: (method, path, body) => session(signedIn, method, path, body),
    advanceSeconds: (seconds) => advanceSeconds(signedIn, seconds),
    advanceTo: (from, target) => advanceTo(signedIn, from, target),
  };
}
