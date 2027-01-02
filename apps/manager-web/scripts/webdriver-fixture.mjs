/**
 * Shared pieces of the plain W3C WebDriver browser checks (Safari through safaridriver, ADR-0033 §3; Firefox passkeys
 * through geckodriver, ADR-0034 step 3): a driver client, element helpers, the local TLS front that serves the
 * same-origin Web build and forwards /api/v1 to a disposable API, the first owner's seeding, and a failure report.
 *
 * Disposable CI only. Reports are fixed stage names, element counts, the app's own status text, cookie names and the
 * API paths, statuses and error codes the front forwarded, or the paths still without an answer: never cookie values,
 * tokens, bodies or credentials.
 */
import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { request as httpRequest } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { policyFile, staticHeaders, validatePolicy } from './web-security.mjs';

export const ORIGIN = 'https://localhost:8443';
export const API = 'http://127.0.0.1:8080';
const ELEMENT = 'element-6066-11e4-a4b3-1fbd8d4d7f8b';
const FORWARDED = ['accept', 'content-type', 'content-length', 'cookie', 'origin', 'authorization', 'x-keynest-browser',
  'x-keynest-csrf', 'x-keynest-ai-key', 'sec-fetch-site', 'sec-fetch-mode', 'sec-fetch-dest', 'sec-fetch-user'];

export const pause = ms => new Promise(done => setTimeout(done, ms));

/** RFC 6238 code for a base32 key (SHA-1, 6 digits, 30 s), as an authenticator app would show it (ADR-0029). */
function totp(key, step) {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const char of key.replace(/[\s=]/g, '').toUpperCase()) {
    const value = alphabet.indexOf(char);
    assert.ok(value >= 0, 'authenticator key is base32');
    bits += value.toString(2).padStart(5, '0');
  }
  const secret = Buffer.from(bits.match(/.{8}/g).map(byte => parseInt(byte, 2)));
  const counter = Buffer.alloc(8);
  counter.writeBigUInt64BE(BigInt(step));
  const mac = createHmac('sha1', secret).update(counter).digest();
  const offset = mac[mac.length - 1] & 0x0f;
  return String((mac.readUInt32BE(offset) & 0x7fffffff) % 1_000_000).padStart(6, '0');
}
const totpStep = () => Math.floor(Date.now() / 30000);
/** A code is accepted once per 30 s step, so each use waits for a step after the last one used. */
let lastStep = 0;
export async function nextCode(key) {
  while (totpStep() <= lastStep) await pause(250);
  lastStep = totpStep();
  return totp(key, lastStep);
}

/** Retries a step until it succeeds or the time runs out, for elements that appear or settle after an animation. */
export async function eventually(step, timeout = 20_000) {
  const end = Date.now() + timeout;
  for (;;) {
    try { return await step(); } catch (failure) {
      if (Date.now() > end) throw failure;
      await pause(250);
    }
  }
}

