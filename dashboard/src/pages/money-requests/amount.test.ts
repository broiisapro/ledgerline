import { describe, expect, it } from "vitest";

import { parseAmount } from "./amount";

describe("parseAmount", () => {
  it.each([
    ["25.10", 2510],
    ["25.1", 2510],
    ["25", 2500],
    [" 0.01 ", 1],
    // These two are not whole numbers after a floating-point multiplication by 100.
    ["1.15", 115],
    ["4.35", 435],
    ["90071992547409.91", 9007199254740991],
  ])("reads %j as %d cents", (text, amountMinor) => {
    expect(parseAmount(text, "CAD")).toEqual({ amountMinor });
  });

  it.each(["", "25.", ".50", "25,10", "1,000.00", "1e3", "-5", "+5", "$5", "0", "0.00", "25.105", "25.100", "90071992547409.92"])(
    "refuses %j",
    (text) => {
      expect(parseAmount(text, "CAD")).toHaveProperty("error");
    },
  );

  it("knows a currency without decimals", () => {
    expect(parseAmount("2510", "JPY")).toEqual({ amountMinor: 2510 });
    expect(parseAmount("25.1", "JPY")).toEqual({ error: "JPY has no decimals." });
  });
});
