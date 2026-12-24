/**
 * The measuring half of scripts/failover-drill.sh, which starts the stack it runs against.
 *
 * Workers keep both API instances busy with transfers and write down every entry a `201` confirmed.
 * The primary is then killed and the standby promoted. Afterwards every confirmed entry is looked up
 * in the promoted database, and every request that got no answer is sent again under its original
 * idempotency key, which must produce the transfer exactly once.
 */
import { execFile, execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";
import { promisify } from "node:util";

const PROJECT = process.env.LEDGERLINE_COMPOSE_PROJECT ?? "ledgerline-failover";
const COMPOSE = ["compose", "-p", PROJECT, "-f", "compose.failover.yaml"];
const ACCOUNTS = 20;
const WORKERS_PER_API = 8;
const LOAD_BEFORE_KILL_MS = 10_000;
const LOAD_AFTER_RECOVERY_MS = 5_000;
const RTO_LIMIT_SECONDS = 30;
const GIVE_UP_MS = 60_000;
/** Longer than the idempotency lease: a request that died mid-way holds its key until then. */
const RESOLVE_LIMIT_MS = 60_000;

/** The header takes a bare token, which must not start with a digit as a plain UUID may. */
const idempotencyKey = () => `ik_${randomUUID()}`;

const confirmed = [];
const unanswered = [];
let running = true;

function say(line) {
  console.log(`[drill] ${line}`);
}

function docker(args, input) {
  return execFileSync("docker", args, {
    encoding: "utf8",
    input,
    maxBuffer: 64 * 1024 * 1024,
    stdio: ["pipe", "pipe", "pipe"],
  });
}

/** The host address of an API instance, whatever port .env gave it. */
function address(service) {
  const port = docker([...COMPOSE, "port", service, "8080"]).trim().split(":").pop();
  return `http://localhost:${port}`;
}

/** Runs SQL on the promoted standby and returns the output without decoration. */
function sql(script) {
  return docker([
    ...COMPOSE, "exec", "-T", "pg-standby",
    "psql", "-h", "127.0.0.1", "-U", "postgres", "-d", "ledgerline", "-qAt", "-v", "ON_ERROR_STOP=1",
  ], script).trim();
}

function provisionMerchant() {
  const output = docker([
    ...COMPOSE, "--profile", "tools", "run", "--rm", "--no-deps", "-T",
    "-e", `LEDGERLINE_SEED_EMAIL=drill-${randomUUID()}@ledgerline.test`, "provision",
  ]);
  const line = output.split(/\r?\n/).find((item) => item.startsWith("SEED RESULT: "));
  if (line === undefined) {
    throw new Error(`no merchant was provisioned: ${output.slice(-1000)}`);
  }
  return JSON.parse(line.slice("SEED RESULT: ".length));
}

async function call(method, url, apiKey, { body, key = idempotencyKey(), timeoutMs = 15_000 } = {}) {
  const headers = { Authorization: `Bearer ${apiKey}` };
  if (method !== "GET") {
    headers["Content-Type"] = "application/json";
    headers["Idempotency-Key"] = key;
  }
  const response = await fetch(url, {
    method, headers, body: body && JSON.stringify(body), signal: AbortSignal.timeout(timeoutMs),
  });
  return { status: response.status, body: JSON.parse(await response.text()) };
}

async function must(status, method, url, apiKey, options) {
  const response = await call(method, url, apiKey, options);
  if (response.status !== status) {
    throw new Error(`${method} ${url} answered ${response.status}: ${JSON.stringify(response.body)}`);
  }
  return response.body;
}

/** Sends one transfer and files the answer: only a `201` counts as confirmed. */
async function transfer(api, apiKey, accounts, timeoutMs) {
  const from = Math.floor(Math.random() * accounts.length);
  const to = (from + 1 + Math.floor(Math.random() * (accounts.length - 1))) % accounts.length;
  const request = {
    api,
    key: idempotencyKey(),
    sentAt: performance.now(),
    body: {
      from_account: accounts[from], to_account: accounts[to], amount_minor: 1, currency: "CAD",
    },
  };
  try {
    const response = await call("POST", `${api}/v1/ledger/transfers`, apiKey, { ...request, timeoutMs });
    if (response.status === 201) {
      confirmed.push({ api, id: response.body.id, sentAt: request.sentAt, at: performance.now() });
      return true;
    }
  } catch {
    // no answer: the transfer may or may not have been committed
  }
  unanswered.push(request);
  return false;
}

async function worker(api, apiKey, accounts) {
  while (running) {
    if (!(await transfer(api, apiKey, accounts, 15_000))) {
      await sleep(100);
    }
  }
}

/**
 * Starts a transfer four times a second whatever happened to the previous ones, so the recovery time
 * is not hidden by workers that are still waiting for the dead primary.
 */
async function probe(api, apiKey, accounts) {
  const sent = [];
  while (running) {
    sent.push(transfer(api, apiKey, accounts, 5_000));
    await sleep(250);
  }
  await Promise.all(sent);
}

/**
 * Milliseconds from the kill until this instance confirmed a transfer it was sent once the primary
 * was gone. One sent earlier may still have been answered by the primary while it was being killed.
 */
function recoveredAfter(api) {
  const times = confirmed.filter((item) => item.api === api && item.sentAt > primaryGoneAt)
    .map((item) => item.at - killedAt);
  return times.length === 0 ? undefined : Math.min(...times);
}

/** Repeats an unanswered request under its own key until it is confirmed, and returns the entry. */
async function resolve(request, apiKey) {
  const deadline = performance.now() + RESOLVE_LIMIT_MS;
  let last;
  while (performance.now() < deadline) {
    try {
      last = await call("POST", `${request.api}/v1/ledger/transfers`, apiKey, request);
      if (last.status === 201) {
        return last.body.id;
      }
    } catch (error) {
      last = error;
    }
    await sleep(1_000);
  }
  throw new Error(`a repeated transfer was never confirmed: ${JSON.stringify(last?.body ?? String(last))}`);
}

const apis = [address("api-1"), address("api-2")];
const merchant = provisionMerchant();
const apiKey = merchant.api_key;
const accounts = await Promise.all(Array.from({ length: ACCOUNTS }, async (_, index) => {
  const account = await must(201, "POST", `${apis[0]}/v1/ledger/accounts`, apiKey, {
    body: {
      type: "ASSET", currency: "CAD", name: `drill_${index}`, overdraft_limit_minor: 1_000_000_000,
    },
  });
  return account.id;
}));

say(`sending transfers to ${apis.join(" and ")}`);
const load = apis.flatMap((api) => [
  probe(api, apiKey, accounts),
  ...Array.from({ length: WORKERS_PER_API }, () => worker(api, apiKey, accounts)),
]);
await sleep(LOAD_BEFORE_KILL_MS);

const killedAt = performance.now();
await promisify(execFile)("docker", [...COMPOSE, "kill", "--signal", "KILL", "pg-primary"]);
const primaryGoneAt = performance.now();
say(`primary killed after ${confirmed.length} confirmed transfers`);
if (sql("SELECT pg_promote(true, 30)") !== "t") {
  throw new Error("the standby was not promoted");
}
say(`standby promoted ${((performance.now() - killedAt) / 1000).toFixed(1)} s after the kill`);

while (apis.some((api) => recoveredAfter(api) === undefined)
    && performance.now() - killedAt < GIVE_UP_MS) {
  await sleep(100);
}
await sleep(LOAD_AFTER_RECOVERY_MS);
running = false;
await Promise.all(load);

const recoveries = apis.map((api) => recoveredAfter(api));
if (recoveries.includes(undefined)) {
  throw new Error(`an instance confirmed nothing within ${GIVE_UP_MS / 1000} s of the kill`);
}
const rtoSeconds = Math.max(...recoveries) / 1000;
const beforeKill = confirmed.filter((item) => item.at <= killedAt).length;

const missing = Number(sql([
  "CREATE TEMP TABLE confirmed (id text PRIMARY KEY);",
  "COPY confirmed FROM STDIN;",
  ...confirmed.map((item) => item.id),
  "\\.",
  "SELECT count(*) FROM confirmed c WHERE NOT EXISTS (SELECT FROM journal_entries e WHERE e.id = c.id);",
  "",
].join("\n")));

say(`repeating ${unanswered.length} unanswered requests under their original keys`);
const repeated = await Promise.all(unanswered.map((request) => resolve(request, apiKey)));
const expectedEntries = new Set([...confirmed.map((item) => item.id), ...repeated]).size;
const storedEntries = Number(sql(
  `SELECT count(*) FROM journal_entries WHERE merchant_id = '${merchant.merchant_id}' AND type = 'TRANSFER';`,
));
const trialBalance = await must(200, "GET", `${apis[0]}/v1/ledger/trial_balance`, apiKey);
const integrity = await must(200, "GET", `${apis[1]}/v1/ledger/integrity`, apiKey);

const requests = confirmed.length + unanswered.length;
say(`confirmed=${confirmed.length} (${beforeKill} before the kill) repeated=${repeated.length} `
  + `requests=${requests} transfers_stored=${storedEntries}`);
console.log(`RPO_acknowledged_writes_lost=${missing}`);
console.log(`RTO_seconds=${rtoSeconds.toFixed(1)}`);
console.log(`trial_balance_zero=${trialBalance.balanced}`);

const failures = [
  [beforeKill === 0, "no transfer was confirmed before the kill, so the run proves nothing"],
  [missing > 0, `${missing} confirmed transfers are not in the promoted database`],
  [rtoSeconds >= RTO_LIMIT_SECONDS, `recovery took ${rtoSeconds.toFixed(1)} s, the limit is ${RTO_LIMIT_SECONDS}`],
  [trialBalance.balanced !== true, "the trial balance is not zero"],
  [integrity.ok !== true, "the stored balances differ from the postings"],
  [storedEntries !== requests || expectedEntries !== requests,
    `${requests} requests must give ${requests} transfers, found ${storedEntries}`],
].filter(([failed]) => failed).map(([, reason]) => reason);
for (const reason of failures) {
  console.error(`[drill] FAIL ${reason}`);
}
process.exitCode = failures.length === 0 ? 0 : 1;
