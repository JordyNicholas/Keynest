/**
 * Isolated HTTPS browser fixture for browser cookie sessions (#413 slice 5; the same-origin default since D20).
 *
 * Disposable CI only. A local TLS front at https://localhost:8443 serves the default same-origin Web build (browser
 * cookies since D20) and forwards /api/v1 to the loopback Compose API, started with
 * scripts/fixtures/compose.browser-session.yml (origin set, flag left at its auto default). A real headless
 * browser (Chrome by default; Firefox with KEYNEST_FIXTURE_BROWSER=firefox and FIREFOX_BIN, D20) then checks cookie
 * attributes, no-store, Origin and form refusals, CSRF on every use, cross-tab sign-out, delayed-response ordering,
 * the clear route, account creation (an activation link, then a signup request, while the browser holds a leftover
 * cookie; ADR-0021), two-step sign-in (setup on the Account page, a code and a recovery code at sign-in, ADR-0029),
 * a saved AI key (save, a session replaced while another tab holds a half-filled form, use, remove, and no copy of the
 * key in the browser's files; ADR-0041), an AI agent's whole connection (sign in on the approval page, approve, exchange
 * the code, ask its questions while the account holds every kind of secret, disconnect; ADR-0044), passkeys in Chrome with a virtual authenticator (add, unlock, Passkey required,
 * sign-in, remove; ADR-0034) and bounded maintenance. `--rollback` checks the clear-only mode instead.
 *
 * Output is a fixed stage name only: never cookies, CSRF values, response bodies, DOM or credentials.
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash, createHmac, randomBytes, randomUUID } from 'node:crypto';
import { mkdtemp, readFile, readdir, rm } from 'node:fs/promises';
import { createServer as createHttpServer, request as httpRequest } from 'node:http';
import { createServer as createHttpsServer, request as httpsRequest } from 'node:https';
import { tmpdir } from 'node:os';
import { extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';
import { proof } from './csp-verification-lifecycle.mjs';
import { waitHitTestable } from './hit-test.mjs';
import { policyFile, staticHeaders, validatePolicy } from './web-security.mjs';

const ORIGIN = 'https://localhost:8443';
/** The browser under test: Chrome, or Firefox through WebDriver BiDi (D20). */
const BROWSER = process.env.KEYNEST_FIXTURE_BROWSER ?? 'chrome';
const API = 'http://127.0.0.1:8080';
const SESSION = '__Host-keynest-session';
const BOOTSTRAP = '__Host-keynest-bootstrap';
const PASSWORD = 'Synthetic account password!42';
const REPO = fileURLToPath(new URL('../../../', import.meta.url));
const COMPOSE = ['compose', '-f', 'deploy/docker-compose.yml'];
const FORWARDED = ['accept', 'content-type', 'content-length', 'cookie', 'origin', 'authorization', 'x-keynest-browser',
  'x-keynest-csrf', 'x-keynest-ai-key', 'sec-fetch-site', 'sec-fetch-mode', 'sec-fetch-dest', 'sec-fetch-user'];

const args = process.argv.slice(2);
assert.ok(args[0] === '--disposable' && (args.length === 1 || (args.length === 2 && args[1] === '--rollback')),
  'requires an explicitly disposable loopback Compose API');
assert.match(process.env.COMPOSE_PROJECT_NAME ?? '', /^keynest-ci-[0-9]+-[0-9]+$/, 'requires a disposable CI project');
assert.ok(BROWSER === 'chrome' || BROWSER === 'firefox', 'KEYNEST_FIXTURE_BROWSER is chrome or firefox');
assert.ok(BROWSER !== 'firefox' || process.env.FIREFOX_BIN, 'Firefox needs FIREFOX_BIN');

let stage = 'START';
/** Open pages, so a failure can report where each one was (path only). */
const pages = [];
/** Every value the fixture must never find in a body, storage or log; kept in memory only. */
const secrets = new Set();
const remember = value => {
  // A credential too short to search for safely must fail the run, never pass unnoticed.
  assert.ok(typeof value === 'string' && value.length >= 16, 'remembered value long enough to search for');
  secrets.add(value);
  return value;
};
/**
 * A synthetic Vault or account password that the default policy accepts: no ambiguous 0 or 1 (#328), and
 * never four equal characters in a row, which its banned run (.)\1{3,} refuses about once in a hundred runs.
 */
const synthPassword = suffix => remember(`Synth-${randomUUID().replace(/[-01]/g, '').replace(/(.)\1{2,}/g, '$1$1')}-${suffix}`);
/** Cookie values issued through the TLS front during the run, and every API body it returned. */
const issuedCookies = new Set();
const proxiedBodies = [];
let shortSeen = false;
/** Counts only, read when a stage fails: they say where a browser differs without printing any page content. */
let diagnose = async () => '';
/** Fixed-word counts from a stage that watches the other tab, added to the failure line (numbers and words only). */
let trail = '';
let counts = '';

function fail(category, detail) {
  // Paths only, with the one item id in a route replaced: no identifier or value is printed.
  const where = pages.map(page => { try { return new URL(page.url()).pathname.replace(/^\/vault\/edit\/[^/]+$/, '/vault/edit/:id'); }
    catch { return '?'; } }).join(',');
  console.error('KEYNEST_BROWSER_SESSION_FAIL_' + stage + category + (detail ? ': ' + detail : '') + ' [' + where + ']');
  process.exit(1);
}

/**
 * Waits for a visible, enabled element whose box has settled, then acts on it once. Used in place of Puppeteer locators,
 * which stall in Firefox through WebDriver BiDi: a direct click works there, a locator click never ends (D20). Only the
 * wait is retried (the app can re-render the element), never the action, so a submit is never sent twice.
 */
async function act(page, selector, action) {
  const started = Date.now();
  for (;;) {
    const element = await page.waitForSelector(selector, { visible: true });
    const ready = await Promise.race([new Promise(done => setTimeout(() => done(false), 1000)),
      element.evaluate(node => new Promise(done => requestAnimationFrame(() => {
      const first = node.getBoundingClientRect();
      requestAnimationFrame(() => {
        const second = node.getBoundingClientRect();
        done(node.isConnected && !node.hasAttribute('disabled') && first.x === second.x && first.y === second.y
          && first.width === second.width && first.height === second.height);
      });
    })))]).catch(() => false);
    if (ready) return action(element);
    if (Date.now() - started > 20000) throw Object.assign(new Error('element never settled'), { name: 'TimeoutError' });
    await new Promise(done => setTimeout(done, 100));
  }
}
const clickOn = (page, selector) => act(page, selector, element => element.click());

/**
 * Opens a section. Its heading's click lands nowhere if the page moves at that moment, for example while a tab comes back
 * to the front, so the section is read back, and the heading clicked again only while it is still closed.
 */
async function unfold(page, details) {
  const isOpen = () => page.$eval(details, node => node.open).catch(() => false);
  for (let attempt = 1; !(await isOpen()); attempt++) {
    assert.ok(attempt <= 3, 'section open');
    await clickOn(page, `${details} > summary`);
  }
}

async function fillIn(page, selector, value) {
  // A dialog can still move focus, or clear its fields, while typing starts; a fill never submits, so retry it once.
  for (let attempt = 1; ; attempt++) {
    const landed = await act(page, selector, async element => {
      // Marks the dialog that was filled, so a failure can tell a replaced dialog from a cleared one.
      await element.evaluate(input => { input.value = '';input.closest('mat-dialog-container')?.setAttribute('data-fixture-filled', ''); });
      await element.type(value);
      return element.evaluate((input, expected) => input.value === expected && document.activeElement === input, value);
    });
    if (landed) return;
    assert.ok(attempt < 2, 'typed value landed in its field');
  }
}

/**
 * Waits until a Material dialog has finished opening (open, no longer opening), then two more frames, so its own
 * initial focus has run before anything is typed. Focus is not checked here, because each dialog picks its own target;
 * the first sign-in checks that it lands on the dialog title. fillIn still checks that each value landed.
 */
async function dialogSettled(page) {
  await page.waitForFunction(() => {
    const container = document.querySelector('mat-dialog-container');
    return container !== null && container.classList.contains('mdc-dialog--open')
      && !container.classList.contains('mdc-dialog--opening');
  });
  await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))));
}

/** Direct API call from Node; `tls` sends it through the TLS front, as a hostile non-browser client would. */
function call(method, path, { headers = {}, body, tls = false } = {}) {
  return new Promise((done, reject) => {
    const target = new URL(path, tls ? ORIGIN : API);
    if (body !== undefined) headers = { ...headers, 'Content-Length': String(Buffer.byteLength(body)) };
    const send = (tls ? httpsRequest : httpRequest)(target, { method, headers, timeout: 15000,
      ...(tls ? { rejectUnauthorized: false } : {}) }, reply => {
      const chunks = [];
      reply.on('data', chunk => chunks.push(chunk));
      reply.on('end', () => done({ status: reply.statusCode, headers: reply.headers, text: Buffer.concat(chunks).toString() }));
    });
    send.on('timeout', () => send.destroy(new Error('timeout')));
    send.on('error', reject);
    if (body !== undefined) send.end(body); else send.end();
  });
}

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

function sql(statement) {
  return execFileSync('docker', [...COMPOSE, 'exec', '-T', 'postgres', 'sh', '-c',
    'exec psql -qtA -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB"'],
  { cwd: REPO, input: statement, timeout: 15000, stdio: ['pipe', 'pipe', 'ignore'] }).toString().trim();
}

