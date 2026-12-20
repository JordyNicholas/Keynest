import assert from 'node:assert/strict';
import { verifyCspBuild } from './verify-csp-build.mjs';

const args = process.argv.slice(2);
assert.ok(args[0] === '--disposable' && (args.length === 1 || (args.length === 2 && args[1] === '--same-origin-only')),
  'requires an explicitly disposable loopback Compose API');
for (const reducedMotion of [false, true]) await verifyCspBuild(undefined, { authenticated: true, reducedMotion });
// With browser sessions on, the API refuses a bearer from a browser page (ADR-0033 §1), so the split-address bearer
// build runs only while they are off (the plain and rollback steps).
if (args[1] !== '--same-origin-only')
  for (const reducedMotion of [false, true]) await verifyCspBuild('http://localhost:8080/api/v1', { authenticated: true, reducedMotion, splitOrigin: true });
