import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../..");

/**
 * Provisions the test-only demo merchant before the suite runs (#102).
 *
 * The Wave 3 seed service replaces this: until it exists, the suite pipes
 * `e2e/fixtures/demo-merchant.sql` into the compose Postgres, so a fresh stack can sign in. The
 * compose project defaults to `ledgerline` (the name in compose.yaml); CI passes its per-run
 * project name through `LEDGERLINE_E2E_COMPOSE_PROJECT`. Set `LEDGERLINE_E2E_SKIP_PROVISION=1`
 * when the stack was provisioned already.
 */
export default async function globalSetup(): Promise<void> {
  if (process.env.LEDGERLINE_E2E_SKIP_PROVISION === "1") {
    console.log("[e2e] LEDGERLINE_E2E_SKIP_PROVISION=1: assuming the demo merchant already exists");
    return;
  }

  const project = process.env.LEDGERLINE_E2E_COMPOSE_PROJECT ?? "ledgerline";
  const database = process.env.LEDGERLINE_DB_NAME ?? "ledgerline";
  const sql = readFileSync(resolve(repoRoot, "dashboard/e2e/fixtures/demo-merchant.sql"), "utf8");

  try {
    execFileSync(
      "docker",
      ["compose", "-p", project, "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", database,
        "-v", "ON_ERROR_STOP=1", "-q"],
      { cwd: repoRoot, input: sql, stdio: ["pipe", "inherit", "inherit"] },
    );
    console.log(`[e2e] provisioned the demo merchant in compose project "${project}"`);
  } catch (error) {
    throw new Error(
      `cannot provision the demo merchant: is the compose stack (project "${project}") up? ` +
        "LEDGERLINE_E2E_COMPOSE_PROJECT overrides the project name.",
      { cause: error },
    );
  }
}
