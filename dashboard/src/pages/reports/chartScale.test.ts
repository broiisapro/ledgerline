import { describe, expect, it } from "vitest";

import { amountTicks, barPath, DAY_LABEL_SPACING, dayTicks, MONTH_LABEL_SPACING } from "./chartScale";
import { dayNumber, isoDay, rangeError } from "./dailySummary";

function ticksFor(from: string, to: string, plotWidth: number) {
  const first = dayNumber(from);
  const last = dayNumber(to);
  const slot = plotWidth / (last - first + 1);
  return { slot, ticks: dayTicks(first, last, slot) };
}

const PHONE = 250;
const DESKTOP = 1100;

describe("date labels", () => {
  it("names the only day of a one-day range", () => {
    expect(ticksFor("2026-10-17", "2026-10-17", PHONE).ticks.map((tick) => tick.label)).toEqual(["Oct 17"]);
  });

  it.each([
    ["30 days on a phone", "2026-09-18", "2026-10-17", PHONE],
    ["62 days on a phone", "2026-08-17", "2026-10-17", PHONE],
    ["63 days on a phone", "2026-08-16", "2026-10-17", PHONE],
    ["366 days on a phone", "2028-01-01", "2028-12-31", PHONE],
    ["30 days on a desktop", "2026-09-18", "2026-10-17", DESKTOP],
    ["366 days on a desktop", "2028-01-01", "2028-12-31", DESKTOP],
    ["a century on a phone", "1926-10-18", "2026-10-17", PHONE],
  ])("keeps labels apart but shows at least two for %s", (_name, from, to, plotWidth) => {
    const { slot, ticks } = ticksFor(from, to, plotWidth);

    const spacing = /\d{4}$/.test(ticks[0]?.label ?? "") ? MONTH_LABEL_SPACING : DAY_LABEL_SPACING;
    expect(ticks.length).toBeGreaterThanOrEqual(2);
    ticks.slice(1).forEach((tick, index) => {
      expect((tick.value - (ticks[index]?.value ?? 0)) * slot).toBeGreaterThanOrEqual(spacing);
    });
  });

  it("puts month labels on the first of the month, with the year", () => {
    const { ticks } = ticksFor("2026-10-18", "2027-10-17", PHONE);

    expect(ticks.map((tick) => isoDay(tick.value))).toEqual(["2027-01-01", "2027-05-01", "2027-09-01"]);
    expect(ticks[0]?.label).toBe("Jan 2027");
  });
});

describe("amount labels", () => {
  it("covers every amount and always has a zero", () => {
    const values = amountTicks([1_186_250, -430_000], "CAD").map((tick) => tick.value);

    expect(values).toContain(0);
    expect(Math.min(...values)).toBeLessThanOrEqual(-430_000);
    expect(Math.max(...values)).toBeGreaterThanOrEqual(1_186_250);
  });

  it("starts at zero when no amount is negative and ends at zero when all are", () => {
    expect(amountTicks([500, 900], "CAD")[0]?.value).toBe(0);
    expect(amountTicks([-500, -900], "CAD").at(-1)?.value).toBe(0);
  });

  it("still has an axis when every amount is zero", () => {
    const values = amountTicks([0], "JPY").map((tick) => tick.value);
    expect(new Set(values).size).toBeGreaterThan(1);
  });

  it("shows cents only when the steps need them, and never for JPY", () => {
    expect(amountTicks([10], "CAD").map((tick) => tick.label)).toEqual(["$0.00", "$0.05", "$0.10"]);
    expect(amountTicks([400_000], "CAD").map((tick) => tick.label)).toEqual(["$0", "$1,000", "$2,000", "$3,000", "$4,000"]);
    expect(amountTicks([4_000_000], "CAD").at(-1)?.label).toBe("$40K");
    expect(amountTicks([3], "JPY").map((tick) => tick.label)).toEqual(["JP¥0", "JP¥1", "JP¥2", "JP¥3"]);
  });
});

describe("bars", () => {
  it("go up from the zero line for a positive value and down for a negative one", () => {
    expect(barPath(0, 10, 100, 40)).toBe("M0,100 V44 Q0,40 4,40 H6 Q10,40 10,44 V100 Z");
    expect(barPath(0, 10, 100, 160)).toBe("M0,100 V156 Q0,160 4,160 H6 Q10,160 10,156 V100 Z");
  });

  it("stay visible for a very small amount", () => {
    expect(barPath(0, 10, 100, 99.99)).toContain("Q0,99 ");
  });
});

describe("range check", () => {
  it("accepts one day and refuses an empty, reversed or five-digit-year range", () => {
    expect(rangeError({ from: "2026-10-17", to: "2026-10-17" })).toBeNull();
    expect(rangeError({ from: "", to: "2026-10-17" })).toBe("Enter a from date and a to date.");
    expect(rangeError({ from: "2026-10-17", to: "" })).toBe("Enter a from date and a to date.");
    expect(rangeError({ from: "2026-10-18", to: "2026-10-17" })).toBe("The from date must not be after the to date.");
    expect(rangeError({ from: "2026-10-17", to: "12026-10-17" })).toBe("Enter a from date and a to date.");
  });
});
