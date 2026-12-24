import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { loadMode, parseArguments } from "../lib/modes.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const MODES = path.join(HERE, "modes");

test("no argument runs the clean lifecycle only", () => {
  assert.deepEqual(parseArguments([]), { injectBreaks: false, mode: undefined });
});

test("--inject-breaks is built in, not a mode file", () => {
  assert.deepEqual(parseArguments(["--inject-breaks"]), { injectBreaks: true, mode: undefined });
});

test("any other --name selects a mode", () => {
  assert.deepEqual(parseArguments(["--example"]), { injectBreaks: false, mode: "example" });
});

test("arguments that cannot be a mode are refused", () => {
  assert.throws(() => parseArguments(["example"]), /unknown argument example/);
  assert.throws(() => parseArguments(["--../../secrets"]), /unknown argument/);
  assert.throws(() => parseArguments(["--one", "--two"]), /one mode at a time/);
  assert.throws(() => parseArguments(["--inject-breaks", "--example"]), /one mode at a time/);
});

test("a mode is loaded by name and runs with the context", async () => {
  const lines = [];
  const mode = await loadMode("example", MODES);
  await mode.run({
    baseUrl: "http://api.test",
    merchant: { apiKey: "sk_test_x" },
    call: async () => ({ body: { data: [] } }),
    advanceSeconds: async () => new Date(),
    assert: (condition, message) => assert.ok(condition, message),
    log: (line) => lines.push(line),
  });
  assert.deepEqual(lines, ["example mode ran against http://api.test"]);
});

test("an unknown mode names the ones that exist", async () => {
  await assert.rejects(loadMode("nope", MODES), /unknown mode --nope \(available: --inject-breaks, --example\)/);
});

test("a missing modes folder still gives a clear error", async () => {
  await assert.rejects(loadMode("nope", path.join(HERE, "absent")),
    /unknown mode --nope \(available: --inject-breaks\)/);
});

test("a mode file without run() is refused", async () => {
  await assert.rejects(loadMode("no-run", path.join(HERE, "broken-modes")), /does not export a run\(ctx\) function/);
});

test("smoke.sh reports an unknown mode before it contacts the stack", () => {
  const result = spawnSync(path.join(HERE, "../../smoke.sh"), ["--nope"], {
    encoding: "utf8",
    env: { ...process.env, LEDGERLINE_BASE_URL: "http://127.0.0.1:1" },
    timeout: 20_000,
  });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /^\[smoke\] FAIL unknown mode --nope/);
  assert.equal(result.stdout, "");
});
