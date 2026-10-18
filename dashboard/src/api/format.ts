import { CURRENCY_EXPONENTS } from "./currency-exponents.generated";

/** Fallback for currencies the contract does not list; ISO 4217's default is 2. */
export const DEFAULT_CURRENCY_EXPONENT = 2;

/** Minor-unit exponent for a currency, read from the contract's `x-currency-exponents`. */
export function currencyExponent(currency: string): number {
  return CURRENCY_EXPONENTS[currency] ?? DEFAULT_CURRENCY_EXPONENT;
}

/**
 * Renders integer minor units as a localized currency string using the exponent table, so JPY
 * (exponent 0) never shows decimals while CAD/USD/EUR (exponent 2) always show two.
 *
 * Amounts are int64 on the wire; this helper assumes the value is within JavaScript's safe
 * integer range, which every dashboard screen respects.
 */
export function formatMinorUnits(amountMinor: number, currency: string, locale = "en-CA"): string {
  const exponent = currencyExponent(currency);
  return new Intl.NumberFormat(locale, {
    style: "currency",
    currency,
    minimumFractionDigits: exponent,
    maximumFractionDigits: exponent,
  }).format(amountMinor / 10 ** exponent);
}

/**
 * Applies the account's normal-side presentation to a posting's storage-signed amount (debit
 * positive, credit negative), mirroring the single `NormalSide.present` call the API makes at its
 * boundary: a credit-normal account shows the same economic movement as a positive number.
 */
export function presentByNormalSide(amountMinor: number, normalSide: "debit" | "credit"): number {
  return normalSide === "debit" ? amountMinor : -amountMinor;
}
