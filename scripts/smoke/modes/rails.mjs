/**
 * The bank rail on a running stack: a payer accepts a money request, the rail's settlement file posts
 * the money, and it is paid out to the merchant. The bank messages for both transfers are checked
 * against the official ISO 20022 schemas. The stack needs demo mode, which is on by default, and this
 * machine needs xmllint (part of macOS; libxml2-utils on Debian and Ubuntu).
 */
import { execFileSync } from "node:child_process";
import path from "node:path";

const SCHEMAS = "api/src/test/resources/iso20022";
const AMOUNT_MINOR = 2_500;
const DAY_MS = 24 * 60 * 60 * 1000;

export async function run(ctx) {
  const accepted = await acceptedRequest(ctx);
  const transfer = await bankMessage(ctx, `/v1/money_requests/${accepted.id}/pacs008`, "pacs.008.001.14");
  ctx.assert(transfer.includes(`<TxId>${accepted.rail_ref}</TxId>`),
    `the pacs.008 does not name the rail's reference ${accepted.rail_ref}: ${transfer}`);

  const { day, matched } = await settle(ctx, accepted);
  const payout = (await ctx.call("POST", "/v1/payouts", { currency: "CAD" })).body;
  ctx.assert(payout.amount_minor === AMOUNT_MINOR,
    `the payout is not the money that was requested: ${JSON.stringify(payout)}`);
  const instruction = await bankMessage(ctx, `/v1/payouts/${payout.id}/pain001`, "pain.001.001.13");
  ctx.assert(instruction.includes('<InstdAmt Ccy="CAD">25.00</InstdAmt>'),
    `the pain.001 does not pay 25.00 CAD: ${instruction}`);

  ctx.log(`money request ${accepted.id} accepted; pain.001 valid against XSD`);
  ctx.log(`rail reconciliation ${day} matched=${matched} breaks=0; pacs.008 valid against XSD`);
}

async function acceptedRequest(ctx) {
  const now = await ctx.advanceSeconds(1);
  const created = (await ctx.call("POST", "/v1/money_requests", {
    payer_handle: "payer@example.test", amount_minor: AMOUNT_MINOR, currency: "CAD", memo: "Smoke check",
    expires_at: new Date(now.getTime() + DAY_MS).toISOString(),
  })).body;
  ctx.assert(created.status === "requested", `the new money request is ${created.status}`);
  await ctx.session("POST", `/sim-control/rail/requests/${created.id}/accept`);
  const accepted = await waitFor(ctx, created.id, (request) => request.status !== "requested");
  ctx.assert(accepted.status === "accepted" && accepted.entry_id !== undefined,
    `the payer accepted, but the request is ${JSON.stringify(accepted)}`);
  return accepted;
}

/** Moves to the day after the acceptance and reconciles the rail's file for the day it happened. */
async function settle(ctx, accepted) {
  const day = accepted.resolved_at.slice(0, 10);
  const nextMorning = new Date(Date.parse(`${day}T06:00:00Z`) + DAY_MS);
  const now = await ctx.advanceSeconds(1);
  if (now < nextMorning) {
    await ctx.advanceTo(now, nextMorning);
  }
  const run = (await ctx.call("POST", "/v1/reconciliation/runs", { settlement_date: day, run_type: "rail" })).body;
  ctx.assert(run.matched_count >= 1 && run.breaks_count === 0,
    `the rail reconciliation of ${day} is not clean: ${JSON.stringify(run)}`);
  await waitFor(ctx, accepted.id, (request) => request.posted_entry_id !== undefined);
  return { day, matched: run.matched_count };
}

async function waitFor(ctx, id, done) {
  let request;
  for (let attempt = 0; attempt < 60; attempt++) {
    request = (await ctx.call("GET", `/v1/money_requests/${id}`)).body;
    if (done(request)) {
      return request;
    }
    await ctx.sleep(500);
  }
  return ctx.fail(`the money request did not get there in 30 seconds: ${JSON.stringify(request)}`);
}

/** Exports a bank message and returns it once it is valid against the official schema. */
async function bankMessage(ctx, address, message) {
  const response = await ctx.api("GET", address, {
    headers: { Accept: "application/xml", Authorization: `Bearer ${ctx.merchant.apiKey}` },
  });
  ctx.assert(response.status === 200, `GET ${address} answered ${response.status}: ${response.text}`);
  const schema = path.join(ctx.repoRoot, SCHEMAS, `${message}.xsd`);
  try {
    execFileSync("xmllint", ["--noout", "--nonet", "--schema", schema, "-"], {
      input: response.text, encoding: "utf8", stdio: ["pipe", "pipe", "pipe"],
    });
  } catch (error) {
    ctx.fail(error.code === "ENOENT"
      ? "xmllint is required to check bank messages (libxml2-utils on Debian and Ubuntu)"
      : `${address} is not a valid ${message}: ${error.stderr}`);
  }
  return response.text;
}
