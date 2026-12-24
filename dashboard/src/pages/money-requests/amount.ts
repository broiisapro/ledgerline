import { currencyExponent } from "../../api/format";

export type ParsedAmount = { amountMinor: number } | { error: string };

/**
 * Reads a typed amount such as "25.10" as integer minor units. The digits are joined as text,
 * because `25.10 * 100` in floating point is not always a whole number.
 */
export function parseAmount(text: string, currency: string): ParsedAmount {
  const exponent = currencyExponent(currency);
  const match = /^(\d+)(?:\.(\d+))?$/.exec(text.trim());
  if (match === null) {
    return { error: exponent === 0 ? "Enter a whole amount, such as 25." : "Enter an amount in digits, such as 25.10." };
  }
  const [, whole = "", fraction = ""] = match;
  if (fraction.length > exponent) {
    return {
      error: exponent === 0 ? `${currency} has no decimals.` : `${currency} has at most ${exponent} decimals.`,
    };
  }
  const amountMinor = Number(whole + fraction.padEnd(exponent, "0"));
  if (!Number.isSafeInteger(amountMinor)) {
    return { error: "The amount is too large." };
  }
  if (amountMinor < 1) {
    return { error: "The amount must be more than zero." };
  }
  return { amountMinor };
}
