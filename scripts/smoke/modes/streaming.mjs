/**
 * The read models on a running stack: payments go through the outbox, the broker and the consumers
 * into the daily summary, and the delay stays below two seconds meanwhile. Start the stack with
 *
 *   LEDGERLINE_OUTBOX_MODE=both LEDGERLINE_READ_MODELS=on docker compose --profile streaming up -d --build --wait
 */
const PAYMENTS = 20;
const LAG_LIMIT_MS = 2_000;
const SAMPLE_EVERY_MS = 50;
/** A stack that has just switched read models on first works through everything it already has. */
const CATCH_UP_SECONDS = 120;
const ARRIVAL_SECONDS = 15;

export async function run(ctx) {
  await caughtUp(ctx, CATCH_UP_SECONDS);

  let paying = true;
  const highest = highestLag(ctx, () => paying);
  let gross = 0;
  for (let number = 1; number <= PAYMENTS; number++) {
    gross += await pay(ctx, number * 100);
  }
  await caughtUp(ctx, ARRIVAL_SECONDS);
  paying = false;
  const lag = await highest;

  const days = (await summary(ctx)).filter((day) => day.payments_count > 0);
  const total = (field) => days.reduce((sum, day) => sum + day[field], 0);
  ctx.assert(total("payments_count") === PAYMENTS && total("gross_minor") === gross,
    `the daily summary does not show ${PAYMENTS} payments of ${gross} in total: ${JSON.stringify(days)}`);
  ctx.log(`daily summary payments=${PAYMENTS} gross=${gross} net=${total("net_minor")}`);
  ctx.assert(lag < LAG_LIMIT_MS, `the read models fell ${lag} ms behind (limit ${LAG_LIMIT_MS})`);
  ctx.log(`read model lag_ms=${lag} (< ${LAG_LIMIT_MS})`);
}

async function pay(ctx, amountMinor) {
  const intent = await ctx.call("POST", "/v1/payment_intents", { amount_minor: amountMinor, currency: "CAD" });
  const confirmed = await ctx.call("POST", `/v1/payment_intents/${intent.body.id}/confirm`, {
    payment_method: "pm_test_visa",
  });
  ctx.assert(confirmed.body.state === "succeeded", `a payment did not succeed: ${confirmed.text}`);
  return amountMinor;
}

/** The delay of the read model that is furthest behind. */
async function currentLag(ctx) {
  const status = (await ctx.call("GET", "/v1/read_models/status")).body;
  ctx.assert(status.enabled && status.consumers.length > 0,
    "read models are off; start the stack with LEDGERLINE_READ_MODELS=on and LEDGERLINE_OUTBOX_MODE=both");
  return Math.max(...status.consumers.map((consumer) => consumer.lag_ms));
}

async function highestLag(ctx, goesOn) {
  let highest = 0;
  while (goesOn()) {
    highest = Math.max(highest, await currentLag(ctx));
    await ctx.sleep(SAMPLE_EVERY_MS);
  }
  return highest;
}

async function caughtUp(ctx, seconds) {
  const deadline = Date.now() + seconds * 1_000;
  let lag = await currentLag(ctx);
  while (lag > 0) {
    ctx.assert(Date.now() < deadline, `the read models are still ${lag} ms behind after ${seconds} s; `
      + "is the broker running (docker compose --profile streaming)?");
    await ctx.sleep(SAMPLE_EVERY_MS);
    lag = await currentLag(ctx);
  }
}

/** Every day the simulated clock can be at. */
async function summary(ctx) {
  return (await ctx.call("GET", "/v1/reports/daily_summary?from=2020-01-01&to=2099-12-31&currency=CAD")).body.data;
}
