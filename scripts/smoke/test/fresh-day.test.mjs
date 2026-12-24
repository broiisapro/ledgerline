import assert from "node:assert/strict";
import { test } from "node:test";

import { freshDay } from "../lib/stack.mjs";

const clock = new Date("2026-12-24T07:30:00Z");

test("the day after the clock is fresh when nothing was reconciled yet", () => {
  assert.equal(freshDay(clock, undefined).toISOString(), "2026-12-25T06:00:00.000Z");
});

test("the day after the clock is fresh when the last reconciled day is behind it", () => {
  assert.equal(freshDay(clock, "2026-12-24").toISOString(), "2026-12-25T06:00:00.000Z");
});

test("a day that was already reconciled is skipped, even when the clock is behind it", () => {
  assert.equal(freshDay(clock, "2026-12-25").toISOString(), "2026-12-26T06:00:00.000Z");
  assert.equal(freshDay(clock, "2027-01-31").toISOString(), "2027-02-01T06:00:00.000Z");
});
