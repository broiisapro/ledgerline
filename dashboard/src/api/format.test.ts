import { describe, expect, it } from "vitest";

import { CURRENCY_EXPONENTS } from "./currency-exponents.generated";
import { currencyExponent, DEFAULT_CURRENCY_EXPONENT, formatMinorUnits, presentByNormalSide } from "./format";

describe("currencyExponent", () => {
  it("reads the exponent table produced from the contract", () => {
    expect(CURRENCY_EXPONENTS).toEqual({ CAD: 2, USD: 2, EUR: 2, JPY: 0 });
    expect(currencyExponent("CAD")).toBe(2);
    expect(currencyExponent("USD")).toBe(2);
    expect(currencyExponent("EUR")).toBe(2);
    expect(currencyExponent("JPY")).toBe(0);
  });

  it("falls back to two decimals for unlisted currencies", () => {
    expect(currencyExponent("XYZ")).toBe(DEFAULT_CURRENCY_EXPONENT);
  });
});

describe("formatMinorUnits", () => {
  it("renders 1500 JPY with no decimals", () => {
    const rendered = formatMinorUnits(1500, "JPY");

    expect(rendered).not.toContain(".");
    expect(rendered).toContain("1,500");
  });

  it("renders 1500 CAD as 15.00", () => {
    expect(formatMinorUnits(1500, "CAD")).toContain("15.00");
  });

  it("renders 1500 EUR as 15.00", () => {
    expect(formatMinorUnits(1500, "EUR")).toContain("15.00");
  });

  it("keeps the sign of a credit posting", () => {
    expect(formatMinorUnits(-1000, "USD")).toContain("10.00");
  });
});

describe("presentByNormalSide", () => {
  it("leaves debit-normal postings as stored", () => {
    expect(presentByNormalSide(1000, "debit")).toBe(1000);
    expect(presentByNormalSide(-1000, "debit")).toBe(-1000);
  });

  it("flips credit-normal postings so a credit reads positive", () => {
    expect(presentByNormalSide(-1000, "credit")).toBe(1000);
    expect(presentByNormalSide(1000, "credit")).toBe(-1000);
  });
});
