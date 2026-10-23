import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

/**
 * K6: in development the SPA talks to a real API through the dev server, so the session cookie
 * stays first-party; the production build uses same-origin relative URLs (the API serves the
 * bundle). `LEDGERLINE_API_URL` points the proxy at any API: the compose stack, a `bootRun`, or a
 * hosted demo. `/docs` and `/openapi.yaml` are proxied too, so the published contract is one click
 * away in development.
 */
const apiUrl = process.env.LEDGERLINE_API_URL ?? "http://localhost:8080";

export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    proxy: {
      "/v1": apiUrl,
      "/auth": apiUrl,
      "/docs": apiUrl,
      "/openapi.yaml": apiUrl,
    },
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
    // Vitest only collects the component tests under src/: `e2e/` holds Playwright specs, which
    // are run by `pnpm test:e2e` against a compose stack and would fail inside Vitest.
    include: ["src/**/*.test.{ts,tsx}"],
    restoreMocks: true,
    css: false,
    // Vitest's 5 s default is not enough when several agents and CI runners share this machine:
    // the same suite takes 4.7 s idle and 97.5 s under load. Tests still fail on real hangs.
    testTimeout: 20_000,
    hookTimeout: 20_000,
    // CI is one single-core runner (decision K27): one Vitest worker there, the default locally.
    maxWorkers: process.env.CI ? 1 : undefined,
  },
});
