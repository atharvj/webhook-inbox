import { defineConfig, devices } from '@playwright/test';

const origin = 'http://127.0.0.1:18182';

export default defineConfig({
  testDir: './e2e',
  workers: 1,
  timeout: 50_000,
  expect: { timeout: 12_000 },
  reporter: 'list',
  use: {
    ...devices['Desktop Chrome'],
    baseURL: origin,
    viewport: { width: 1440, height: 1080 },
    video: process.env.INBOX_DEMO_VIDEO ? { mode: 'on', size: { width: 1440, height: 1080 } } : 'off',
    trace: 'retain-on-failure',
    launchOptions: { executablePath: process.env.INBOX_CHROMIUM_EXECUTABLE },
  },
  webServer: [
    {
      command: 'node e2e/start-app.mjs',
      url: origin + '/api/endpoints',
      timeout: 45_000,
      gracefulShutdown: { signal: 'SIGTERM', timeout: 5_000 },
      stderr: 'pipe',
    },
    {
      command: 'java ../src/test/java/dev/webhookinbox/TestDestination.java 19192',
      url: 'http://127.0.0.1:19192/ok',
      timeout: 25_000,
    },
  ],
});
