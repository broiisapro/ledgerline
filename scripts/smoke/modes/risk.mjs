/**
 * The risk check on a running stack. Many payments with one card within a minute end in a blocked
 * one, and a backtest with a lower limit for one card finds more of the fraud in labelled traffic.
 * The stack needs demo mode and the risk check, which are both on by default.
 */
import { execFileSync } from "node:child_process";

const MOST_ATTEMPTS = 100;
const TRAFFIC_ROUNDS = "2";
const RESULT = "RISK TRAFFIC RESULT: ";

export async function run(ctx) {
  const blocked = await payUntilBlocked(ctx);
  const timeline = await ctx.call("GET", `/v1/payment_intents/${blocked.id}/timeline`);
  const risk = timeline.body.risk;
  const reasons = risk.reasons.filter((reason) => reason.fired).map((reason) => reason.rule);
  ctx.assert(risk.action === "BLOCK" && reasons.join() === "velocity_card_fingerprint",
    `the timeline explains the block differently: ${JSON.stringify(risk)}`);
  ctx.assert(!timeline.body.data.some((item) => item.type === "processor_attempt"),
    "a blocked payment reached the processor");
  ctx.log(`risk ${risk.action} reasons=[${reasons.join(",")}]`);

  const traffic = sendLabelledTraffic(ctx);
  const active = (await ctx.call("GET", "/v1/risk/rules")).body.rules_yaml;
  const same = await backtest(ctx, traffic, active);
  ctx.assert(same.evaluated > 0 && same.changed === 0,
    `the active rules decided differently the second time: ${JSON.stringify(same)}`);

  const stricter = active.replace(/max_attempts: \d+/, "max_attempts: 10");
  const result = await backtest(ctx, traffic, stricter);
  ctx.assert(result.changed > 0 && result.recall > same.recall,
    `a lower limit found no more fraud: ${JSON.stringify(result)} after ${JSON.stringify(same)}`);
  ctx.log(`backtest changed=${result.changed} precision=${result.precision} recall=${result.recall}`);
}

async function payUntilBlocked(ctx) {
  for (let attempt = 1; attempt <= MOST_ATTEMPTS; attempt++) {
    const intent = await ctx.call("POST", "/v1/payment_intents", { amount_minor: 100, currency: "CAD" });
    const confirmed = await ctx.call("POST", `/v1/payment_intents/${intent.body.id}/confirm`, {
      payment_method: "pm_test_visa",
    });
    if (confirmed.body.failure_code === "risk_blocked") {
      return confirmed.body;
    }
    ctx.assert(confirmed.body.state === "succeeded", `payment ${attempt} did not succeed: ${confirmed.text}`);
  }
  return ctx.fail(`none of ${MOST_ATTEMPTS} payments was blocked; is LEDGERLINE_RISK_ENABLED on?`);
}

/** Runs the traffic command in the API image and returns what it says it left behind. */
function sendLabelledTraffic(ctx) {
  let output;
  try {
    output = execFileSync("docker", [
      "compose", "-p", ctx.composeProject, "run", "--rm", "--no-deps", "-T",
      "-e", `LEDGERLINE_RISK_TRAFFIC_ROUNDS=${TRAFFIC_ROUNDS}`,
      "--entrypoint", "java", "seed",
      "-Dloader.main=dev.ledgerline.api.risk.RiskTrafficMain", "-cp", "/app/app.jar",
      "org.springframework.boot.loader.launch.PropertiesLauncher",
    ], { cwd: ctx.repoRoot, encoding: "utf8", maxBuffer: 16 * 1024 * 1024, stdio: ["ignore", "pipe", "pipe"] });
  } catch (error) {
    return ctx.fail(`the labelled traffic failed: ${(error.stderr ?? error.message).slice(-1000)}`);
  }
  const line = output.split(/\r?\n/).find((item) => item.startsWith(RESULT));
  ctx.assert(line !== undefined, `the labelled traffic printed no result: ${output.slice(-1000)}`);
  return JSON.parse(line.slice(RESULT.length));
}

async function backtest(ctx, traffic, rulesYaml) {
  const response = await ctx.api("POST", "/v1/risk/backtest", {
    headers: { Authorization: `Bearer ${traffic.api_key}`, "Idempotency-Key": ctx.idempotencyKey() },
    body: { rules_yaml: rulesYaml, from: traffic.from, to: traffic.to },
  });
  ctx.assert(response.status === 200, `POST /v1/risk/backtest answered ${response.status}: ${response.text}`);
  return response.body;
}
