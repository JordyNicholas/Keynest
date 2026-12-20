/**
 * Real Safari check of browser cookie sessions (ADR-0033 §3, D30).
 *
 * Disposable CI only, on a GitHub macOS runner. A local TLS front at https://localhost:8443 serves the same-origin
 * Web build (browser cookies) and forwards /api/v1 to a disposable API on 127.0.0.1:8080 (in-memory H2, browser
 * origin set, reveal budget lowered). Safari is driven through safaridriver, the WebDriver server that ships with
 * macOS, with plain W3C WebDriver calls (no extra package). The front's certificate must already be trusted by the
 * runner's keychain, because Safari has no option to accept an untrusted one.
 *
 * Steps: sign-in from the home page; the session cookie's attributes as Safari stores them; reveal; the reveal
 * budget and the password prompt that lifts it; add an item; a second tab that shares the session; sign-out in one
 * tab ending the other; and that a bearer sent from the page is refused. Output is a stage name, plus on failure the
 * page's origin, path and title, element counts, the app's alert and status text, cookie names and the API paths,
 * statuses and error codes it forwarded: never cookie values, tokens, response bodies or credentials.
 *
 * Usage: node scripts/verify-safari-session.mjs --disposable
 * Environment: KEYNEST_SAFARI_CERT, KEYNEST_SAFARI_KEY (PEM paths), KEYNEST_SAFARI_API_LOG (API log path, for the
 * one-time setup token), KEYNEST_SAFARI_REVEAL_BUDGET (the API's KEYNEST_BROWSER_REVEAL_BUDGET), optional
 * KEYNEST_SAFARI_DRIVER (default http://127.0.0.1:4444).
 */
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { request as httpRequest } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { policyFile, staticHeaders, validatePolicy } from './web-security.mjs';

const ORIGIN = 'https://localhost:8443';
const API = 'http://127.0.0.1:8080';
const DRIVER = process.env.KEYNEST_SAFARI_DRIVER ?? 'http://127.0.0.1:4444';
const SESSION = '__Host-keynest-session';
const PASSWORD = 'Synthetic Safari owner password!42';
const ELEMENT = 'element-6066-11e4-a4b3-1fbd8d4d7f8b';
const FORWARDED = ['accept', 'content-type', 'content-length', 'cookie', 'origin', 'authorization', 'x-keynest-browser',
  'x-keynest-csrf', 'sec-fetch-site', 'sec-fetch-mode', 'sec-fetch-dest', 'sec-fetch-user'];

assert.deepEqual(process.argv.slice(2), ['--disposable'], 'requires an explicitly disposable API');
for (const name of ['KEYNEST_SAFARI_CERT', 'KEYNEST_SAFARI_KEY', 'KEYNEST_SAFARI_API_LOG', 'KEYNEST_SAFARI_REVEAL_BUDGET'])
  assert.ok(process.env[name], `${name} is required`);
const budget = Number(process.env.KEYNEST_SAFARI_REVEAL_BUDGET);
assert.ok(Number.isInteger(budget) && budget >= 1 && budget <= 5, 'a small reveal budget keeps the run short');

let stage = 'START';
let session;
/** API paths and statuses the front forwarded, for failure reports (no bodies, headers or values). */
const forwarded = [];

