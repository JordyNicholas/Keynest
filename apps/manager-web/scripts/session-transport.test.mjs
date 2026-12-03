import assert from 'node:assert/strict';
import test from 'node:test';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { sessionTransport } from './session-transport.mjs';

test('defaults to the bearer transport', () => {
  for (const value of [undefined, '', 'bearer']) assert.equal(sessionTransport(value, '/api/v1'), 'bearer');
  assert.equal(sessionTransport(undefined, 'https://api.example.com/api/v1'), 'bearer');
});

test('browser cookies are selected explicitly and only for a same-origin API', () => {
  assert.equal(sessionTransport('browser-cookie', '/api/v1'), 'browser-cookie');
  assert.equal(sessionTransport('browser-cookie', '/keynest/api/v1'), 'browser-cookie');
  for (const api of ['https://api.example.com/api/v1', 'http://localhost:8080/api/v1'])
    assert.throws(() => sessionTransport('browser-cookie', api), /same-origin/);
});

for (const value of ['cookie', 'BROWSER-COOKIE', 'browser-cookie ', 'true', '1'])
  test(`rejects transport ${JSON.stringify(value)}`, () => {
    assert.throws(() => sessionTransport(value, '/api/v1'), /bearer or browser-cookie/);
  });

test('build refuses an invalid transport before compiling', () => {
  const result = spawnSync(process.execPath, [fileURLToPath(new URL('./build.mjs', import.meta.url))], {
    env: { ...process.env, KEYNEST_API_BASE_URL: 'https://api.example.com/api/v1', KEYNEST_SESSION_TRANSPORT: 'browser-cookie' },
    encoding: 'utf8',
  });
  assert.equal(result.status, 1);
  assert.ok(result.stderr.includes('needs a same-origin KEYNEST_API_BASE_URL'));
});