/** A WebDriver client for one session at `driver`; `forwarded` is the front's list, for the failure report. */
export function webDriver(driver, forwarded) {
  let session;
  /** One W3C WebDriver call; an error answer throws with its error code only (never the page's text). */
  async function wd(method, path, body) {
    const response = await fetch(driver + path, { method, headers: { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(60_000) });
    const answer = await response.json();
    if (!response.ok) throw new Error(`webdriver ${answer?.value?.error ?? response.status}`);
    return answer.value;
  }
  const command = (method, path, body) => wd(method, `/session/${session}${path}`, body);
  const elements = async (css, using = 'css selector') =>
    (await command('POST', '/elements', { using, value: css })).map(found => found[ELEMENT] ?? Object.values(found)[0]);
  const find = (css, using) => eventually(async () => {
    const [first] = await elements(css, using);
    assert.ok(first, 'element present');
    return first;
  });
  /** Like find, and keeps the app's own alerts that show meanwhile for the failure report: they close after 5 s. */
  const alerts = new Set();
  const arrives = css => eventually(async () => {
    const [first] = await elements(css);
    if (first) return first;
    for (const id of await elements('[role="alert"]').catch(() => [])) {
      const text = String(await command('GET', `/element/${id}/text`).catch(() => '')).slice(0, 100);
      if (text) alerts.add(text);
    }
    return assert.fail('element present');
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
  // A click lands where the heading was: if a late answer moves the page meanwhile, it opens nothing. So the section is
  // read back, and its heading clicked again only while it is still closed.
  const unfold = async details => eventually(async () => {
    const isOpen = async () => await command('GET', `/element/${await find(details)}/property/open`) === true;
    if (await isOpen()) return;
    await click(`${details} > summary`);
    assert.ok(await isOpen(), 'section open');
  });
  const textOf = async css => command('GET', `/element/${await find(css)}/text`);
  const waitText = (css, expected, timeout) => eventually(async () => assert.equal(await textOf(css), expected), timeout);
  const waitTextStarts = (css, expected, timeout) =>
    eventually(async () => assert.ok(String(await textOf(css)).startsWith(expected), 'text as expected'), timeout);
  const gone = (css, timeout) => eventually(async () => assert.equal((await elements(css)).length, 0), timeout);
  const path = async () => new URL(await command('GET', '/url')).pathname;
  const keynestCookies = async () => (await command('GET', '/cookie')).filter(cookie => cookie.name.startsWith('__Host-keynest'));

  async function start(capabilities) {
    const created = await wd('POST', '/session', { capabilities: { alwaysMatch: capabilities } });
    session = created.sessionId;
    assert.ok(session, 'WebDriver session');
  }
  async function end() {
    if (session) await wd('DELETE', `/session/${session}`).catch(() => {});
  }

  /** Where the page was when a step failed: origin, path and title only (no query, DOM, cookie or value). */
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
      if (alerts.size) counts.push(`alerts=${JSON.stringify([...alerts])}`);
      counts.push(`api=${JSON.stringify(forwarded.slice(-12))}`);
      // A request that reached the front but has no answer yet, and the open dialog: whether its form is waiting for one.
      counts.push(`unanswered=${JSON.stringify(forwarded.unanswered ?? [])}`);
      for (const css of ['[role="dialog"]', '[role="dialog"] button[type="submit"]:disabled', '[role="dialog"] input:invalid'])
        counts.push(`${css}=${(await elements(css).catch(() => [])).length}`);
      counts.push(`cookies=${(await command('GET', '/cookie').catch(() => [])).map(cookie => cookie.name).join(',')}`);
      let script;
      try {
        script = JSON.stringify(await command('POST', '/execute/sync', { script:
          'return [document.readyState, typeof trustedTypes, document.body ? document.body.children.length : -1];', args: [] }));
      } catch (failure) { script = String(failure.message).slice(0, 60); }
      return `${url.origin}${url.pathname} "${String(await command('GET', '/title')).slice(0, 80)}" ${counts.join(' ')} script=${script}`;
    } catch { return 'unknown'; }
  }

  return { wd, command, elements, find, arrives, click, unfold, type, textOf, waitText, waitTextStarts, gone, path,
    keynestCookies, start, end, where };
}

/** Bootstraps the first owner and adds one item through the API, outside the browser (no Origin header). */
export async function seed(apiLog, email, password, label) {
  const log = await eventually(async () => {
    const text = await readFile(apiLog, 'utf8');
    assert.match(text, /KEYNEST SETUP TOKEN: \S+/);
    return text;
  }, 60_000);
  const token = /KEYNEST SETUP TOKEN: (\S+)/.exec(log)[1];
  const created = await json('POST', '/api/v1/auth/bootstrap', { token, email, password });
  assert.ok(created.status === 200 || created.status === 201, 'first owner created');
  const login = await json('POST', '/api/v1/auth/login', { email, password });
  assert.equal(login.status, 200, 'bearer sign-in for seeding');
  const bearer = (await login.json()).token;
  const item = await json('POST', '/api/v1/vault/items', { label, generate: true }, bearer);
  assert.equal(item.status, 200, 'seed item');
  const reveal = await json('POST', `/api/v1/vault/items/${(await item.json()).id}/reveal`, undefined, bearer);
  assert.equal(reveal.status, 200, 'seed reveal');
  return { bearer, secret: (await reveal.json()).password };
}

/** A JSON call straight to the API from Node (no browser headers), optionally with a bearer. */
export function json(method, route, body, bearer) {
  return fetch(API + route, { method, signal: AbortSignal.timeout(30_000),
    headers: { 'Content-Type': 'application/json', ...(bearer ? { Authorization: 'Bearer ' + bearer } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body) });
}

/** A route without the IDs in it. */
const shown = route => route.replace(/\/[0-9a-f-]{36}(?=\/|$)/g, '/:id');

/** The TLS front at https://localhost:8443; `forwarded` collects API paths, statuses and error codes only. */
export async function front(certPath, keyPath, forwarded) {
  const root = resolve(fileURLToPath(new URL('../dist/manager-web/browser/', import.meta.url)));
  const policy = validatePolicy(JSON.parse(await readFile(join(root, policyFile), 'utf8')));
  assert.equal(policy.apiBaseUrl, '/api/v1', 'same-origin build expected');
  const server = createHttpsServer({ key: await readFile(keyPath), cert: await readFile(certPath) }, async (req, res) => {
    try {
      const route = new URL(req.url, ORIGIN).pathname;
      if (route.startsWith('/api/v1/')) {
        const headers = {};
        for (const name of FORWARDED) if (req.headers[name] !== undefined) headers[name] = req.headers[name];
        const waiting = `${req.method} ${shown(route)}`;
        (forwarded.unanswered ??= []).push(waiting);
        res.on('close', () => {
          forwarded.unanswered.splice(forwarded.unanswered.indexOf(waiting), 1);
          if (!res.writableFinished) forwarded.push(`${waiting} closed without an answer`);
        });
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
            forwarded.push(`${req.method} ${shown(route)} ${reply.statusCode}${code ? ' ' + code : ''}${reply.statusCode >= 400 ? ' [' + seen + ']' : ''}`);
            res.writeHead(reply.statusCode, reply.headers);res.end(body);
          });
        });
        upstream.on('timeout', () => upstream.destroy());
        upstream.on('error', () => {
          if (!res.headersSent && !res.destroyed) { forwarded.push(`${waiting} front-502`);res.writeHead(502); }
          res.end();
        });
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
  // Node closes an idle connection after about 6 s. A browser that sends a POST on it just then can lose the request, and
  // the app rightly doesn't repeat a sign-in. Typing into the form takes about that long, so used connections stay open.
  server.keepAliveTimeout = 600_000;
  // Both loopback families where the host has IPv6, since Safari may try ::1 first for localhost.
  const listen = host => new Promise((done, reject) => {
    server.once('error', reject);server.listen({ port: 8443, host, ipv6Only: false }, () => { server.off('error', reject);done(); });
  });
  await listen('::').catch(() => listen('127.0.0.1'));
  return server;
}