/** One W3C WebDriver call; an error answer throws with its error code only (never the page's text). */
async function wd(method, path, body) {
  const response = await fetch(DRIVER + path, { method, headers: { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(60_000) });
  const answer = await response.json();
  if (!response.ok) throw new Error(`webdriver ${answer?.value?.error ?? response.status}`);
  return answer.value;
}
const command = (method, path, body) => wd(method, `/session/${session}${path}`, body);
const pause = ms => new Promise(done => setTimeout(done, ms));

/** Retries a step until it succeeds or the time runs out, for elements that appear or settle after an animation. */
async function eventually(step, timeout = 20_000) {
  const end = Date.now() + timeout;
  for (;;) {
    try { return await step(); } catch (failure) {
      if (Date.now() > end) throw failure;
      await pause(250);
    }
  }
}
const elements = async (css, using = 'css selector') =>
  (await command('POST', '/elements', { using, value: css })).map(found => found[ELEMENT] ?? Object.values(found)[0]);
const find = (css, using) => eventually(async () => {
  const [first] = await elements(css, using);
  assert.ok(first, 'element present');
  return first;
});
const click = (css, using) => eventually(async () => command('POST', `/element/${await find(css, using)}/click`, {}));
// Safari can drop or reorder keystrokes typed into a field Angular is still updating, so each field is read back
// and typed again until it holds exactly the text (compared here only, never printed).
const type = async (css, text) => eventually(async () => {
  const field = await find(css);
  await command('POST', `/element/${field}/clear`, {});
  await command('POST', `/element/${field}/value`, { text });
  assert.ok(await command('GET', `/element/${field}/property/value`) === text, 'field holds the typed text');
});
const textOf = async css => command('GET', `/element/${await find(css)}/text`);
const waitText = (css, expected, timeout) => eventually(async () => assert.equal(await textOf(css), expected), timeout);
const gone = (css, timeout) => eventually(async () => assert.equal((await elements(css)).length, 0), timeout);
const path = async () => new URL(await command('GET', '/url')).pathname;
const keynestCookies = async () => (await command('GET', '/cookie')).filter(cookie => cookie.name.startsWith('__Host-keynest'));

/** Bootstraps the first owner and adds one item through the API, outside the browser (no Origin header). */
async function seed() {
  const log = await eventually(async () => {
    const text = await readFile(process.env.KEYNEST_SAFARI_API_LOG, 'utf8');
    assert.match(text, /KEYNEST SETUP TOKEN: \S+/);
    return text;
  }, 60_000);
  const token = /KEYNEST SETUP TOKEN: (\S+)/.exec(log)[1];
  const email = `safari-${randomUUID()}@example.invalid`;
  const json = (method, route, body, bearer) => fetch(API + route, { method, signal: AbortSignal.timeout(30_000),
    headers: { 'Content-Type': 'application/json', ...(bearer ? { Authorization: 'Bearer ' + bearer } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body) });
  const created = await json('POST', '/api/v1/auth/bootstrap', { token, email, password: PASSWORD });
  assert.ok(created.status === 200 || created.status === 201, 'first owner created');
  const login = await json('POST', '/api/v1/auth/login', { email, password: PASSWORD });
  assert.equal(login.status, 200, 'bearer sign-in for seeding');
  const bearer = (await login.json()).token;
  const item = await json('POST', '/api/v1/vault/items', { label: 'Safari fixture', generate: true }, bearer);
  assert.equal(item.status, 200, 'seed item');
  const reveal = await json('POST', `/api/v1/vault/items/${(await item.json()).id}/reveal`, undefined, bearer);
  assert.equal(reveal.status, 200, 'seed reveal');
  return { email, secret: (await reveal.json()).password };
}

async function front() {
  const root = resolve(fileURLToPath(new URL('../dist/manager-web/browser/', import.meta.url)));
  const policy = validatePolicy(JSON.parse(await readFile(join(root, policyFile), 'utf8')));
  assert.equal(policy.apiBaseUrl, '/api/v1', 'same-origin build expected');
  const server = createHttpsServer({ key: await readFile(process.env.KEYNEST_SAFARI_KEY),
    cert: await readFile(process.env.KEYNEST_SAFARI_CERT) }, async (req, res) => {
    try {
      const route = new URL(req.url, ORIGIN).pathname;
      if (route.startsWith('/api/v1/')) {
        const headers = {};
        for (const name of FORWARDED) if (req.headers[name] !== undefined) headers[name] = req.headers[name];
        const upstream = httpRequest(API + req.url, { method: req.method, headers, timeout: 30_000 }, reply => {
          // Which request headers a refusal saw (names only) and its fixed error code, never values or bodies.
          const seen = ['origin', 'sec-fetch-site', 'sec-fetch-mode', 'x-keynest-csrf', 'cookie', 'content-type']
            .filter(name => req.headers[name] !== undefined).join('+');
          const chunks = [];
          reply.on('data', chunk => chunks.push(chunk));
          reply.on('end', () => {
            const body = Buffer.concat(chunks);
            let code = '';
            if (reply.statusCode >= 400) {
              try { code = /^[a-zA-Z_]{1,40}$/.exec(String(JSON.parse(body).error ?? JSON.parse(body).code))?.[0] ?? ''; } catch { /* not JSON */ }
            }
            forwarded.push(`${req.method} ${route} ${reply.statusCode}${code ? ' ' + code : ''}${reply.statusCode >= 400 ? ' [' + seen + ']' : ''}`);
            res.writeHead(reply.statusCode, reply.headers);res.end(body);
          });
        });
        upstream.on('timeout', () => upstream.destroy());
        upstream.on('error', () => { if (!res.headersSent) res.writeHead(502);res.end(); });
        req.pipe(upstream);return;
      }
      const file = resolve(root, '.' + route);
      if (file !== root && !file.startsWith(root + '/')) { res.writeHead(404).end();return; }
      let data;
      try { data = await readFile(file); } catch { data = await readFile(join(root, 'index.html')); }
      if (file === root || extname(file) === '.html' || !extname(file)) {
        res.setHeader('Content-Type', 'text/html');
        for (const [name, value] of Object.entries(staticHeaders)) res.setHeader(name, value);
      } else res.setHeader('Content-Type', ({ '.js': 'application/javascript', '.css': 'text/css',
        '.ico': 'image/x-icon', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' })[extname(file)] ?? 'application/octet-stream');
      res.setHeader('X-Content-Type-Options', 'nosniff');res.end(data);
    } catch { if (!res.headersSent) res.writeHead(500);res.end(); }
  });
  // Both loopback families where the host has IPv6, since Safari may try ::1 first for localhost.
  const listen = host => new Promise((done, reject) => {
    server.once('error', reject);server.listen({ port: 8443, host, ipv6Only: false }, () => { server.off('error', reject);done(); });
  });
  await listen('::').catch(() => listen('127.0.0.1'));
  return server;
}

async function reveal(secret) {
  await click('.reveal-action');
  await waitText('output.secret', secret);
  await click('.reveal-action');
  await gone('output.secret');
}

async function main() {
  stage = 'FRONT';
  const server = await front();
  try {
    stage = 'SEED';
    const { email, secret } = await seed();

    stage = 'LAUNCH';
    const created = await wd('POST', '/session', { capabilities: { alwaysMatch: { browserName: 'safari' } } });
    session = created.sessionId;
    assert.ok(session, 'Safari session');

    stage = 'HOME';
    await command('POST', '/url', { url: ORIGIN + '/' });
    await find('#home-heading');
    assert.deepEqual(await keynestCookies(), [], 'the public home page allocates no browser state');

    stage = 'SIGN_IN';
    await click('kn-public-header a[href*="auth=signin"]');
    await type('#auth-email', email);
    await type('#auth-password', PASSWORD);
    await click('[role="dialog"] button[type="submit"]');
    stage = 'SIGN_IN_SHELL';
    await find('.shell.authenticated');

    stage = 'COOKIE_FLAGS';
    const jar = await keynestCookies();
    const cookie = jar.filter(entry => entry.name === SESSION);
    assert.equal(cookie.length, 1, 'exactly one session cookie');
    assert.equal(cookie[0].secure, true, 'Secure');
    assert.equal(cookie[0].httpOnly, true, 'HttpOnly');
    assert.equal(cookie[0].sameSite, 'Lax', 'SameSite Lax');
    assert.equal(cookie[0].path, '/', 'Path /');
    assert.equal(cookie[0].expiry, undefined, 'a session cookie, with no Max-Age');

    // ADR-0033 §1: Safari's own Fetch Metadata must mark a page's bearer request, so the API refuses it. The cookie is
    // left out, since a bearer beside the cookie is refused earlier as ambiguous.
    stage = 'BEARER_FROM_PAGE';
    const refused = await command('POST', '/execute/async', { args: [], script: `const done = arguments[arguments.length - 1];
      fetch('/api/v1/vault/items', { credentials: 'omit', headers: { Authorization: 'Bearer fixture-not-a-token' } })
        .then(r => r.json().then(j => done([r.status, j.error]), () => done([r.status, ''])), () => done([0, 'network']));` });
    assert.deepEqual(refused, [403, 'bearer_from_browser'], 'a bearer from the page is refused');

    stage = 'REVEAL';
    await click('nav a[href="/vault"]');
    await click('.vault-card mat-expansion-panel-header');
    for (let count = 0; count < budget; count++) await reveal(secret);

    stage = 'REVEAL_PROMPT';
    await click('.reveal-action');
    await find('#unlock-reveals-password');
    await type('#unlock-reveals-password', PASSWORD);
    await click('button[form="unlock-reveals-form"]');
    await gone('#unlock-reveals-password');
    stage = 'REVEAL_AFTER_PROMPT';
    await waitText('output.secret', secret);
    await click('.reveal-action');
    await gone('output.secret');

    stage = 'VAULT_CREATE';
    await click('a[href="/vault/new"]');
    await type('form input[name="label"]', 'Safari-added item');
    // The same shape as the Chrome and Firefox fixture's: no 0 or 1, never three equal characters in a row.
    const typed = `Synth-${randomUUID().replace(/[-01]/g, '').replace(/(.)\1{2,}/g, '$1$1')}-Aa7!`;
    await type('form input[type="password"]', typed);
    await click('form button[type="submit"]');
    await eventually(async () => assert.equal(await path(), '/vault'));
    await eventually(async () => assert.ok((await elements("//mat-panel-title[contains(., 'Safari-added item')]", 'xpath')).length));

    stage = 'SECOND_TAB';
    const first = await command('GET', '/window');
    const { handle } = await command('POST', '/window/new', { type: 'tab' });
    await command('POST', '/window', { handle });
    await command('POST', '/url', { url: ORIGIN + '/vault' });
    await find('.shell.authenticated');

    stage = 'SIGN_OUT';
    await command('POST', '/window', { handle: first });
    await click("//button[normalize-space()='Sign out']", 'xpath');
    await find('#home-heading');
    await eventually(async () => assert.deepEqual((await keynestCookies()).filter(entry => entry.name === SESSION), []));

    stage = 'SIGN_OUT_OTHER_TAB';
    await command('POST', '/window', { handle });
    await command('POST', '/refresh', {});
    await gone('.shell.authenticated');
  } catch (failure) {
    lastPage = await where();
    throw failure;
  } finally {
    if (session) await wd('DELETE', `/session/${session}`).catch(() => {});
    server.close();server.closeAllConnections?.();
  }
  return 'KEYNEST_SAFARI_SESSION_PASS';
}

/** Where the page was when a step failed: origin, path and title only (no query, DOM, cookie or value). */
let lastPage = '';
async function where() {
  if (!session) return '';
  try {
    const url = new URL(await command('GET', '/url'));
    const counts = [];
    for (const css of ['body *', 'app-root *', 'kn-public-header', '#home-heading', 'router-outlet'])
      counts.push(`${css}=${(await elements(css).catch(() => [])).length}`);
    // The app's own status and alert messages are fixed product text; cookie names only, never values.
    const notes = [];
    for (const id of await elements('[role="alert"], [role="status"]').catch(() => []))
      notes.push(String(await command('GET', `/element/${id}/text`).catch(() => '')).slice(0, 100));
    counts.push(`notes=${JSON.stringify(notes.filter(Boolean))}`);
    counts.push(`api=${JSON.stringify(forwarded.slice(-12))}`);
    counts.push(`cookies=${(await command('GET', '/cookie').catch(() => [])).map(cookie => cookie.name).join(',')}`);
    let script;
    try {
      script = JSON.stringify(await command('POST', '/execute/sync', { script:
        'return [document.readyState, typeof trustedTypes, document.body ? document.body.children.length : -1];', args: [] }));
    } catch (failure) { script = String(failure.message).slice(0, 60); }
    return `${url.origin}${url.pathname} "${String(await command('GET', '/title')).slice(0, 80)}" ${counts.join(' ')} script=${script}`;
  } catch { return 'unknown'; }
}

main().then(marker => console.log(marker), async failure => {
  // The failure's own message is the fixture's assertion text or a WebDriver error code, never page content.
  const reason = failure?.code === 'ERR_ASSERTION' || String(failure?.message).startsWith('webdriver ')
    ? String(failure.message).split('\n')[0].slice(0, 120) : failure?.name ?? 'error';
  console.log(`KEYNEST_SAFARI_SESSION_FAIL_${stage}`);
  console.log(`detail: ${reason}; page: ${lastPage}`);
  process.exitCode = 1;
});
