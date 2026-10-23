import { DEMO_EMAIL, DEMO_PASSWORD } from "./support";

const BASE_URL = (process.env.LEDGERLINE_E2E_BASE_URL ?? "http://localhost:8080").replace(/\/+$/, "");

/**
 * The seed service owns the demo merchant (FR-1.31), so the suite no longer provisions one with
 * SQL. This setup only proves the seeded login is usable before the expensive browser tests start:
 * a stack whose seed has not finished would fail every test at the login screen, and that is worth
 * one clear error here.
 */
export default async function globalSetup(): Promise<void> {
  const response = await fetch(`${BASE_URL}/auth/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "application/json" },
    body: JSON.stringify({ email: DEMO_EMAIL, password: DEMO_PASSWORD }),
  });
  if (!response.ok) {
    throw new Error(
      `the seeded demo merchant ${DEMO_EMAIL} cannot sign in (${response.status}). ` +
        "Start the compose stack with `docker compose up -d --build --wait` and wait for the seed " +
        "service to finish; LEDGERLINE_E2E_PASSWORD must match the seed's LEDGERLINE_DEMO_PASSWORD.",
    );
  }
  console.log(`[e2e] the seeded demo merchant ${DEMO_EMAIL} signs in`);
}
