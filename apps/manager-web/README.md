# Develop Manager Web

Use Node.js 22.22.3 or later, 24.15 or later, or 26, with npm. Start the API and web app following [local setup](../../docs/operators/local-setup.md). Run the commands below from `apps/manager-web`.

## Test

```sh
npm ci
npm run test:ci
```

For watch mode, run `npm test`. The component tests run on Vitest in headless Chrome through Playwright. Set `CHROME_BIN` to a locally installed Chrome or Chromium executable; without it, Playwright looks for its own downloaded browser. The `vite` override in `package.json` pins the version that `@angular/build` itself requires, because npm 10 cannot otherwise resolve Vitest's optional peers; move it whenever `@angular/build` moves to another `vite`. The component tests use mocked HTTP. The [packaged browser fixtures](../../docs/security/controls/web-csp-verification.md) exercise the production build with a disposable Manager API and PostgreSQL.

## Build

```sh
npm run build
npm run test:build-config
```

The production output is `dist/manager-web/browser`. The second command verifies same-origin and custom API builds. Use the [Web deployment guide](../../docs/operators/web-deployment.md) to select an API destination and serve the generated security headers.
