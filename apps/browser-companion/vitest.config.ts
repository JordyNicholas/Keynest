import { defineConfig } from 'vitest/config';
import { playwright } from '@vitest/browser-playwright';

// The fixture pages need a real browser DOM (layout decides which password fields are visible). In CI the tests run in
// the runner's own Chrome, as Manager Web's do; locally, Playwright's own Chromium is used when CHROME_BIN is unset.
const executablePath = process.env['CHROME_BIN'];

export default defineConfig({
  test: {
    include: ['test/**/*.test.ts'],
    browser: {
      enabled: true,
      headless: true,
      provider: playwright({ launchOptions: executablePath ? { executablePath } : {} }),
      instances: [{ browser: 'chromium' }],
    },
  },
});
