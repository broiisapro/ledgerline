/**
 * Command-line arguments and mode files. `--<name>` loads `scripts/smoke/modes/<name>.mjs`, which
 * exports `async function run(ctx)`; adding a mode needs no change here. LEDGERLINE_SMOKE_MODES names
 * another folder, which is how CI runs the example mode from the tests against a real stack.
 */
import { readdirSync } from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const MODES_DIRECTORY = path.resolve(
  process.env.LEDGERLINE_SMOKE_MODES
    ?? path.join(path.dirname(fileURLToPath(import.meta.url)), "../modes"),
);
const MODE_FLAG = /^--([a-z][a-z0-9-]*)$/;

/** `{ injectBreaks, mode }`; `mode` is undefined when only the built-in checks run. */
export function parseArguments(args) {
  const flags = args.map((arg) => {
    const match = MODE_FLAG.exec(arg);
    if (match === null) {
      throw new Error(`unknown argument ${arg} (expected --inject-breaks or --<mode>)`);
    }
    return match[1];
  });
  if (flags.length > 1) {
    throw new Error(`one mode at a time, got ${args.join(" ")}`);
  }
  const injectBreaks = flags[0] === "inject-breaks";
  return { injectBreaks, mode: injectBreaks ? undefined : flags[0] };
}

function modeNames(directory) {
  try {
    return readdirSync(directory)
      .filter((file) => file.endsWith(".mjs"))
      .map((file) => file.slice(0, -".mjs".length))
      .sort();
  } catch (error) {
    if (error.code === "ENOENT") {
      return [];
    }
    throw error;
  }
}

/** Imports a mode, or explains which modes exist. */
export async function loadMode(name, directory = MODES_DIRECTORY) {
  const names = modeNames(directory);
  if (!names.includes(name)) {
    const available = ["inject-breaks", ...names].map((item) => `--${item}`).join(", ");
    throw new Error(`unknown mode --${name} (available: ${available})`);
  }
  const mode = await import(pathToFileURL(path.join(directory, `${name}.mjs`)).href);
  if (typeof mode.run !== "function") {
    throw new Error(`mode --${name} does not export a run(ctx) function`);
  }
  return mode;
}
