/** The smallest possible mode: it uses the context it is given and prints one line. */
export async function run(ctx) {
  ctx.assert(ctx.merchant.apiKey.startsWith("sk_test_"), "the merchant has no key");
  const page = await ctx.call("GET", "/v1/payment_intents");
  ctx.assert(page.body.data.length === 0, "the mode's merchant is not a fresh one");
  await ctx.advanceSeconds(1);
  ctx.log(`example mode ran against ${ctx.baseUrl}`);
}