function apiLogs() {
  return execFileSync('docker', [...COMPOSE, 'logs', '--no-color', 'manager-api'],
    { cwd: REPO, timeout: 30000, maxBuffer: 64 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'] }).toString();
}

function noSecretIn(text, where, values = secrets) {
  for (const value of values) assert.ok(!text.includes(value), where);
}

async function rollback() {
  // No TLS front in this mode: the API is called directly with the browser's Origin, as the front would forward it.
  stage = 'ROLLBACK_CLEAR';
  const browser = { Origin: ORIGIN, 'X-Keynest-Browser': '1', 'Content-Type': 'application/json' };
  const cleared = await call('POST', '/api/v1/browser/clear', { headers: { ...browser,
    Cookie: `${BOOTSTRAP}=${randomBytes(32).toString('base64url')}` }, body: '{}' });
  assert.equal(cleared.status, 204);
  const expired = [cleared.headers['set-cookie'] ?? []].flat();
  for (const name of [SESSION, BOOTSTRAP])
    assert.ok(expired.some(header => header.startsWith(name + '=;') && /Max-Age=0/.test(header)
      && /Path=\//.test(header) && /Secure/.test(header) && /HttpOnly/.test(header) && !/Domain/i.test(header)), name);
  assert.equal(cleared.headers['cache-control'], 'no-store');
  stage = 'ROLLBACK_NO_ISSUANCE';
  // Through a TLS-terminating front these are CORS requests: the disabled browser entry grants no origin (403).
  for (const path of ['bootstrap', 'login', 'logout', 'session']) {
    const refused = await call(path === 'session' ? 'GET' : 'POST', '/api/v1/browser/' + path,
      { headers: browser, ...(path === 'session' ? {} : { body: '{}' }) });
    assert.ok([401, 403, 404].includes(refused.status), 'no issuance route is served in rollback mode');
    assert.ok(!/csrf|authenticated/.test(refused.text), 'no lifecycle answer in rollback mode');
    // Manager Web reads a refusal without a browser_ code as "browser sessions off" (D20).
    assert.ok(!/browser_/.test(refused.text), 'no lifecycle refusal code in rollback mode');
    assert.equal(refused.headers['set-cookie'], undefined, path);
  }
  // Without an Origin (no CORS involved) the issuance routes must answer exactly like an unknown route.
  stage = 'ROLLBACK_LIKE_UNKNOWN';
  const plain = { 'X-Keynest-Browser': '1', 'Content-Type': 'application/json' };
  const unknown = await call('POST', '/api/v1/not-a-route', { headers: plain, body: '{}' });
  for (const path of ['bootstrap', 'login', 'logout']) {
    const answer = await call('POST', '/api/v1/browser/' + path, { headers: plain, body: '{}' });
    assert.ok(answer.status === unknown.status && answer.text === unknown.text, 'issuance route behaves like an unknown route');
    assert.ok(!/browser_/.test(answer.text), 'no lifecycle refusal code in rollback mode');
    assert.equal(answer.headers['set-cookie'], undefined, path);
  }
  stage = 'ROLLBACK_FOREIGN_ORIGIN';
  assert.equal((await call('POST', '/api/v1/browser/clear', { headers: { ...browser, Origin: 'https://evil.example' },
    body: '{}' })).status, 403);
  return 'KEYNEST_BROWSER_SESSION_ROLLBACK_PASS';
}

/** Disclosures open with a clipped height transition: wait until a click at the centre reaches the control and no
 * animation is still running, so the opened state is settled before the click (#328). */
async function settled(page, selector) {
  await waitHitTestable(page, selector);
  await page.waitForFunction(() => document.getAnimations().every(animation => animation.playState !== 'running'));
}

/**
 * ADR-0034 step 2: passkeys from Manager Web, with a Chrome virtual authenticator (CDP WebAuthn domain) standing in for a
 * phone or security key. Adds a passkey with the password and a code, unlocks reveals with it, turns Passkey required
 * on (the code field goes away), signs in with the passkey and with a recovery code, then turns the switch off with the
 * passkey and removes it. Chrome only: Firefox has no virtual authenticator over BiDi yet, and Safari is checked by hand.
 */
async function passkeys(a, { email, owned, replacement, key, recoveryCodes, codeStepUsed, secret, bootstrapRoom, cookies }) {
  const passkeyRows = () => sql(`SELECT COUNT(*) FROM account_passkeys WHERE ${owned};`);
  const answered = (path, method = 'POST') => a.waitForResponse(response => new URL(response.url()).pathname === path
    && response.request().method() === method);
  const signInWithPassword = async () => {
    await bootstrapRoom(4);
    await clickOn(a, 'kn-public-header a[href*="auth=signin"]');
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', replacement);
    const passwordStep = answered('/api/v1/browser/login');
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    assert.equal((await passwordStep).status(), 200, 'password step answered');
  };
  const signOut = async () => {
    await clickOn(a, '.session-controls button');
    await a.waitForSelector('#home-heading', { visible: true });
  };

  stage = 'PASSKEY_AUTHENTICATOR';
  const cdp = await a.createCDPSession();
  await cdp.send('WebAuthn.enable', { enableUI: false });
  const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: { protocol: 'ctap2',
    transport: 'internal', hasResidentKey: true, hasUserVerification: true, isUserVerified: true,
    automaticPresenceSimulation: true } });

  stage = 'PASSKEY_ADD';
  await signInWithPassword();
  await clickOn(a, '#auth-code-switch');
  await fillIn(a, '#auth-code', recoveryCodes[1]);
  const recoveryAnswer = answered('/api/v1/browser/login/second-factor');
  await clickOn(a, '[role="dialog"] button[type="submit"]');
  assert.equal((await recoveryAnswer).status(), 200, 'a second recovery code signs in');
  await a.waitForSelector('.shell.authenticated', { visible: true });
  await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
  await a.waitForSelector('#passkeys-none', { visible: true });
  await clickOn(a, '#passkeys-add');
  await fillIn(a, '#passkey-name', 'Fixture passkey');
  await fillIn(a, '#passkey-password', replacement);
  // A code is taken once per 30 s step, so use a step after the one that signed in earlier.
  while (totpStep() <= codeStepUsed) await new Promise(done => setTimeout(done, 250));
  await fillIn(a, '#passkey-code', totp(key, totpStep()));
  const options = answered('/api/v1/account/passkeys/options');
  const added = answered('/api/v1/account/passkeys');
  await clickOn(a, '#passkey-add-submit');
  assert.equal((await options).status(), 200, 'creation options issued');
  const addedAnswer = await added;
  assert.equal(addedAnswer.status(), 200, `passkey added (${addedAnswer.status()})`);
  assert.equal(addedAnswer.headers()['cache-control'], 'no-store');
  await a.waitForFunction(() => document.querySelector('#passkeys-list')?.textContent?.includes('Fixture passkey'));
  assert.equal(passkeyRows(), '1', 'one passkey stored');
  const { credentials } = await cdp.send('WebAuthn.getCredentials', { authenticatorId });
  assert.equal(credentials.length, 1, 'the authenticator holds the passkey');

  stage = 'PASSKEY_UNLOCK';
  // Spend this session's reveals, as ten quick reveals would, so the next reveal asks to unlock (ADR-0033 §2).
  sql(`INSERT INTO browser_session_reveals (session_digest, revealed_at) SELECT s.token_digest, now() FROM auth_sessions s,
    generate_series(1, 10) WHERE s.user_id = (SELECT id FROM users WHERE email = '${email}') AND s.transport_kind = 'BROWSER_COOKIE';`);
  await clickOn(a, 'nav a[href="/vault"]');
  await a.waitForSelector('.vault-card mat-expansion-panel-header', { visible: true });
  await clickOn(a, '.vault-card mat-expansion-panel-header ::-p-text(Browser session fixture)');
  await settled(a, 'mat-expansion-panel.mat-expanded .reveal-action');
  const refused = a.waitForResponse(response => /\/reveal$/.test(new URL(response.url()).pathname));
  await clickOn(a, 'mat-expansion-panel.mat-expanded .reveal-action');
  assert.equal((await refused).status(), 403, 'the spent budget asks to unlock');
  await a.waitForSelector('#unlock-reveals-passkey', { visible: true });
  await dialogSettled(a);
  await fillIn(a, '#unlock-reveals-password', replacement);
  const check = answered('/api/v1/browser/passkey-check');
  const unlocked = answered('/api/v1/browser/unlock');
  await clickOn(a, '#unlock-reveals-passkey');
  assert.equal((await check).status(), 200, 'passkey check issued');
  const unlockAnswer = await unlocked;
  assert.ok(unlockAnswer.status() >= 200 && unlockAnswer.status() < 300, `unlocked with the passkey (${unlockAnswer.status()})`);
  await a.waitForFunction(value => document.querySelector('output.secret')?.textContent === value, {}, secret);
  await clickOn(a, 'mat-expansion-panel.mat-expanded .reveal-action');await a.waitForSelector('output.secret', { hidden: true });

  stage = 'PASSKEY_REQUIRED_ON';
  await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
  await clickOn(a, '#passkey-required-on');
  await fillIn(a, '#passkey-password', replacement);
  const on = answered('/api/v1/account/passkeys/required');
  await clickOn(a, '#passkey-required-on-submit');
  assert.equal((await on).status(), 200, 'Passkey required turned on');
  await a.waitForFunction(() => document.querySelector('#passkey-required-state')?.textContent?.startsWith('On.'));
  assert.equal(sql(`SELECT passkey_required FROM account_second_factor WHERE ${owned};`), 't', 'switch stored');
  await signOut();

  stage = 'PASSKEY_SIGN_IN';
  await signInWithPassword();
  await a.waitForSelector('#auth-passkey', { visible: true });
  assert.equal(await a.$('#auth-code'), null, 'no code field while Passkey required is on');
  const passkeyAnswer = answered('/api/v1/browser/login/second-factor');
  await clickOn(a, '#auth-passkey');
  const signedIn = await passkeyAnswer;
  assert.equal(signedIn.status(), 200, 'the passkey signs in');
  assert.equal(signedIn.headers()['cache-control'], 'no-store');
  remember(JSON.parse(await signedIn.text()).csrf);
  await a.waitForSelector('.shell.authenticated', { visible: true });
  for (const entry of await cookies()) remember(entry.value);
  assert.equal(sql(`SELECT COUNT(*) FROM account_passkeys WHERE last_used_at IS NOT NULL AND ${owned};`), '1', 'last use kept');
  await signOut();

  stage = 'PASSKEY_RECOVERY';
  await signInWithPassword();
  await a.waitForSelector('#auth-passkey', { visible: true });
  await clickOn(a, '#auth-code-switch');
  await fillIn(a, '#auth-code', recoveryCodes[2]);
  const recovery = answered('/api/v1/browser/login/second-factor');
  await clickOn(a, '[role="dialog"] button[type="submit"]');
  assert.equal((await recovery).status(), 200, 'a recovery code still signs in');
  await a.waitForSelector('.shell.authenticated', { visible: true });

  stage = 'PASSKEY_REMOVE';
  await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
  await clickOn(a, '#passkey-required-off');
  await fillIn(a, '#passkey-password', replacement);
  const off = answered('/api/v1/account/passkeys/required');
  await clickOn(a, '#passkey-required-off-submit');
  assert.equal((await off).status(), 200, 'Passkey required turned off with the passkey');
  await a.waitForFunction(() => document.querySelector('#passkey-required-state')?.textContent?.startsWith('Off.'));
  await clickOn(a, '.passkey-remove');
  await fillIn(a, '#passkey-password', replacement);
  const removed = a.waitForResponse(response => /\/api\/v1\/account\/passkeys\/[^/]+\/remove$/.test(new URL(response.url()).pathname));
  await clickOn(a, '#passkey-remove-submit');
  assert.equal((await removed).status(), 200, 'passkey removed');
  await a.waitForSelector('#passkeys-none', { visible: true });
  assert.equal(passkeyRows(), '0', 'no passkey left');
  await cdp.send('WebAuthn.removeVirtualAuthenticator', { authenticatorId });
  await cdp.send('WebAuthn.disable');
  await cdp.detach();
  await signOut();
}

/**
 * ADR-0041 §9, in the session a recovery code just opened: save a made-up provider key with the password and a code,
 * which replaces the session while tab B holds a half-filled Vault form; tab B then saves that form; use the key, which
 * asks nothing more; and remove it. The fixture's API can't reach any provider (compose.browser-session.yml), so saving
 * reports an unchecked key and using it fails only once the key was read. Returns the step of the code it used.
 */
async function savedAiKey(a, b, { profile, email, owned, replacement, key, codeStepUsed, bootstrapRoom, cookies }) {
  const answered = (page, path) => page.waitForResponse(response => new URL(response.url()).pathname === path
    && response.request().method() === 'POST');
  const rows = () => sql(`SELECT COUNT(*) FROM account_ai_keys WHERE ${owned};`);
  const typedLabel = 'Half-filled during a confirmation';

  stage = 'AI_KEY_OTHER_TAB';
  await bootstrapRoom(4);
  await b.bringToFront();
  await b.goto(ORIGIN + '/vault/new', { waitUntil: 'networkidle0' });
  await b.waitForSelector('form input[name="label"]', { visible: true });
  await fillIn(b, 'form input[name="label"]', typedLabel);

  stage = 'AI_KEY_DISK';
  await a.bringToFront();
  await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
  await unfold(a, '#ai-settings details');
  await settled(a, '#saved-key-add');
  await clickOn(a, '#saved-key-add');
  await fillIn(a, '#saved-key-value', aiKey);
  // Not finding the key means something only if the browser wrote this very page to disk after the key was typed. So an
  // ordinary field, added next to the key's form and filled after it, has to show up there first.
  await a.evaluate(() => {
    const form = document.createElement('form'), field = document.createElement('input');
    field.id = field.name = 'disk-control';
    form.append(field);
    document.querySelector('#saved-key-form').after(form);
  });
  await fillIn(a, '#disk-control', diskControl);
  const noKeyOnDisk = async () => assert.ok(!(await onDisk(profile, aiKey)), 'no AI key on disk while it is in its field');
  for (let look = 1; !(await onDisk(profile, diskControl)); look++) {
    assert.ok(look <= 60, 'the browser keeps an ordinary field on disk');
    await noKeyOnDisk();
    // A browser can miss one change; the next one makes it write the page again.
    if (look % 10 === 0) await a.type('#disk-control', '.');
    await new Promise(done => setTimeout(done, 1000));
  }
  for (let look = 0; look < 6; look++) { await noKeyOnDisk();await new Promise(done => setTimeout(done, 1000)); }
  await a.evaluate(() => document.querySelector('#disk-control').form.remove());

  stage = 'AI_KEY_SAVE';
  await clickOn(a, '#saved-key-save');
  await a.waitForSelector('#confirm-ai-key-password', { visible: true });
  await dialogSettled(a);
  // A code is taken once per 30 s step, so use a step after the one that signed in earlier.
  while (totpStep() <= codeStepUsed) await new Promise(done => setTimeout(done, 250));
  const before = (await cookies()).find(entry => entry.name === SESSION).value;
  await fillIn(a, '#confirm-ai-key-password', replacement);
  const usedStep = totpStep();
  await fillIn(a, '#confirm-ai-key-code', totp(key, usedStep));
  const confirmed = answered(a, '/api/v1/account/ai-keys/confirm');
  const saved = answered(a, '/api/v1/account/ai-keys');
  await clickOn(a, 'button[form="confirm-ai-key-form"]');
  const confirmation = await confirmed;
  assert.equal(confirmation.status(), 200, `session confirmed (${confirmation.status()})`);
  remember(JSON.parse(await confirmation.text()).csrf);
  const savedAnswer = await saved;
  assert.equal(savedAnswer.status(), 200, `key saved (${savedAnswer.status()})`);
  await a.waitForSelector('#saved-keys-list', { visible: true });
  assert.equal(rows(), '1', 'one saved key');
  assert.equal(sql(`SELECT COUNT(*) FROM account_ai_keys WHERE ${owned} AND position(convert_to('${aiKey}', 'UTF8') in sealed_key) > 0;`),
    '0', 'the key is not stored in the clear');

  stage = 'AI_KEY_SESSION_REPLACED';
  const after = (await cookies()).find(entry => entry.name === SESSION).value;
  remember(after);
  assert.ok(before !== after, 'the confirmation issued a new session cookie');
  const old = await call('POST', '/api/v1/browser/bootstrap', { tls: true, body: '{}', headers: { Origin: ORIGIN,
    Cookie: `${SESSION}=${before}`, 'X-Keynest-Browser': '1', 'Content-Type': 'application/json' } });
  assert.equal(old.status, 401, 'the old cookie is dead on the server');
  await b.bringToFront();
  assert.equal(await b.$eval('form input[name="label"]', input => input.value), typedLabel, 'the other tab kept its form');
  await fillIn(b, 'form input[type="password"]', synthPassword('Ff5!'));
  const created = answered(b, '/api/v1/vault/items');
  await clickOn(b, 'form button[type="submit"]');
  assert.equal((await created).status(), 200, 'the other tab saves with the new session');
  await b.waitForFunction(() => location.pathname === '/vault');

  stage = 'AI_KEY_USE';
  await a.bringToFront();
  await unfold(a, '#ai-settings details + details');
  await a.waitForSelector('kn-saved-key-note', { visible: true });
  await settled(a, 'kn-policy-explanation button[type="submit"]');
  assert.equal(await a.$('#provider-key'), null, 'no key field while the saved key is used');
  stage = 'AI_KEY_USE_ASK';
  const used = answered(a, '/api/v1/ai/policy/explain');
  await clickOn(a, 'kn-policy-explanation button[type="submit"]');
  const usedAnswer = await used;
  assert.equal(usedAnswer.status(), 502, `the provider can not be reached (${usedAnswer.status()})`);
  assert.equal(await a.$('#confirm-ai-key-code'), null, 'saving already confirmed this session');
  assert.equal(sql(`SELECT c.uses_left FROM browser_session_ai_confirmations c JOIN auth_sessions s
    ON s.token_digest = c.session_digest WHERE s.user_id = (SELECT id FROM users WHERE email = '${email}');`), '49', 'one use counted');
  const storage = await a.evaluate(() => JSON.stringify([{ ...sessionStorage }, { ...localStorage }]));
  noSecretIn(storage, 'no AI key in storage');
  return usedStep;
}

/** Removes the saved key again. It stays until the agent has asked its questions, so those ran beside a real key. */
async function removeAiKey(a, { owned }) {
  stage = 'AI_KEY_REMOVE';
  await unfold(a, '#ai-settings details');
  await settled(a, '.saved-key-remove');
  await clickOn(a, '.saved-key-remove');
  const removed = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/account/ai-keys/gemini/remove');
  await clickOn(a, '#saved-key-remove-confirm');
  assert.equal((await removed).status(), 200, 'key removed');
  await a.waitForSelector('#saved-key-add', { visible: true });
  assert.equal(sql(`SELECT COUNT(*) FROM account_ai_keys WHERE ${owned};`), '0', 'no saved key left');
}

/** At a phone's width nothing reaches past the screen's side, so nobody has to scroll sideways to read or press it. */
async function fitsAPhone(page, parts) {
  const before = page.viewport() ?? { width: 1280, height: 900 };
  await page.setViewport({ width: 390, height: 844 });
  // The browser's answer can come before the page is laid out again. Measured once, so a real fault still fails.
  await page.waitForFunction(() => innerWidth === 390);
  const wide = await page.evaluate(async selectors => {
    for (let frame = 0; frame < 2; frame++) await new Promise(requestAnimationFrame);
    const root = document.documentElement;
    return [
      ...(innerWidth !== 390 ? [`width ${innerWidth}`] : []),
      ...(root.scrollWidth > root.clientWidth ? [`page ${root.scrollWidth} in ${root.clientWidth}`] : []),
      ...selectors.flatMap(selector => {
        const box = document.querySelector(selector)?.getBoundingClientRect();
        if (!box || !box.width || !box.height) return [`${selector.replace(/^[#.]/, '')} missing`];
        return box.left < -1 || box.right > innerWidth + 1 ? [`${selector.replace(/^[#.]/, '')} ${Math.round(box.left)} to ${Math.round(box.right)}`] : [];
      })];
  }, parts);
  await page.setViewport(before);
  // Short and plain, or the report leaves the message out.
  assert.equal(wide.length, 0, `too wide for a phone: ${wide.join(', ')}`.slice(0, 120));
}

/**
 * ADR-0044, from a signed-out browser: an AI agent opens the approval page, the owner signs in there and approves with
 * the password and a code, and the agent, played by this script, exchanges the one-time code and asks its three
 * questions. No answer may hold anything the run remembers, and the account holds Vault passwords, a saved AI key, an
 * authenticator key and recovery codes by then. Also Cancel, a request that wants to return elsewhere, the page inside a
 * frame, and Disconnect. Ends signed in on the Account page and returns the step of the last code used.
 */
async function agentConnection(a, { frames, timeline, email, owned, replacement, key, codeStepUsed, bootstrapRoom, cookies }) {
  const resource = ORIGIN + '/api/v1/mcp';
  const clientId = 'https://claude.ai/oauth/claude-code-client-metadata';
  const verifier = remember(randomBytes(32).toString('base64url'));
  const state = remember(`state+/=& ${randomUUID()}`);
  const answered = path => a.waitForResponse(response => new URL(response.url()).pathname === path
    && response.request().method() === 'POST');
  const json = reply => JSON.parse(reply.text);
  const freshCode = async after => {
    while (totpStep() <= after) await new Promise(done => setTimeout(done, 250));
    return totpStep();
  };
  const live = () => sql(`SELECT COUNT(*) FROM agent_connections WHERE ended_at IS NULL AND ${owned};`);

  stage = 'AGENT_FIRST_CALL';
  const discover = { jsonrpc: '2.0', id: 1, method: 'server/discover', params: { _meta: {
    'io.modelcontextprotocol/protocolVersion': '2026-07-28', 'io.modelcontextprotocol/clientCapabilities': {} } } };
  const mcp = (body, token, name) => call('POST', '/api/v1/mcp', { body: JSON.stringify(body), headers: {
    'Content-Type': 'application/json', Accept: 'application/json, text/event-stream', 'MCP-Protocol-Version': '2026-07-28',
    'Mcp-Method': body.method, ...(name ? { 'Mcp-Name': name } : {}), ...(token ? { Authorization: 'Bearer ' + token } : {}) } });
  const first = await mcp(discover);
  assert.equal(first.status, 401, 'an agent without a token is refused');
  assert.ok(first.headers['www-authenticate']?.includes(resource + '/metadata'), 'the refusal says where to look');
  const metadata = json(await call('GET', '/.well-known/oauth-authorization-server'));
  assert.equal(metadata.authorization_endpoint, ORIGIN + '/connect', 'the approval page is Manager Web');

  // The agent's own address on this computer: it notes what the browser brought back.
  let arrived;
  const agent = createHttpServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/callback') arrived?.(url.searchParams);
    res.setHeader('Content-Type', 'text/plain');res.end('Synthetic agent');
  });
  await new Promise((done, reject) => { agent.once('error', reject);agent.listen(0, '127.0.0.1', done); });
  const back = `http://localhost:${agent.address().port}/callback`;
  const nextArrival = () => new Promise((done, reject) => {
    const limit = setTimeout(() => reject(Object.assign(new Error('the browser never came back'), { name: 'TimeoutError' })), 20000);
    arrived = found => { clearTimeout(limit);done(found); };
  });
  const page = changes => {
    const query = new URLSearchParams({ response_type: 'code', client_id: clientId, redirect_uri: back, state, resource,
      scope: 'keynest:public-rules', code_challenge: createHash('sha256').update(verifier).digest('base64url'),
      code_challenge_method: 'S256', ...changes });
    return `${metadata.authorization_endpoint}?${query}`;
  };
  try {
    stage = 'AGENT_SIGN_IN_ON_PAGE';
    await bootstrapRoom(4);
    await a.goto(page(), { waitUntil: 'networkidle0' });
    await a.waitForSelector('#connect-sign-in', { visible: true });
    assert.ok(!(await a.$eval('main', node => node.textContent)).includes('Claude Code'), 'no agent is named before the sign-in');
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', replacement);
    await clickOn(a, 'kn-auth-form button[type="submit"]');
    await a.waitForSelector('#auth-code', { visible: true });
    let step = await freshCode(codeStepUsed);
    await fillIn(a, '#auth-code', totp(key, step));
    const checked = answered('/api/v1/account/agents/check');
    await clickOn(a, 'kn-auth-form button[type="submit"]');
    assert.equal((await checked).status(), 200, 'the request is checked after the sign-in');
    await a.waitForSelector('#connect-form', { visible: true });
    for (const entry of await cookies()) remember(entry.value);
    const shown = await a.$eval('main', node => node.textContent);
    assert.ok(shown.includes('Connect Claude Code to Keynest?') && shown.includes('Keynest can’t prove that'), 'the page says who asks');
    assert.equal(await a.$eval('#connect-returns-to', node => node.textContent), 'localhost', 'the page says where it leads');
    assert.equal(live(), '0', 'asking stores nothing');

    stage = 'AGENT_PAGE_ON_A_PHONE';
    await fitsAPhone(a, ['h1', '#connect-form', '#connect-password', '#connect-code', '#connect-approve', '#connect-cancel']);

    stage = 'AGENT_WRONG_PASSWORD';
    await fillIn(a, '#connect-password', 'Synthetic wrong password!42');await fillIn(a, '#connect-code', '000000');
    const wrong = answered('/api/v1/account/agents/approve');
    await clickOn(a, '#connect-approve');
    assert.equal((await wrong).status(), 403, 'a wrong password approves nothing');
    await a.waitForFunction(() => document.querySelector('kn-inline-error')?.textContent.includes('password is not right'));
    // The notice also shows for a moment over the bottom of the page.
    await a.waitForSelector('mat-snack-bar-container', { hidden: true });
    assert.equal(live(), '0', 'nothing connected');

    stage = 'AGENT_APPROVE';
    step = await freshCode(step);
    await clickOn(a, 'input[name="connectDays"][value="1"]');
    await fillIn(a, '#connect-password', replacement);await fillIn(a, '#connect-code', totp(key, step));
    let returned = nextArrival();
    await clickOn(a, '#connect-approve');
    const approved = await returned;
    const code = remember(approved.get('code') ?? '');
    assert.ok(approved.get('state') === state && approved.get('iss') === metadata.issuer, 'state and issuer come back');
    assert.equal(sql(`SELECT round(extract(epoch FROM expires_at - approved_at) / 3600) FROM agent_connections WHERE ${owned};`), '24', 'one day was chosen');

    stage = 'AGENT_EXCHANGE';
    const exchange = await call('POST', '/api/v1/agents/token', { headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({ grant_type: 'authorization_code', code, client_id: clientId, redirect_uri: back,
        code_verifier: verifier, resource }).toString() });
    assert.equal(exchange.status, 200, `the code is exchanged (${exchange.status})`);
    const token = json(exchange).access_token;

    stage = 'AGENT_TOOLS';
    const ask = (name, input = {}) => mcp({ ...discover, id: 2, method: 'tools/call',
      params: { ...discover.params, name, arguments: input } }, token, name);
    for (const reply of [await mcp(discover, token), await ask('keynest_builtin_rules'), await ask('keynest_status'),
      await ask('keynest_website_rules', { domain: 'example.com' })]) {
      assert.equal(reply.status, 200, 'the agent is answered');
      assert.ok(!json(reply).error && json(reply).result.isError !== true, 'the answer is no error');
      for (const where of [reply.text, JSON.stringify(reply.headers)]) noSecretIn(where, 'nothing of the account in an answer');
      assert.ok(!reply.text.includes(email), 'no account name in an answer');
    }
    remember(token);

    stage = 'AGENT_OTHER_ROUTES';
    for (const path of ['/api/v1/vault/items', '/api/v1/account/agents', '/api/v1/account/ai-keys'])
      assert.equal((await call('GET', path, { headers: { Authorization: 'Bearer ' + token } })).status, 401, 'the token opens nothing else');

    stage = 'AGENT_CANCEL';
    await bootstrapRoom(2);
    await a.goto(page(), { waitUntil: 'networkidle0' });
    await a.waitForSelector('#connect-already', { visible: true });
    returned = nextArrival();
    await clickOn(a, '#connect-cancel');
    const refusal = await returned;
    assert.ok(refusal.get('error') === 'access_denied' && refusal.get('state') === state && !refusal.has('code'), 'the agent hears the refusal');

    stage = 'AGENT_RETURNS_ELSEWHERE';
    await bootstrapRoom(2);
    await a.goto(page({ redirect_uri: frames + '/elsewhere' }), { waitUntil: 'networkidle0' });
    await a.waitForSelector('#connect-refused', { visible: true });
    assert.equal(new URL(a.url()).origin, ORIGIN, 'the browser stays on Keynest');
    assert.equal(await a.$('#connect-password'), null, 'no password is asked for');

    stage = 'AGENT_FRAME';
    const metadataReads = () => timeline.filter(entry => entry.path === '/api/v1/mcp/metadata').length;
    const readsBefore = metadataReads();
    assert.ok(readsBefore >= 1, 'the page itself reads the metadata');
    await a.goto(`${frames}/frame?${new URLSearchParams({ page: page() })}`, { waitUntil: 'networkidle0' });
    assert.equal(metadataReads(), readsBefore, 'the page does not run inside another site');

    stage = 'AGENT_DISCONNECT';
    await bootstrapRoom(2);
    await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
    await unfold(a, '#connected-agents details');
    await settled(a, '.agent-disconnect');
    assert.ok((await a.$eval('#agents-list', node => node.textContent)).includes('Claude Code'), 'the connection is listed');
    await fitsAPhone(a, ['#agents-list', '.agent-disconnect']);
    await clickOn(a, '.agent-disconnect');
    const ended = a.waitForResponse(response => /\/api\/v1\/account\/agents\/[^/]+\/disconnect$/.test(new URL(response.url()).pathname));
    await clickOn(a, '#agent-disconnect-confirm');
    assert.equal((await ended).status(), 200, 'disconnected');
    await a.waitForSelector('#agents-none', { visible: true });
    assert.equal((await ask('keynest_status')).status, 401, 'the token stops working at once');
    const storage = await a.evaluate(() => JSON.stringify([{ ...sessionStorage }, { ...localStorage }]));
    noSecretIn(storage, 'nothing of the connection in storage');
    return step;
  } finally {
    agent.close();
  }
}

