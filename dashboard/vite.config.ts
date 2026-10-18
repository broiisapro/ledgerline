import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    // K6: in development the SPA talks to the local compose API through the dev server, so the
    // session cookie stays first-party. Production serves the built SPA from the API origin.
    proxy: {
      "/v1": "http://localhost:8080",
      "/auth": "http://localhost:8080",
    },
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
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
