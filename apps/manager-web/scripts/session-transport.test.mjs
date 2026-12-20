import assert from 'node:assert/strict';
import test from 'node:test';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { BEARER_BUILD_ACKNOWLEDGEMENT, productionTransport, sessionTransport } from './session-transport.mjs';

test('defaults to browser cookies for a same-origin API path (D20)', () => {
  for (const value of [undefined, '']) {
    assert.equal(sessionTransport(value, '/api/v1'), 'browser-cookie');
    assert.equal(sessionTransport(value, '/keynest/api/v1'), 'browser-cookie');
  }
});

test('defaults to the bearer transport for an absolute API URL', () => {
  for (const value of [undefined, ''])
    for (const api of ['https://api.example.com/api/v1', 'http://localhost:8080/api/v1'])
      assert.equal(sessionTransport(value, api), 'bearer');
});

test('bearer stays an explicit choice for any destination', () => {
  for (const api of ['/api/v1', '/keynest/api/v1', 'https://api.example.com/api/v1'])
    assert.equal(sessionTransport('bearer', api), 'bearer');
});

test('browser cookies are selected only for a same-origin API', () => {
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

test('a production build refuses the bearer without the acknowledgement (ADR-0033)', () => {
  assert.equal(productionTransport('browser-cookie', true, undefined), 'browser-cookie');
  assert.equal(productionTransport('bearer', false, undefined), 'bearer');
  for (const value of [undefined, '', 'yes', 'script-readable-session '])
    assert.throws(() => productionTransport('bearer', true, value), /only the cookie session/);
  assert.equal(productionTransport('bearer', true, BEARER_BUILD_ACKNOWLEDGEMENT), 'bearer');
});

test('build refuses a bearer production build before compiling', () => {
  for (const env of [{ KEYNEST_API_BASE_URL: 'https://api.example.com/api/v1' }, { KEYNEST_SESSION_TRANSPORT: 'bearer' }]) {
    const clean = { ...process.env };
    delete clean.KEYNEST_API_BASE_URL;delete clean.KEYNEST_SESSION_TRANSPORT;delete clean.KEYNEST_BEARER_BUILD;
    const result = spawnSync(process.execPath, [fileURLToPath(new URL('./build.mjs', import.meta.url))], {
      env: { ...clean, ...env }, encoding: 'utf8',
    });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /only the cookie session/);
  }
});