/** A made-up provider key and a word typed in an ordinary field, to look for in the browser's files. */
const aiKey = remember(`AIza-fixture-${randomUUID()}`);
const diskControl = `disk-control-${randomUUID()}`;

/** The raw LZ4 block in Firefox's `mozLz40` files, such as the ones it restores tabs from. */
function mozLz4(file) {
  if (file.subarray(0, 8).toString('latin1') !== 'mozLz40\0') return file;
  const out = Buffer.alloc(file.readUInt32LE(8));
  let at = 12, to = 0;
  const length = first => { let total = first;if (first === 15) { let more;do { more = file[at++];total += more; } while (more === 255); }return total; };
  while (at < file.length) {
    const token = file[at++];
    const literals = length(token >> 4);
    file.copy(out, to, at, at + literals);at += literals;to += literals;
    if (at >= file.length) break;
    const back = file.readUInt16LE(at);at += 2;
    for (let left = length(token & 15) + 4; left > 0; left--, to++) out[to] = out[to - back];
  }
  return out.subarray(0, to);
}

/** Whether a value is in any file of the browser's profile, as UTF-8 or UTF-16. */
async function onDisk(profile, value) {
  for (const entry of await readdir(profile, { recursive: true, withFileTypes: true })) {
    if (!entry.isFile()) continue;
    // The browser is still at work: a file can go away, or be half written and then not unpack until the next look.
    const raw = await readFile(join(entry.parentPath, entry.name)).catch(() => Buffer.alloc(0));
    let file = raw;
    try { file = mozLz4(raw); } catch { /* looked at as it is */ }
    if (file.includes(value, 0, 'utf8') || file.includes(value, 0, 'utf16le')) return true;
  }
  return false;
}

