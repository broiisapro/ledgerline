import { currencyExponent, formatMinorUnits } from "../../api/format";
import { dayFromNumber } from "./dailySummary";

const LOCALE = "en-CA";
const DAY_LABEL = new Intl.DateTimeFormat(LOCALE, { month: "short", day: "numeric", timeZone: "UTC" });
const MONTH_LABEL = new Intl.DateTimeFormat(LOCALE, { month: "short", year: "numeric", timeZone: "UTC" });

/** Room for a label such as "Sep 28" or "Sep 2026" and a gap, so two labels never touch. */
export const DAY_LABEL_SPACING = 56;
export const MONTH_LABEL_SPACING = 76;

/** Above this many days a label names a month instead of a day. */
const MAX_DAYS_WITH_DAY_LABELS = 62;
const DAY_STEPS = [1, 2, 3, 7, 10, 14, 21, 28] as const;
const MONTH_STEPS = [1, 2, 3, 4, 6, 12, 24, 60, 120, 240, 600, 1200, 6000] as const;
const SHORTEST_MONTH_DAYS = 28;

export interface AxisTick {
  value: number;
  label: string;
}

/** Date labels for the days `first` to `last`, spaced for a slot of `slotWidth` pixels per day. */
export function dayTicks(first: number, last: number, slotWidth: number): AxisTick[] {
  const ticks: AxisTick[] = [];
  if (last - first < MAX_DAYS_WITH_DAY_LABELS) {
    const step = DAY_STEPS.find((days) => days * slotWidth >= DAY_LABEL_SPACING) ?? 28;
    for (let day = first; day <= last; day += step) {
      ticks.push({ value: day, label: DAY_LABEL.format(dayFromNumber(day)) });
    }
    return ticks;
  }
  const step =
    MONTH_STEPS.find((months) => months * SHORTEST_MONTH_DAYS * slotWidth >= MONTH_LABEL_SPACING) ?? 6000;
  const start = dayFromNumber(first);
  const startMonth = start.getUTCFullYear() * 12 + start.getUTCMonth();
  for (let month = Math.ceil(startMonth / step) * step; ; month += step) {
    const date = new Date(0);
    date.setUTCFullYear(Math.floor(month / 12), month % 12, 1);
    const day = date.getTime() / (24 * 60 * 60 * 1000);
    if (day > last) {
      return ticks;
    }
    if (day >= first) {
      ticks.push({ value: day, label: MONTH_LABEL.format(date) });
    }
  }
}

/**
 * Round amounts for the value axis, in minor units. Zero is always one of them, because the bars
 * start there and a negative net has to hang below it.
 */
export function amountTicks(amounts: readonly number[], currency: string): AxisTick[] {
  const unit = 10 ** currencyExponent(currency);
  const lowest = amounts.reduce((low, amount) => Math.min(low, amount), 0);
  const highest = amounts.reduce((high, amount) => Math.max(high, amount), 0);
  // A range where every net is zero still needs an axis.
  const span = highest - lowest || unit;
  const rough = Math.max(1, span / 4);
  const magnitude = 10 ** Math.floor(Math.log10(rough));
  const step = ([1, 2, 5].find((factor) => factor * magnitude >= rough) ?? 10) * magnitude;
  const firstIndex = Math.floor(lowest / step);
  const lastIndex = Math.ceil((lowest + span) / step);

  const values: number[] = [];
  for (let index = firstIndex; index <= lastIndex; index += 1) {
    values.push(index * step);
  }
  const compact = Math.max(-firstIndex, lastIndex) * step >= 10_000 * unit;
  const short = new Intl.NumberFormat(LOCALE, {
    style: "currency",
    currency,
    notation: compact ? "compact" : "standard",
    minimumFractionDigits: 0,
    maximumFractionDigits: compact ? 2 : 0,
  });
  return values.map((value) => ({
    value,
    label: compact || step % unit === 0 ? short.format(value / unit) : formatMinorUnits(value, currency, LOCALE),
  }));
}

/** A bar from the zero line to its value: rounded at the value, square at zero, up or down. */
export function barPath(x: number, width: number, zeroY: number, valueY: number): string {
  const direction = valueY < zeroY ? -1 : 1;
  // A very small net still gets a visible bar, or its day would look like one without payments.
  const height = Math.max(1, Math.abs(valueY - zeroY));
  const radius = Math.min(4, width / 2, height);
  const end = zeroY + direction * height;
  const shoulder = end - direction * radius;
  return [
    `M${x},${zeroY}`,
    `V${shoulder}`,
    `Q${x},${end} ${x + radius},${end}`,
    `H${x + width - radius}`,
    `Q${x + width},${end} ${x + width},${shoulder}`,
    `V${zeroY}`,
    "Z",
  ].join(" ");
}
