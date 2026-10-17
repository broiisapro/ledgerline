/*
 * Produced by dashboard/scripts/generate-mocks.mjs from openapi/ledgerline.yaml.
 * Regenerate with: pnpm -C dashboard mocks:generate
 * Do not edit by hand.
 */
/**
 * Minor-unit exponent per currency, read from the contract's root `x-currency-exponents`
 * extension. Never assume two decimals: JPY has none.
 */
export const CURRENCY_EXPONENTS: Record<string, number> = {
  "CAD": 2,
  "USD": 2,
  "EUR": 2,
  "JPY": 0
};