async function main() {
  stage = 'BUILD';
  const root = resolve(fileURLToPath(new URL('../dist/manager-web-browser-cookie/browser/', import.meta.url)));
  const policy = validatePolicy(JSON.parse(await readFile(join(root, policyFile), 'utf8')));
  assert.equal(policy.apiBaseUrl, '/api/v1');
  // The minifier may quote strings with ", ' or ` (Angular 22's uses backticks).
  const bundles = execFileSync('grep', ['-rlE', 'sessionTransport:["\'`]browser-cookie["\'`]', root]).toString();
  assert.ok(bundles.length > 0, 'browser-cookie build expected');

  stage = 'TLS';
  const scratch = await mkdtemp(join(tmpdir(), 'keynest-browser-session-'));
  execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1', '-subj', '/CN=localhost',
    '-addext', 'subjectAltName=DNS:localhost', '-keyout', join(scratch, 'key.pem'), '-out', join(scratch, 'cert.pem')],
  { stdio: 'ignore', timeout: 30000 });

  /** Proxy instrumentation: arrival and completion times per lifecycle path, and an optional one-shot delay. */
  const timeline = [];
  /**
   * The API admits 10 browser bootstraps a minute per client (BrowserCsrfState). The Chrome and Firefox runs reach it
   * from one address, one right after the other, and each sign-out makes both tabs bootstrap again, so a quick run can
   * use up the minute and get 429 on its next sign-in. Before a step that bootstraps, wait until the admissions the
   * database recorded in the last minute leave room for `needed` more.
   */
  async function bootstrapRoom(needed) {
    for (const started = Date.now(); ;) {
      const recent = Number(sql("SELECT COUNT(*) FROM browser_csrf_admissions WHERE accepted_at > now() - interval '61 seconds';"));
      if (recent + needed <= 10) return;
      assert.ok(Date.now() - started < 65000, 'bootstrap admissions free up within a minute');
      await new Promise(done => setTimeout(done, 1000));
    }
  }
  let delayLogin = 0;
  const front = createHttpsServer({ key: await readFile(join(scratch, 'key.pem')), cert: await readFile(join(scratch, 'cert.pem')) },
    async (req, res) => {
      try {
        const path = new URL(req.url, ORIGIN).pathname;
        if (path.startsWith('/api/v1/')) {
          const headers = {};
          for (const name of FORWARDED) if (req.headers[name] !== undefined) headers[name] = req.headers[name];
          const entry = { path, method: req.method, arrived: Date.now(), done: 0, status: 0, stage,
            sessionCookieSent: (req.headers.cookie ?? '').includes(SESSION + '='),
            keynestCookieSent: (req.headers.cookie ?? '').includes('__Host-keynest-') };
          timeline.push(entry);
          const delay = path === '/api/v1/browser/login' ? delayLogin : 0;
          if (delay) delayLogin = 0;
          const upstream = httpRequest(API + req.url, { method: req.method, headers, timeout: 20000 }, reply => {
            const chunks = [];
            reply.on('data', chunk => chunks.push(chunk));
            reply.on('end', () => setTimeout(() => {
              entry.done = Date.now();entry.status = reply.statusCode;
              for (const header of [reply.headers['set-cookie'] ?? []].flat()) {
                const value = /^__Host-keynest-[a-z]+=([^;]*)/.exec(header)?.[1];
                if (value) { issuedCookies.add(value);secrets.add(value); }
              }
              const body = Buffer.concat(chunks).toString();
              proxiedBodies.push(body);
              if (path.startsWith('/api/v1/browser/') && body.startsWith('{')) {
                try {
                  const csrf = JSON.parse(body).csrf;
                  // A value too short to search for is never added (it could match by accident); the JSON stage fails on it.
                  if (csrf) { if (csrf.length < 16) shortSeen = true;else secrets.add(csrf); }
                } catch { /* not JSON */ }
              }
              res.writeHead(reply.statusCode, reply.headers);res.end(Buffer.concat(chunks));
            }, delay));
          });
          upstream.on('timeout', () => upstream.destroy());
          upstream.on('error', () => { if (!res.headersSent) res.writeHead(502);res.end(); });
          req.pipe(upstream);return;
        }
        const file = resolve(root, '.' + path);
        if (file !== root && !file.startsWith(root + '/')) { res.writeHead(404).end();return; }
        let data;
        try { data = await readFile(file); } catch { data = await readFile(join(root, 'index.html')); }
        if (file === root || extname(file) === '.html' || !extname(file)) {
          res.setHeader('Content-Type', 'text/html');
          for (const [name, value] of Object.entries(staticHeaders)) res.setHeader(name, value);
        } else res.setHeader('Content-Type', ({ '.js': 'application/javascript', '.css': 'text/css', '.ico': 'image/x-icon',
          '.svg': 'image/svg+xml' })[extname(file)] ?? 'application/octet-stream');
        res.setHeader('X-Content-Type-Options', 'nosniff');res.end(data);
      } catch { if (!res.headersSent) res.writeHead(500);res.end(); }
    });
  /** A different site that tries a classic cross-site form POST. */
  const hostile = createHttpServer((req, res) => {
    res.setHeader('Content-Type', 'text/html');
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname === '/frame') {
      const page = url.searchParams.get('page') ?? '';
      res.end(`<iframe src="${page.replace(/&/g, '&amp;').replace(/"/g, '&quot;')}" width="900" height="700"></iframe>`);return;
    }
    res.end(`<form id="f" method="post" action="${ORIGIN}/api/v1/browser/logout" enctype="text/plain">`
      + '<input name="{}" value=""></form><script>document.getElementById("f").submit()</script>');
  });
  await new Promise((done, reject) => { front.once('error', reject);front.listen(8443, '127.0.0.1', done); });
  await new Promise((done, reject) => { hostile.once('error', reject);hostile.listen(0, '127.0.0.1', done); });
  const profile = await mkdtemp(join(tmpdir(), 'keynest-browser-profile-'));
  let browser;
  try {
    stage = 'SEED';
    // One long word, so a page that can't wrap an address fails every time and not only when a hyphen happens to help.
    const email = `csp-${randomUUID().replaceAll('-', '').padEnd(36, '0')}@example.invalid`;
    execFileSync('python3', [join(REPO, 'scripts/disposable_accounts.py'), '--disposable', email],
      { cwd: REPO, stdio: 'ignore', timeout: 20000 });
    // Bearer fixture data: one Vault item with a known synthetic secret (the cookie Web adds its own later).
    stage = 'SEED_LOGIN';
    const bearerLogin = await call('POST', '/api/v1/auth/login', { headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email, password: PASSWORD }) });
    assert.equal(bearerLogin.status, 200);
    const bearer = remember(JSON.parse(bearerLogin.text).token);
    stage = 'SEED_ITEM';
    const created = await call('POST', '/api/v1/vault/items', { headers: { 'Content-Type': 'application/json',
      Authorization: 'Bearer ' + bearer }, body: JSON.stringify({ label: 'Browser session fixture', generate: true }) });
    assert.equal(created.status, 200);
    const seeded = await call('POST', `/api/v1/vault/items/${JSON.parse(created.text).id}/reveal`, {
      headers: { Authorization: 'Bearer ' + bearer } });
    assert.equal(seeded.status, 200);
    const secret = remember(JSON.parse(seeded.text).password);

    stage = 'LAUNCH';
    const launching = Date.now();
    browser = await puppeteer.launch(BROWSER === 'firefox' ? {
      // The front listens on IPv4 loopback only, so localhost must not resolve to ::1 first.
      browser: 'firefox', executablePath: process.env.FIREFOX_BIN,
      headless: true, dumpio: false, userDataDir: profile, acceptInsecureCerts: true,
      // The job's first Firefox start reads it from a cold disk while the API, PostgreSQL and Docker share the runner. In
      // CI run 53034484471 `firefox --version` alone took 8 s (usually 1 to 3) and the 30 s default was not enough.
      timeout: 120_000,
      // Firefox writes its tabs to disk every 15 s, and less often when idle; every second lets the AI key's check see it.
      extraPrefsFirefox: { 'network.dns.disableIPv6': true, 'browser.sessionstore.interval': 1000,
        'browser.sessionstore.interval.idle': 1000 },
    } : {
      ...(process.env.CHROME_BIN ? { executablePath: process.env.CHROME_BIN } : { channel: 'chrome' }),
      headless: true, pipe: true, dumpio: false, userDataDir: profile, acceptInsecureCerts: true,
      args: ['--no-sandbox', '--disable-dev-shm-usage', '--disable-background-networking', '--ignore-certificate-errors',
        '--host-resolver-rules=MAP localhost 127.0.0.1'],
    });
    console.log(`KEYNEST_BROWSER_SESSION_LAUNCHED in ${Date.now() - launching} ms`);
    const a = await browser.newPage();
    // Firefox can open a new page behind the start tab, where rendering is throttled; Chrome headless never does.
    await a.bringToFront();
    a.setDefaultTimeout(20000);
    await a.setViewport({ width: 1280, height: 900 });
    pages.push(a);
    let pageErrors = 0, consoleErrors = 0;
    a.on('pageerror', () => { pageErrors++; });
    a.on('console', message => { if (message.type() === 'error') consoleErrors++; });
    diagnose = async () => {
      // Only fixed path names and status numbers of this stage's lifecycle requests, as the front saw them.
      const lifecycle = timeline.filter(entry => entry.stage === stage && entry.path.startsWith('/api/v1/browser/'))
        .slice(-6).map(entry => `${entry.path.slice('/api/v1/browser/'.length).replace(/[^a-z/-]/g, '')} ${Number(entry.status)}`)
        .join(' ') || 'none';
      const page = await Promise.race([a.evaluate(() => [
        document.querySelectorAll('mat-dialog-container').length, new URLSearchParams(location.search).has('auth'),
        document.visibilityState === 'visible' ? 'visible' : 'hidden', document.querySelectorAll('form:invalid').length,
        document.querySelectorAll('[aria-busy="true"]').length,
        [...document.querySelectorAll('kn-inline-error, [role="alert"]')].filter(node => node.textContent.trim()).length,
        document.querySelector('mat-dialog-container')?.hasAttribute('data-fixture-filled') === true,
        document.querySelector('#auth-email')?.value.length ?? -1, document.querySelector('#auth-password')?.value.length ?? -1,
        document.querySelector('.shell') !== null]), new Promise(done => setTimeout(() => done(null), 1000))]).catch(() => null);
      if (!Array.isArray(page)) return `page unread, lifecycle ${lifecycle}${trail ? ', ' + trail : ''}`;
      const [dialogs, authQuery, visibility, invalid, busy, errors, filled, emailLength, passwordLength, shell] = page;
      const count = value => (Number.isInteger(value) ? value : -1);
      // Bounded on its own: a slow cookie read must not cost the rest of the diagnosis.
      const sessionCookie = await Promise.race([
        (async () => (await cookies()).some(entry => entry.name === SESSION) ? 'yes' : 'no')(),
        new Promise(done => setTimeout(() => done('unread'), 500))]).catch(() => 'unread');
      return `page errors ${pageErrors}, console errors ${consoleErrors}, dialogs ${count(dialogs)}, `
        + `auth query ${authQuery === true}, ${visibility === 'visible' ? 'visible' : 'hidden'}, `
        + `invalid forms ${count(invalid)}, busy ${count(busy)}, shown errors ${count(errors)}, `
        + `filled dialog ${filled === true}, field lengths ${count(emailLength)}/${count(passwordLength)}, shell ${shell === true}, `
        + `session cookie ${sessionCookie}, lifecycle ${lifecycle}${trail ? ', ' + trail : ''}`;
    };
    const requests = [];
    a.on('request', request => {
      const url = new URL(request.url());
      if (url.origin === ORIGIN && url.pathname.startsWith('/api/v1/'))
        requests.push({ path: url.pathname, method: request.method(), headers: request.headers() });
    });
    const cookies = async () => (await a.cookies(ORIGIN)).filter(cookie => cookie.name.startsWith('__Host-keynest'));

    stage = 'HOME';
    await a.goto(ORIGIN + '/', { waitUntil: 'networkidle0' });
    await a.waitForSelector('#home-heading', { visible: true });
    assert.deepEqual(await cookies(), [], 'the public home page allocates no browser state');

    // Sub-stages only name the step that failed, so a failure in one browser points at its cause (D20).
    stage = 'SIGN_IN_LINK';
    await bootstrapRoom(4);
    await clickOn(a, 'kn-public-header a[href*="auth=signin"]');
    stage = 'SIGN_IN_DIALOG';
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    stage = 'SIGN_IN_FOCUS';
    // The dialog's initial focus lands on its title (autoFocus 'first-heading', #501), not on the link that opened it.
    await a.waitForFunction(() => document.activeElement?.id === 'auth-dialog-title', { timeout: 5000 });
    stage = 'SIGN_IN_FILL';
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', PASSWORD);
    stage = 'SIGN_IN_SUBMIT';
    const loginResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/browser/login');
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    const login = await loginResponse;
    stage = 'SIGN_IN_RESPONSE';
    assert.equal(login.status(), 200);
    assert.equal(login.headers()['cache-control'], 'no-store');
    const loginText = await login.text();
    const csrf = remember(JSON.parse(loginText).csrf);
    stage = 'SIGN_IN_SHELL';
    await a.waitForSelector('.shell.authenticated', { visible: true });

    stage = 'COOKIE_FLAGS';
    const jar = await cookies();
    const session = jar.find(cookie => cookie.name === SESSION);
    assert.ok(session, 'session cookie set');
    assert.equal(jar.filter(cookie => cookie.name === SESSION).length, 1, 'exactly one session cookie');
    remember(session.value);
    assert.ok(session.secure, 'session cookie Secure');
    assert.ok(session.httpOnly, 'session cookie HttpOnly');
    assert.ok(session.sameSite === 'Lax', 'session cookie SameSite Lax');
    assert.ok(session.path === '/', 'session cookie Path /');
    assert.ok(session.domain === 'localhost', 'session cookie host-only');
    assert.ok(session.session === true, 'session cookie has no Max-Age');
    assert.ok(!jar.some(cookie => cookie.name === BOOTSTRAP), 'bootstrap consumed at sign-in');
    noSecretIn(loginText, 'no cookie credential or bearer in JSON', [session.value, bearer, secret]);
    assert.ok(!(await a.evaluate(() => document.cookie)).includes('keynest'), 'cookies are HttpOnly');

    stage = 'STORAGE';
    const storage = await a.evaluate(() => JSON.stringify([{ ...sessionStorage }, { ...localStorage }]));
    noSecretIn(storage, 'no credential or CSRF value in storage');
    assert.ok(!storage.includes('keynest.token'), 'no bearer storage');

    stage = 'REVEAL';
    await clickOn(a, 'nav a[href="/vault"]');
    await a.waitForSelector('.vault-card mat-expansion-panel-header', { visible: true });
    await clickOn(a, '.vault-card mat-expansion-panel-header');
    // The disclosure opens with a clipped height transition: wait until a click at the centre reaches the button and
    // every animation has finished, so the panel's opened state is committed before Reveal is pressed (#328).
    await settled(a, '.reveal-action');
    const revealResponse = a.waitForResponse(response => /\/reveal$/.test(new URL(response.url()).pathname));
    await clickOn(a, '.reveal-action');
    const reveal = await revealResponse;
    assert.equal(reveal.status(), 200);
    assert.equal(reveal.headers()['cache-control'], 'no-store');
    await a.waitForFunction(value => document.querySelector('output.secret')?.textContent === value, {}, secret);
    await clickOn(a, '.reveal-action');await a.waitForSelector('output.secret', { hidden: true });

    // ADR-0028: the Overview's Password health check over the cookie, with the CSRF header and never a bearer.
    stage = 'HEALTH';
    await clickOn(a, 'nav a[href="/overview"]');
    await settled(a, 'button.health-check');
    const healthResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/vault/health'
      && response.request().method() === 'POST');
    await clickOn(a, 'button.health-check');
    const health = await healthResponse;
    assert.equal(health.status(), 200, `health check answered ${health.status()}`);
    assert.equal(health.headers()['cache-control'], 'no-store');
    const healthHeaders = health.request().headers();
    assert.ok(healthHeaders['x-keynest-csrf'] && !healthHeaders.authorization, 'the check uses the CSRF header, not a bearer');
    const healthReport = JSON.parse(await health.text());
    assert.ok(healthReport.checkedCount >= 1 && healthReport.unchecked.length === 0, 'the seeded item is checked');
    noSecretIn(await health.text(), 'no password in the health report');
    await a.waitForFunction(() => document.querySelector('kn-password-health [role="status"]')?.textContent.includes('Checked'));
    await clickOn(a, 'nav a[href="/vault"]');
    await a.waitForFunction(() => !document.querySelector('kn-password-health'));

    // #413 slice 6: add, edit and delete a Vault item through the cookie Web, checked with the bearer.
    stage = 'VAULT_CREATE';
    const typed = synthPassword('Aa7!');
    await clickOn(a, 'a[href="/vault/new"]');
    await a.waitForSelector('form input[name="label"]', { visible: true });
    await fillIn(a, 'form input[name="label"]', 'Cookie-added item');
    await fillIn(a, 'form input[type="password"]', typed);
    const createResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/vault/items'
      && response.request().method() === 'POST');
    await clickOn(a, 'form button[type="submit"]');
    const createdByCookie = await createResponse;
    // The status code is printed so a refusal (for example by the password policy) can be told from a failure.
    assert.equal(createdByCookie.status(), 200, `cookie create answered ${createdByCookie.status()}`);
    const addedId = JSON.parse(await createdByCookie.text()).id;
    await a.waitForFunction(() => location.pathname === '/vault');
    const addedReveal = await call('POST', `/api/v1/vault/items/${addedId}/reveal`, { headers: { Authorization: 'Bearer ' + bearer } });
    assert.equal(JSON.parse(addedReveal.text).password, typed, 'the cookie-added secret is stored for its owner');

    stage = 'VAULT_UPDATE';
    await a.goto(`${ORIGIN}/vault/edit/${addedId}`, { waitUntil: 'networkidle0' });
    await a.waitForSelector('form input[name="label"]', { visible: true });
    await fillIn(a, 'form input[name="label"]', 'Cookie-renamed item');
    const updateResponse = a.waitForResponse(response => response.request().method() === 'PUT'
      && new URL(response.url()).pathname === `/api/v1/vault/items/${addedId}`);
    await clickOn(a, 'form button[type="submit"]');
    assert.equal((await updateResponse).status(), 200, 'cookie update');
    await a.waitForFunction(() => location.pathname === '/vault');
    const renamed = await call('GET', `/api/v1/vault/items/${addedId}`, { headers: { Authorization: 'Bearer ' + bearer } });
    assert.equal(JSON.parse(renamed.text).label, 'Cookie-renamed item', 'cookie rename persisted');

    stage = 'VAULT_DELETE';
    await clickOn(a, '.vault-card mat-expansion-panel-header ::-p-text(Cookie-renamed item)');
    a.once('dialog', dialog => dialog.accept());
    await settled(a, 'button[aria-label="Delete item Cookie-renamed item"]');
    const deleteResponse = a.waitForResponse(response => response.request().method() === 'DELETE'
      && new URL(response.url()).pathname === `/api/v1/vault/items/${addedId}`);
    await clickOn(a, 'button[aria-label="Delete item Cookie-renamed item"]');
    assert.equal((await deleteResponse).status(), 200, 'cookie delete');
    const gone = await call('GET', `/api/v1/vault/items/${addedId}`, { headers: { Authorization: 'Bearer ' + bearer } });
    assert.equal(gone.status, 404, 'cookie delete persisted');

    // ADR-0036 step 2: the deleted item waits in Recently deleted; recover it, delete it again, then delete it for good.
    stage = 'VAULT_RECENTLY_DELETED';
    const bearerHeaders = { headers: { Authorization: 'Bearer ' + bearer } };
    await a.goto(ORIGIN + '/vault/recently-deleted', { waitUntil: 'networkidle0' });
    await settled(a, 'button[aria-label="Recover Cookie-renamed item"]');
    const recoverResponse = a.waitForResponse(response => response.request().method() === 'POST'
      && new URL(response.url()).pathname === `/api/v1/vault/recently-deleted/${addedId}/recover`);
    await clickOn(a, 'button[aria-label="Recover Cookie-renamed item"]');
    assert.equal((await recoverResponse).status(), 200, 'cookie recover');
    assert.equal((await call('GET', `/api/v1/vault/items/${addedId}`, bearerHeaders)).status, 200, 'cookie recover persisted');
    assert.equal((await call('DELETE', `/api/v1/vault/items/${addedId}`, bearerHeaders)).status, 200, 'second delete');
    await a.goto(ORIGIN + '/vault/recently-deleted', { waitUntil: 'networkidle0' });
    await settled(a, 'button[aria-label="Delete Cookie-renamed item for good"]');
    await clickOn(a, 'button[aria-label="Delete Cookie-renamed item for good"]');
    await a.waitForSelector('#batch-delete-count', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#batch-delete-count', '1');
    await fillIn(a, '#batch-delete-account-password', PASSWORD);
    const purgeResponse = a.waitForResponse(response => response.request().method() === 'POST'
      && new URL(response.url()).pathname === '/api/v1/vault/recently-deleted/delete-permanently');
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    assert.equal((await purgeResponse).status(), 200, 'cookie delete for good');
    const listing = JSON.parse((await call('GET', '/api/v1/vault/recently-deleted', bearerHeaders)).text);
    assert.ok(!listing.items.some(item => item.id === addedId), 'cookie delete for good persisted');

    // #413 slice 7: export, then restore that file, from the page with the browser session (no bearer in the page).
    stage = 'VAULT_EXPORT_RESTORE';
    const phrase = remember(`Synthetic backup phrase ${randomUUID()}`);
    const roundTrip = await a.evaluate(async ({ csrf, password, phrase }) => {
      const headers = { 'Content-Type': 'application/json', 'X-Keynest-CSRF': csrf };
      const post = (path, body) => fetch('/api/v1' + path, { method: 'POST', headers, body: JSON.stringify(body), credentials: 'same-origin' });
      const all = { destination: 'keynest', scope: 'all' };
      const preview = await post('/vault/exports/preview', all);
      const snapshot = preview.ok ? (await preview.json()).snapshot : '';
      const download = await post('/vault/exports/download', { ...all, snapshot, accountPassword: password, backupPassphrase: phrase });
      const bytes = new Uint8Array(download.ok ? await download.arrayBuffer() : new ArrayBuffer(0));
      let binary = '';for (const byte of bytes) binary += String.fromCharCode(byte);
      const file = btoa(binary);
      const review = await post('/vault/restores/preview', { file, backupPassphrase: phrase });
      const planId = review.ok ? (await review.json()).planId : '';
      const wrong = await post('/vault/restores/apply', { file, backupPassphrase: phrase, accountPassword: password + 'x', planId });
      const apply = await post('/vault/restores/apply', { file, backupPassphrase: phrase, accountPassword: password, planId });
      const result = apply.ok ? await apply.json() : {};
      return { statuses: [preview.status, download.status, review.status, wrong.status, apply.status],
        counts: ['restoredCount', 'updatedCount', 'skippedCount'].map(key => typeof result[key] === 'number' ? result[key] : -1),
        disposition: download.headers.get('content-disposition'), cache: download.headers.get('cache-control'), size: bytes.length };
    }, { csrf, password: PASSWORD, phrase });
    assert.deepEqual(roundTrip.statuses, [200, 200, 200, 403, 200], 'cookie export and restore');
    assert.ok(roundTrip.size > 0 && roundTrip.cache === 'no-store' && /keynest-vault\.keynest/.test(roundTrip.disposition ?? ''),
      'encrypted no-store attachment');
    // The file holds exactly the one seeded item; the result accounts for it once, and the Vault grows only by what
    // the restore reports as restored.
    assert.ok(roundTrip.counts.every(count => count >= 0) && roundTrip.counts.reduce((a, b) => a + b, 0) === 1,
      'restore result counts');
    const afterRestore = await call('GET', '/api/v1/vault/items', { headers: { Authorization: 'Bearer ' + bearer } });
    assert.equal(afterRestore.status, 200, 'Vault readable after restore');
    assert.equal(JSON.parse(afterRestore.text).length, 1 + roundTrip.counts[0], 'restored items match the result');

    // #413 slice 8a: the account password policy reads and saves with the browser session.
    stage = 'ACCOUNT_POLICY';
    const custom = { mode: 'custom', rules: { minLength: 9, maxLength: 128, minCategories: 1, requireUpper: false, requireLower: false,
      requireDigit: false, requireSymbol: false, excludeAmbiguous: false, forbidWhitespace: false, forbidUsernameSubstring: false,
      bannedSubstrings: [], bannedRegexes: [] } };
    const policyResults = await a.evaluate(async ({ csrf, custom }) => {
      const url = '/api/v1/account/password-policy';
      const read = await fetch(url, { headers: { 'X-Keynest-CSRF': csrf }, credentials: 'same-origin' });
      const saved = await fetch(url, { method: 'PUT', credentials: 'same-origin', body: JSON.stringify(custom),
        headers: { 'Content-Type': 'application/json', 'X-Keynest-CSRF': csrf } });
      const id = saved.ok ? (await saved.json()).id : '';
      return { statuses: [read.status, saved.status], id };
    }, { csrf, custom });
    assert.deepEqual(policyResults.statuses, [200, 200], 'account policy with the browser session');
    assert.notEqual(policyResults.id, 'keynest.default.v1', 'a custom policy was saved');
    const policyByBearer = await call('GET', '/api/v1/account/password-policy', { headers: { Authorization: 'Bearer ' + bearer } });
    assert.equal(JSON.parse(policyByBearer.text).id, policyResults.id, 'cookie-saved policy is the owner policy');
    const reset = await call('PUT', '/api/v1/account/password-policy', { body: '{"mode":"default"}',
      headers: { Authorization: 'Bearer ' + bearer, 'Content-Type': 'application/json' } });
    assert.equal(reset.status, 200, 'policy reset with the bearer');

    stage = 'CSRF_EVERY_USE';
    const apiCalls = requests.filter(request => !request.path.startsWith('/api/v1/browser/'));
    assert.ok(apiCalls.length >= 2);
    for (const method of ['POST', 'PUT', 'DELETE'])
      assert.ok(apiCalls.some(request => request.method === method && request.path.startsWith('/api/v1/vault/items')), method + ' seen');
    for (const request of apiCalls) {
      assert.ok(request.headers['x-keynest-csrf'], 'CSRF header on ' + request.method);
      assert.equal(request.headers.authorization, undefined, 'no bearer from the cookie Web');
    }

    stage = 'HOSTILE_ORIGIN';
    const cookie = `${SESSION}=${session.value}`;
    const item = JSON.parse(created.text).id;
    // Most hostile Origins are already refused by CORS. http://localhost:4200 is in the fixture's general CORS
    // allow-list, so it passes CORS and must be refused by Keynest's own browser Origin check.
    const appRefusal = '{"error":"browser_request_forbidden"}';
    for (const origin of ['https://evil.example', 'null', 'https://localhost:9443', 'http://localhost:8443',
      'http://localhost:4200']) {
      const refused = await call('POST', `/api/v1/vault/items/${item}/reveal`, { tls: true,
        headers: { Origin: origin, Cookie: cookie, 'X-Keynest-CSRF': csrf } });
      const logout = await call('POST', '/api/v1/browser/logout', { tls: true, body: '{}', headers: { Origin: origin,
        Cookie: cookie, 'X-Keynest-CSRF': csrf, 'X-Keynest-Browser': '1', 'Content-Type': 'application/json' } });
      const write = await call('POST', '/api/v1/vault/items', { tls: true, body: JSON.stringify({ label: 'Hostile' }),
        headers: { Origin: origin, Cookie: cookie, 'X-Keynest-CSRF': csrf, 'Content-Type': 'application/json' } });
      assert.equal(write.status, 403, 'hostile Origin write refused');
      for (const answer of [refused, logout]) {
        assert.equal(answer.status, 403, 'hostile Origin refused');
        // Lifecycle routes have their own CORS entry (configured origin only), so only reveal reaches the app check.
        if (origin === 'http://localhost:4200' && answer === refused)
          assert.equal(answer.text, appRefusal, 'refused by the browser Origin check');
        else assert.ok(answer.text === appRefusal || answer.text === 'Invalid CORS request', 'fixed refusal body');
      }
    }
    stage = 'FORM_REFUSAL';
    for (const type of ['application/x-www-form-urlencoded', 'multipart/form-data; boundary=x', 'text/plain']) {
      const form = await call('POST', '/api/v1/browser/logout', { tls: true, body: '{}', headers: { Origin: ORIGIN,
        Cookie: cookie, 'X-Keynest-CSRF': csrf, 'Content-Type': type } });
      assert.equal(form.status, 415, type);
    }
    // A real cross-site form POST from another site: it must reach the front without the Lax session cookie.
    const formsBefore = timeline.filter(entry => entry.path === '/api/v1/browser/logout').length;
    const attacker = await browser.newPage();
    await attacker.goto(`http://127.0.0.1:${hostile.address().port}/`, { waitUntil: 'networkidle0' }).catch(() => {});
    await attacker.close();
    // The navigation can finish before the POST is recorded at the front; wait briefly rather than race it.
    for (const started = Date.now(); timeline.filter(entry => entry.path === '/api/v1/browser/logout').length === formsBefore
      && Date.now() - started < 5000;) await new Promise(done => setTimeout(done, 20));
    const forms = timeline.filter(entry => entry.path === '/api/v1/browser/logout').slice(formsBefore);
    assert.equal(forms.length, 1, 'the cross-site form POST reached the front');
    assert.ok(forms[0].method === 'POST' && !forms[0].sessionCookieSent, 'SameSite=Lax kept the session cookie home');
    const stillLive = await call('POST', '/api/v1/browser/bootstrap', { tls: true, body: '{}', headers: { Origin: ORIGIN,
      Cookie: cookie, 'X-Keynest-Browser': '1', 'Content-Type': 'application/json' } });
    assert.equal(stillLive.status, 200);
    assert.equal(JSON.parse(stillLive.text).authenticated, true, 'session survives hostile requests');
    remember(JSON.parse(stillLive.text).csrf);

    stage = 'CLEAR_LIVE';
    const clearLive = await a.evaluate(async () => (await fetch('/api/v1/browser/clear', { method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Keynest-Browser': '1' }, body: '{}' })).status);
    assert.equal(clearLive, 409);
    assert.ok((await cookies()).some(entry => entry.name === SESSION), 'clear never signs out');

    stage = 'CROSS_TAB_DISCOVER';
    const b = await browser.newPage();
    b.setDefaultTimeout(20000);
    await b.setViewport({ width: 1280, height: 900 });
    pages.push(b);
    await bootstrapRoom(2);
    await b.goto(ORIGIN + '/vault', { waitUntil: 'networkidle0' });
    await b.waitForSelector('.shell.authenticated', { visible: true });
    stage = 'CROSS_TAB_SIGN_OUT';
    // Background tabs throttle animation frames, which Puppeteer's actionability checks wait for.
    await a.bringToFront();
    await clickOn(a, '.session-controls button');
    await a.waitForSelector('#home-heading', { visible: true });
    stage = 'CROSS_TAB_OTHER_TAB';
    await b.bringToFront();
    await b.waitForSelector('#home-heading', { visible: true });
    await a.bringToFront();
    assert.ok(!(await cookies()).some(entry => entry.name === SESSION), 'session cookie expired');
    const revoked = await call('POST', '/api/v1/browser/bootstrap', { tls: true, body: '{}', headers: { Origin: ORIGIN,
      Cookie: cookie, 'X-Keynest-Browser': '1', 'Content-Type': 'application/json' } });
    assert.equal(revoked.status, 401, 'the old cookie is dead on the server');

    stage = 'DELAYED_ORDERING';
    // Tab A's sign-in answer is held for 3 s after the API committed it. Tab B opens a workspace page meanwhile:
    // its discovery must wait for A's lock, then adopt the newer session rather than act on stale state.
    timeline.length = 0;
    delayLogin = 3000;
    await a.bringToFront();
    await bootstrapRoom(4);
    await clickOn(a, 'kn-public-header a[href*="auth=signin"]');
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', PASSWORD);
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    // Start tab B only once A's sign-in is held at the front, so B's discovery is necessarily concurrent with it.
    for (const started = Date.now(); !timeline.some(entry => entry.path === '/api/v1/browser/login');)
      { assert.ok(Date.now() - started < 15000, 'sign-in reached the front');await new Promise(done => setTimeout(done, 20)); }
    await b.goto(ORIGIN + '/vault', { waitUntil: 'domcontentloaded' });
    await a.waitForSelector('.shell.authenticated', { visible: true });
    // A background tab's animation frames are throttled (Firefox: about one a second); A is settled, so bring B forward.
    await b.bringToFront();
    await b.waitForSelector('.shell.authenticated', { visible: true });
    const signIn = timeline.find(entry => entry.path === '/api/v1/browser/login');
    const bootstraps = timeline.filter(entry => entry.path === '/api/v1/browser/bootstrap');
    assert.equal(bootstraps.filter(entry => entry.arrived < signIn.arrived).length, 1, 'only A bootstrapped before its sign-in');
    const lateDiscovery = bootstraps.filter(entry => entry.arrived >= signIn.arrived);
    assert.ok(signIn.done > 0 && lateDiscovery.length >= 1, 'tab B discovered after the delayed sign-in');
    assert.ok(lateDiscovery.every(entry => entry.arrived >= signIn.done), 'discovery waited for the delayed answer');
    for (const page of [a, b]) {
      await page.bringToFront();
      await clickOn(page, 'nav a[href="/vault"]');
      await page.waitForSelector('.vault-card mat-expansion-panel-header', { visible: true });
    }
    for (const entry of await cookies()) remember(entry.value);
    stage = 'STORAGE_BOTH_TABS';
    for (const page of [a, b]) {
      const both = await page.evaluate(() => JSON.stringify([{ ...sessionStorage }, { ...localStorage }]));
      noSecretIn(both, 'no credential or CSRF value in either tab');
      assert.ok(!both.includes('keynest.token'), 'no bearer storage in either tab');
    }

    stage = 'CLEAR_AFTER_SIGN_OUT';
    await a.bringToFront();
    await clickOn(a, '.session-controls button');
    await a.waitForSelector('#home-heading', { visible: true });
    await b.bringToFront();
    await b.waitForSelector('#home-heading', { visible: true });
    await a.bringToFront();
    const cleared = await a.evaluate(async () => (await fetch('/api/v1/browser/clear', { method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Keynest-Browser': '1' }, body: '{}' })).status);
    assert.equal(cleared, 204);
    assert.deepEqual(await cookies(), [], 'clear leaves no Keynest cookie');

    // ADR-0021 in this mode: opening the activation link checks for a session, which leaves the five-minute bootstrap
    // cookie that the API's /auth routes refuse. Both account-creation requests must go out without it. The CI stack has
    // no mail server, so the proof is seeded by its digest, and the signup request gets the "no mail here" answer.
    stage = 'SIGN_UP_LINK';
    const newcomer = `csp-${randomUUID()}@example.invalid`, chosen = synthPassword('Cc7!');
    const link = remember(proof(newcomer, 'NEW_ACCOUNT'));
    await bootstrapRoom(1);
    await a.goto(ORIGIN + '/verify-email#purpose=NEW_ACCOUNT&token=' + link, { waitUntil: 'networkidle0' });
    await a.waitForSelector('#verification-password', { visible: true });
    assert.ok(await a.evaluate(value => !location.href.includes(value) && !document.body.textContent.includes(value)
      && !JSON.stringify([history.state, { ...sessionStorage }, { ...localStorage }]).includes(value), link), 'the link is not kept');
    assert.ok((await cookies()).some(entry => entry.name === BOOTSTRAP), 'the browser holds a leftover cookie');
    /** The one answer of an account-creation request, which the browser sent without any Keynest cookie. */
    const anonymous = async (path, send) => {
      const answer = a.waitForResponse(response => new URL(response.url()).pathname === path);
      await send();
      const status = (await answer).status();
      const sent = timeline.filter(entry => entry.path === path);
      assert.equal(sent.length, 1, 'sent once');
      assert.ok(!sent[0].keynestCookieSent, 'sent without a Keynest cookie');
      return status;
    };
    stage = 'SIGN_UP_ACTIVATE';
    await fillIn(a, '#verification-password', chosen);await fillIn(a, '#verification-confirmation', chosen);
    assert.equal(await anonymous('/api/v1/auth/registrations/activate', () => clickOn(a, '#verification-submit')), 204);
    await a.waitForSelector('#verification-password', { hidden: true });
    assert.ok(!(await cookies()).some(entry => entry.name === SESSION), 'activation signs nobody in');
    const first = await call('POST', '/api/v1/auth/login', { body: JSON.stringify({ email: newcomer, password: chosen }),
      headers: { 'Content-Type': 'application/json' } });
    assert.equal(first.status, 200, 'the new account signs in with the chosen password');
    remember(JSON.parse(first.text).token);
    stage = 'SIGN_UP_REQUEST';
    await clickOn(a, '.verification-links a[href*="auth=signup"]');
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#auth-email', `csp-${randomUUID()}@example.invalid`);
    assert.equal(await anonymous('/api/v1/auth/registrations/request', () => clickOn(a, '[role="dialog"] button[type="submit"]')),
      503, 'no mail server in CI');
    assert.ok((await cookies()).some(entry => entry.name === BOOTSTRAP), 'the leftover cookie was there all along');
    await a.goto(ORIGIN + '/', { waitUntil: 'networkidle0' });

    // #413 slice 8c: change the password and sign out every device from the Web, with two tabs signed in.
    stage = 'OWNER_PASSWORD';
    const replacement = synthPassword('Bb8!');
    await a.bringToFront();
    await bootstrapRoom(4);
    await clickOn(a, 'kn-public-header a[href*="auth=signin"]');
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', PASSWORD);
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    await a.waitForSelector('.shell.authenticated', { visible: true });
    await b.bringToFront();
    await bootstrapRoom(2);
    await b.goto(ORIGIN + '/vault', { waitUntil: 'networkidle0' });
    await b.waitForSelector('.shell.authenticated', { visible: true });
    const freshBearer = JSON.parse((await call('POST', '/api/v1/auth/login', { body: JSON.stringify({ email, password: PASSWORD }),
      headers: { 'Content-Type': 'application/json' } })).text).token;
    remember(freshBearer);
    await a.bringToFront();
    await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
    stage = 'OWNER_PASSWORD_OPEN';
    await clickOn(a, '#open-change-password');
    await a.waitForSelector('#change-current-password', { visible: true });
    await dialogSettled(a);
    stage = 'OWNER_PASSWORD_FILL';
    await fillIn(a, '#change-current-password', PASSWORD);
    await fillIn(a, '#change-new-password', replacement);
    await fillIn(a, '#change-confirm-password', replacement);
    stage = 'OWNER_PASSWORD_SUBMIT';
    const changeResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/browser/password');
    await clickOn(a, 'button[form="change-password-form"]');
    assert.equal((await changeResponse).status(), 200, 'cookie password change');
    stage = 'OWNER_PASSWORD_CLOSE';
    await a.waitForSelector('#change-current-password', { hidden: true });
    await a.waitForSelector('.shell.authenticated', { visible: true });
    stage = 'OWNER_PASSWORD';
    for (const entry of await cookies()) remember(entry.value);
    const oldBearer = await call('POST', '/api/v1/auth/me', { headers: { Authorization: 'Bearer ' + freshBearer } });
    assert.equal(oldBearer.status, 401, 'password change revokes bearer sessions');
    const oldLogin = await call('POST', '/api/v1/auth/login', { body: JSON.stringify({ email, password: PASSWORD }),
      headers: { 'Content-Type': 'application/json' } });
    assert.equal(oldLogin.status, 401, 'old password refused');
    // The other tab reconciles to the fresh session the change issued (one cookie per browser): a new in-app
    // navigation makes it send its in-memory CSRF value, which must be the fresh one.
    await b.bringToFront();
    await clickOn(b, 'nav a[href="/account"]');
    await b.waitForFunction(() => location.pathname === '/account');
    const reconciledList = b.waitForResponse(response => new URL(response.url()).pathname.startsWith('/api/v1/vault/')
      && response.request().method() !== 'OPTIONS');
    await clickOn(b, 'nav a[href="/vault"]');
    assert.equal((await reconciledList).status(), 200, 'other tab uses the fresh CSRF value');
    await b.waitForSelector('.vault-card mat-expansion-panel-header', { visible: true });

    stage = 'OWNER_LOGOUT_ALL';
    // #328: when tab B misses the sign-out, say which step it missed: the cross-tab notice, its reconcile request,
    // or the navigation after it. Only counts, status numbers and fixed words are kept.
    await b.evaluate(channel => {
      const seen = { signedOut: 0, signedIn: 0 };
      Object.defineProperty(window, '__knFixtureNotices', { value: seen });
      new BroadcastChannel(channel).onmessage = ({ data }) => {
        if (data === 'signed-out') seen.signedOut++;
        else if (data === 'signed-in') seen.signedIn++;
      };
    }, 'keynest.browser-session');
    const otherTabBootstraps = [];
    const watchOtherTab = response => {
      if (new URL(response.url()).pathname === '/api/v1/browser/bootstrap') otherTabBootstraps.push(response.status());
    };
    b.on('response', watchOtherTab);
    const newBearer = JSON.parse((await call('POST', '/api/v1/auth/login', { body: JSON.stringify({ email, password: replacement }),
      headers: { 'Content-Type': 'application/json' } })).text).token;
    remember(newBearer);
    await a.bringToFront();
    await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
    await clickOn(a, '#open-sign-out-devices');
    await a.waitForSelector('#sign-out-devices-password', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#sign-out-devices-password', replacement);
    const revokeResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/browser/logout-all');
    await clickOn(a, 'button[form="sign-out-devices-form"]');
    assert.equal((await revokeResponse).status(), 204, 'cookie logout-all');
    await a.waitForSelector('#home-heading', { visible: true });
    await b.bringToFront();
    try {
      await b.waitForSelector('#home-heading', { visible: true });
    } catch (missed) {
      const [notices, signedIn] = await b.evaluate(() => [window.__knFixtureNotices ?? { signedOut: -1, signedIn: -1 },
        document.querySelector('.shell.authenticated') !== null]).catch(() => [{ signedOut: -1, signedIn: -1 }, false]);
      const statuses = otherTabBootstraps.filter(Number.isInteger).slice(0, 4).join(' ') || 'none';
      trail = `tab B notices signed out ${Number(notices.signedOut)} signed in ${Number(notices.signedIn)}, `
        + `bootstraps ${otherTabBootstraps.length} status ${statuses}, still signed in ${signedIn === true}`;
      throw missed;
    } finally {
      b.off('response', watchOtherTab);
    }
    await a.bringToFront();
    assert.ok(!(await cookies()).some(entry => entry.name === SESSION), 'session cookie expired');
    const afterAll = await call('POST', '/api/v1/auth/me', { headers: { Authorization: 'Bearer ' + newBearer } });
    assert.equal(afterAll.status, 401, 'logout-all revokes bearer sessions');

    // ADR-0029 step 2: turn on two-step sign-in from the Account page over cookies, then sign in with a code
    // (one wrong code first) and with a recovery code. The key and the codes are remembered, so every later
    // storage, body and log check also proves they never leak.
    stage = 'TWO_STEP_SETUP';
    // The Chrome and Firefox runs share one database, so every row check is scoped to this run's own account.
    assert.match(email, /^csp-[0-9a-f-]+@example\.invalid$/, 'fixture email is safe to quote');
    const owned = `owner_id = (SELECT id FROM users WHERE email = '${email}')`;
    await a.bringToFront();
    await bootstrapRoom(4);
    await clickOn(a, 'kn-public-header a[href*="auth=signin"]');
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', replacement);
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    await a.waitForSelector('.shell.authenticated', { visible: true });
    await a.goto(ORIGIN + '/account', { waitUntil: 'networkidle0' });
    await clickOn(a, '#two-step-enable');
    await fillIn(a, '#two-step-password', replacement);
    const setupResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/account/second-factor/setup');
    await clickOn(a, '#two-step-sign-in form button[type="submit"]');
    assert.equal((await setupResponse).status(), 200, 'cookie setup started');
    await a.waitForSelector('svg.two-step-qr', { visible: true });
    const key = remember((await a.$eval('#two-step-secret', node => node.textContent ?? '')).replace(/\s/g, ''));
    const setupStep = totpStep();
    await fillIn(a, '#two-step-confirm-code', totp(key, setupStep));
    const confirmResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/account/second-factor/confirm');
    await clickOn(a, '#two-step-sign-in form button[type="submit"]');
    assert.equal((await confirmResponse).status(), 200, 'cookie setup confirmed');
    await a.waitForSelector('#two-step-recovery-codes', { visible: true });
    const recoveryCodes = await a.$$eval('#two-step-recovery-codes li', nodes => nodes.map(node => (node.textContent ?? '').trim()));
    assert.equal(recoveryCodes.length, 10, 'ten recovery codes shown once');
    for (const code of recoveryCodes) { remember(code);remember(code.replace(/-/g, '')); }
    await clickOn(a, '#two-step-saved');
    await clickOn(a, '#two-step-done');
    await a.waitForFunction(() => document.querySelector('#two-step-state')?.textContent?.startsWith('On.'), { timeout: 10000 });
    const afterSetup = await a.evaluate(() => JSON.stringify([{ ...sessionStorage }, { ...localStorage }]));
    noSecretIn(afterSetup, 'no authenticator key or recovery code in storage');
    await clickOn(a, '.session-controls button');
    await a.waitForSelector('#home-heading', { visible: true });

    stage = 'TWO_STEP_PASSWORD';
    // A code is accepted once per 30 s step, so wait for the step after the one that confirmed setup.
    while (totpStep() <= setupStep) await new Promise(done => setTimeout(done, 250));
    await bootstrapRoom(4);
    await clickOn(a, 'kn-public-header a[href*="auth=signin"]');
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', replacement);
    const passwordStep = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/browser/login');
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    const passwordAnswer = await passwordStep;
    assert.equal(passwordAnswer.status(), 200, 'password step answered');
    assert.equal(JSON.parse(await passwordAnswer.text()).secondFactorRequired, true, 'password step asks for a code');
    await a.waitForSelector('#auth-code', { visible: true });
    const halfway = await cookies();
    assert.ok(!halfway.some(entry => entry.name === SESSION), 'no session before the code');
    assert.ok(halfway.some(entry => entry.name === BOOTSTRAP), 'bootstrap kept for the code step');
    assert.equal(sql(`SELECT COUNT(*) FROM second_factor_challenges WHERE ${owned};`), '1', 'one open challenge');

    stage = 'TWO_STEP_WRONG_CODE';
    const now = totpStep();
    const valid = new Set([now - 1, now, now + 1].map(step => totp(key, step)));
    let wrong = 100000;
    while (valid.has(String(wrong))) wrong++;
    await fillIn(a, '#auth-code', String(wrong));
    const wrongResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/browser/login/second-factor');
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    assert.equal((await wrongResponse).status(), 401, 'a wrong code is refused');
    await a.waitForSelector('#auth-code', { visible: true });
    assert.ok(!(await cookies()).some(entry => entry.name === SESSION), 'no session after a wrong code');

    stage = 'TWO_STEP_CODE';
    const codeStepUsed = totpStep();
    await fillIn(a, '#auth-code', totp(key, codeStepUsed));
    const codeResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/browser/login/second-factor');
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    const codeAnswer = await codeResponse;
    assert.equal(codeAnswer.status(), 200, 'the right code signs in');
    assert.equal(codeAnswer.headers()['cache-control'], 'no-store');
    remember(JSON.parse(await codeAnswer.text()).csrf);
    await a.waitForSelector('.shell.authenticated', { visible: true });
    const signedIn = await cookies();
    assert.equal(signedIn.filter(entry => entry.name === SESSION).length, 1, 'one session cookie after the code');
    assert.ok(!signedIn.some(entry => entry.name === BOOTSTRAP), 'bootstrap consumed by the code step');
    assert.equal(sql(`SELECT COUNT(*) FROM second_factor_challenges WHERE ${owned};`), '0', 'challenge used up');
    for (const entry of signedIn) remember(entry.value);
    await clickOn(a, '.session-controls button');
    await a.waitForSelector('#home-heading', { visible: true });

    stage = 'TWO_STEP_RECOVERY';
    await bootstrapRoom(4);
    await clickOn(a, 'kn-public-header a[href*="auth=signin"]');
    await a.waitForSelector('#auth-email', { visible: true });
    await dialogSettled(a);
    await fillIn(a, '#auth-email', email);await fillIn(a, '#auth-password', replacement);
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    await clickOn(a, '#auth-code-switch');
    await fillIn(a, '#auth-code', recoveryCodes[0]);
    const recoveryResponse = a.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/browser/login/second-factor');
    await clickOn(a, '[role="dialog"] button[type="submit"]');
    assert.equal((await recoveryResponse).status(), 200, 'a recovery code signs in');
    await a.waitForSelector('.shell.authenticated', { visible: true });
    for (const entry of await cookies()) remember(entry.value);
    assert.equal(sql(`SELECT COUNT(*) FROM account_recovery_codes WHERE used_at IS NOT NULL AND ${owned};`), '1',
      'the recovery code is spent');
    const aiKeyStep = await savedAiKey(a, b, { profile, email, owned, replacement, key, codeStepUsed, bootstrapRoom, cookies });
    await clickOn(a, '.session-controls button');
    await a.waitForSelector('#home-heading', { visible: true });
    const agentStep = await agentConnection(a, { frames: `http://127.0.0.1:${hostile.address().port}`, timeline, email, owned,
      replacement, key, codeStepUsed: aiKeyStep, bootstrapRoom, cookies });
    await removeAiKey(a, { owned });
    await clickOn(a, '.session-controls button');
    await a.waitForSelector('#home-heading', { visible: true });

    stage = 'AI_KEY_DISK';
    assert.ok(!(await onDisk(profile, aiKey)), 'no AI key in the files of the browser');

    if (BROWSER === 'chrome') await passkeys(a, { email, owned, replacement, key, recoveryCodes, codeStepUsed: agentStep, secret, bootstrapRoom, cookies });

    stage = 'MAINTENANCE';
    const rows = Array.from({ length: 250 }, () => `('fixture-${randomBytes(28).toString('hex')}', 'fixture', `
      + `now() - interval '10 minutes', now() - interval '5 minutes')`);
    sql(`INSERT INTO browser_csrf_bootstraps (binding_digest, csrf_value, created_at, expires_at) VALUES ${rows.join(',')};`);
    const seen = [250];
    const started = Date.now();
    for (;;) {
      const count = Number(sql("SELECT COUNT(*) FROM browser_csrf_bootstraps WHERE binding_digest LIKE 'fixture-%';"));
      if (seen.at(-1) !== count) seen.push(count);
      if (count === 0) break;
      assert.ok(Date.now() - started < 30000, 'maintenance removed expired rows');
      await new Promise(done => setTimeout(done, 150));
    }
    assert.ok(seen.every((count, index) => index === 0 || seen[index - 1] - count <= 200),
      'at most 200 rows per maintenance batch');
    assert.ok(seen.length >= 3, 'more than one bounded batch was needed for 250 rows');

    stage = 'JSON';
    assert.ok(!shortSeen, 'every CSRF value long enough to search for');
    assert.ok(issuedCookies.size >= 3, 'cookies were observed at the front');
    for (const body of proxiedBodies) noSecretIn(body, 'no cookie credential in any API body', issuedCookies);

    stage = 'LOGS';
    noSecretIn(apiLogs(), 'no credential, CSRF value or secret in API logs');

    stage = 'AI_KEY_DISK_AFTER_CLOSE';
    await browser.close();
    browser = undefined;
    assert.ok(!(await onDisk(profile, aiKey)), 'no AI key in the files of the closed browser');
    return 'KEYNEST_BROWSER_SESSION_PASS';
  } catch (error) {
    // Read the counts while the page is still open; the outer handler prints them.
    counts = await Promise.race([diagnose(), new Promise(done => setTimeout(() => done(''), 2000))]).catch(() => '');
    throw error;
  } finally {
    if (browser) await browser.close().catch(() => {});
    front.close();hostile.close();
    await rm(profile, { recursive: true, force: true });
    await rm(scratch, { recursive: true, force: true });
  }
}

try {
  console.log(args.includes('--rollback') ? await rollback() : await main());
  process.exit(0);
} catch (error) {
  // Assertion messages are fixed strings, but other errors can carry values: report only categories.
  // Only a fixed message written in this file is printed; generated assertion messages can contain values.
  const first = String(error?.message ?? '').split('\n')[0];
  const fixed = error?.code === 'ERR_ASSERTION' && error.generatedMessage === false && /^[a-zA-Z0-9 _.,:/()-]{1,120}$/.test(first)
    ? first : '';
  fail(error?.name === 'TimeoutError' ? '_TIMEOUT' : error?.code === 'ERR_ASSERTION' ? '_ASSERTION' : '_OTHER',
    fixed || (typeof counts === 'string' && /^[A-Za-z0-9 ,/-]{1,640}$/.test(counts) ? counts : ''));
}
