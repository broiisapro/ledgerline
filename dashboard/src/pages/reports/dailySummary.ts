import { CurrencyCodeValues } from "../../api/enums.generated";
import type { components } from "../../api/schema";

export type DailySummaryRow = components["schemas"]["DailySummaryRow"];
export type CurrencyCode = components["schemas"]["CurrencyCode"];

/** UTC calendar days in the API's `YYYY-MM-DD` form, both included. */
export interface DayRange {
  from: string;
  to: string;
}

const MS_PER_DAY = 24 * 60 * 60 * 1000;

/** Days since 1970-01-01. Whole UTC days have no daylight saving, so the division is exact. */
export function dayNumber(date: string): number {
  return Date.parse(`${date}T00:00:00Z`) / MS_PER_DAY;
}

export function dayFromNumber(day: number): Date {
  return new Date(day * MS_PER_DAY);
}

export function isoDay(day: number): string {
  return dayFromNumber(day).toISOString().slice(0, 10);
}

/** The reason a range cannot be sent, or `null` when it can. */
export function rangeError({ from, to }: DayRange): string | null {
  // A date input can also hold a year with more than four digits, which the API does not read.
  const complete = [from, to].every((date) => /^\d{4}-\d{2}-\d{2}$/.test(date));
  if (!complete) {
    return "Enter a from date and a to date.";
  }
  return from > to ? "The from date must not be after the to date." : null;
}

export interface CurrencyTotals {
  gross: number;
  fees: number;
  refunds: number;
  net: number;
  paymentsCount: number;
  refundsCount: number;
}

export interface CurrencyReport {
  currency: CurrencyCode;
  rows: DailySummaryRow[];
  totals: CurrencyTotals;
}

/**
 * Splits the rows by currency, in the contract's currency order. Amounts in different currencies
 * are never added up. The totals add the integer minor units, so no cent is lost to rounding.
 */
export function reportsByCurrency(rows: readonly DailySummaryRow[]): CurrencyReport[] {
  const currencies = [...new Set(rows.map((row) => row.currency))].sort(
    (a, b) => CurrencyCodeValues.indexOf(a) - CurrencyCodeValues.indexOf(b),
  );
  return currencies.map((currency) => {
    const own = rows.filter((row) => row.currency === currency);
    const sum = (amount: (row: DailySummaryRow) => number): number =>
      own.reduce((total, row) => total + amount(row), 0);
    return {
      currency,
      rows: own,
      totals: {
        gross: sum((row) => row.gross_minor),
        fees: sum((row) => row.fees_minor),
        refunds: sum((row) => row.refunds_minor),
        net: sum((row) => row.net_minor),
        paymentsCount: sum((row) => row.payments_count),
        refundsCount: sum((row) => row.refunds_count),
      },
    };
  });
}
