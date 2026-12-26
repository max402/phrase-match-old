import { defineConfig } from "@playwright/test";

const port = process.env.PM_E2E_PORT || "4199";

export default defineConfig({
  testDir: ".",
  testMatch: "*.spec.mjs",
  fullyParallel: false,
  retries: process.env.CI ? 1 : 0,
  // The list reporter records each case title and its outcome, so the CI log
  // names every browser case.
  reporter: "list",
  use: {
    baseURL: `http://127.0.0.1:${port}`,
  },
  webServer: {
    command: "node serve-fixture.mjs",
    url: `http://127.0.0.1:${port}/`,
    reuseExistingServer: false,
    timeout: 30_000,
    env: { PM_E2E_PORT: port },
  },
});
