/** The smallest possible mode: it uses the context it is given and prints one line. */
export async function run(ctx) {
  ctx.assert(ctx.merchant.apiKey.startsWith("sk_test_"), "the merchant has no key");
  ctx.log(`example mode ran against ${ctx.baseUrl}`);
}
