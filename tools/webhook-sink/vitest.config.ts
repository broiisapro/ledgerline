import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    // CI is one single-core runner (decision K27): one Vitest worker there, the default locally.
    maxWorkers: process.env.CI ? 1 : undefined,
  },
});
