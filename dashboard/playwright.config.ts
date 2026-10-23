import { defineConfig, devices } from "@playwright/test";

/**
 * End-to-end tests for the bundled dashboard against a running compose stack (Epic 08, #102).
 *
 * The stack is external: start it with `docker compose up -d --build --wait` (or let CI's `e2e`
 * job manage it) and point `LEDGERLINE_E2E_BASE_URL` at the api's host port. The suite never
 * starts or stops compose itself; the compose `seed` service creates the demo merchant and the
 * full demo data, and `e2e/global-setup.ts` only checks that its login works.
 *
 * One worker: the tests share one merchant and one database, books interactions are ordered, and
 * CI runs on a single core (decision K27).
 */
export default defineConfig({
  testDir: "./e2e",
  globalSetup: "./e2e/global-setup.ts",
  fullyParallel: false,
  workers: 1,
  forbidOnly: !!process.env.CI,
  retries: process.env.CI ? 1 : 0,
  timeout: 60_000,
  expect: { timeout: 15_000 },
  reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : [["list"]],
  use: {
    baseURL: process.env.LEDGERLINE_E2E_BASE_URL ?? "http://localhost:8080",
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
  },
  projects: [
    {
      name: "chromium",
      use: { ...devices["Desktop Chrome"] },
    },
  ],
});
