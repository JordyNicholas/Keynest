/**
 * Real Firefox check of passkeys in Manager Web (ADR-0034 build step 3).
 *
 * Disposable CI only. The shared TLS front at https://localhost:8443 serves the same-origin Web build and forwards
 * /api/v1 to a disposable API (in-memory H2, browser origin set, reveal budget lowered). Firefox is driven through
 * geckodriver with plain W3C WebDriver calls, and the WebDriver WebAuthn extension commands add a virtual
 * authenticator, which Puppeteer's WebDriver BiDi connection to Firefox does not offer.
 *
 * Steps: two-step sign-in is turned on for the seeded owner through the API; Firefox signs in with a code, adds a
 * passkey on the Account page, turns Passkey required on, signs in again with the passkey (no code field shown),
 * unlocks reveals with it, turns the switch off with it and removes it. Output is a stage name, plus on failure what
 * webdriver-fixture.mjs reports: never cookie values, tokens, codes, response bodies or credentials.
 *
 * Usage: node scripts/verify-firefox-passkeys.mjs --disposable
 * Environment: KEYNEST_FIREFOX_CERT, KEYNEST_FIREFOX_KEY (PEM paths), KEYNEST_FIREFOX_API_LOG (API log path, for the
 * one-time setup token), KEYNEST_FIREFOX_REVEAL_BUDGET (the API's KEYNEST_BROWSER_REVEAL_BUDGET), optional
 * KEYNEST_FIREFOX_DRIVER (default http://127.0.0.1:4444) and FIREFOX_BIN.
 */
import assert from 'node:assert/strict';
import { createHmac, randomUUID } from 'node:crypto';
import { ORIGIN, front, json, pause, seed, webDriver } from './webdriver-fixture.mjs';

const DRIVER = process.env.KEYNEST_FIREFOX_DRIVER ?? 'http://127.0.0.1:4444';
const PASSWORD = 'Synthetic Firefox owner password!42';

assert.deepEqual(process.argv.slice(2), ['--disposable'], 'requires an explicitly disposable API');
for (const name of ['KEYNEST_FIREFOX_CERT', 'KEYNEST_FIREFOX_KEY', 'KEYNEST_FIREFOX_API_LOG', 'KEYNEST_FIREFOX_REVEAL_BUDGET'])
  assert.ok(process.env[name], `${name} is required`);
const budget = Number(process.env.KEYNEST_FIREFOX_REVEAL_BUDGET);
assert.ok(Number.isInteger(budget) && budget >= 1 && budget <= 5, 'a small reveal budget keeps the run short');

let stage = 'START';
/** API paths and statuses the front forwarded, for failure reports (no bodies, headers or values). */
const forwarded = [];
const { command, elements, find, click, type, waitText, waitTextStarts, gone, start, end, where } =
  webDriver(DRIVER, forwarded);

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
async function nextCode(key) {
  while (totpStep() <= lastStep) await pause(250);
  lastStep = totpStep();
  return totp(key, lastStep);
}

async function signInWithPassword(email) {
  await command('POST', '/url', { url: ORIGIN + '/' });
  await click('kn-public-header a[href*="auth=signin"]');
  await type('#auth-email', email);
  await type('#auth-password', PASSWORD);
  await click('[role="dialog"] button[type="submit"]');
}
async function signOut() {
  await click("//button[normalize-space()='Sign out']", 'xpath');
  await find('#home-heading');
}

async function main() {
  stage = 'FRONT';
  const server = await front(process.env.KEYNEST_FIREFOX_CERT, process.env.KEYNEST_FIREFOX_KEY, forwarded);
  let authenticator;
  try {
    stage = 'SEED';
    const email = `firefox-${randomUUID()}@example.invalid`;
    const { bearer, secret } = await seed(process.env.KEYNEST_FIREFOX_API_LOG, email, PASSWORD, 'Firefox fixture');

    stage = 'SEED_TWO_STEP';
    const setup = await json('POST', '/api/v1/account/second-factor/setup', { password: PASSWORD }, bearer);
    assert.equal(setup.status, 200, 'two-step setup started');
    const key = (await setup.json()).secret;
    const confirmed = await json('POST', '/api/v1/account/second-factor/confirm', { code: await nextCode(key) }, bearer);
    assert.equal(confirmed.status, 200, 'two-step setup confirmed');
    const { recoveryCodes } = await confirmed.json();
    assert.ok(Array.isArray(recoveryCodes) && recoveryCodes.length === 10, 'recovery codes issued');

    stage = 'LAUNCH';
    await start({ browserName: 'firefox', acceptInsecureCerts: true, 'moz:firefoxOptions': {
      ...(process.env.FIREFOX_BIN ? { binary: process.env.FIREFOX_BIN } : {}), args: ['-headless'],
      // The workflow has this Firefox trust the front's one-day certificate; the override pref is a second guard. The
      // WebDriver virtual authenticator answers through Firefox's test token, and no USB key is waited for.
      prefs: { 'security.webauthn.allow_with_certificate_override': true, 'network.dns.disableIPv6': true,
        'security.webauth.webauthn_enable_softtoken': true, 'security.webauth.webauthn_enable_usbtoken': false } } });

    stage = 'AUTHENTICATOR';
    authenticator = await command('POST', '/webauthn/authenticator', { protocol: 'ctap2', transport: 'internal',
      hasResidentKey: true, hasUserVerification: true, isUserConsenting: true, isUserVerified: true });
    assert.ok(typeof authenticator === 'string' && authenticator, 'virtual authenticator added');

    stage = 'SIGN_IN_CODE';
    await signInWithPassword(email);
    await type('#auth-code', await nextCode(key));
    await click('[role="dialog"] button[type="submit"]');
    await find('.shell.authenticated');

    stage = 'PASSKEY_ADD';
    await command('POST', '/url', { url: ORIGIN + '/account' });
    await find('#passkeys-none');
    await click('#passkeys-add');
    await type('#passkey-name', 'Firefox passkey');
    await type('#passkey-password', PASSWORD);
    await type('#passkey-code', await nextCode(key));
    await click('#passkey-add-submit');
    await find("//ul[@id='passkeys-list']//strong[normalize-space()='Firefox passkey']", 'xpath');
    const stored = await command('GET', `/webauthn/authenticator/${authenticator}/credentials`);
    assert.equal(stored.length, 1, 'the authenticator holds the passkey');

    stage = 'PASSKEY_REQUIRED_ON';
    await click('#passkey-required-on');
    await type('#passkey-password', PASSWORD);
    await click('#passkey-required-on-submit');
    await waitTextStarts('#passkey-required-state', 'On.');
    await signOut();

    stage = 'PASSKEY_SIGN_IN';
    await signInWithPassword(email);
    await find('#auth-passkey');
    assert.equal((await elements('#auth-code')).length, 0, 'no code field while Passkey required is on');
    await click('#auth-passkey');
    await find('.shell.authenticated');

    stage = 'PASSKEY_UNLOCK';
    await click('nav a[href="/vault"]');
    await click('.vault-card mat-expansion-panel-header');
    for (let count = 0; count < budget; count++) {
      await click('.reveal-action');await waitText('output.secret', secret);
      await click('.reveal-action');await gone('output.secret');
    }
    await click('.reveal-action');
    await type('#unlock-reveals-password', PASSWORD);
    await click('#unlock-reveals-passkey');
    await gone('#unlock-reveals-password');
    await waitText('output.secret', secret);
    await click('.reveal-action');await gone('output.secret');

    stage = 'PASSKEY_REMOVE';
    await command('POST', '/url', { url: ORIGIN + '/account' });
    await click('#passkey-required-off');
    await type('#passkey-password', PASSWORD);
    await click('#passkey-required-off-submit');
    await waitTextStarts('#passkey-required-state', 'Off.');
    await click('.passkey-remove');
    await type('#passkey-password', PASSWORD);
    await click('#passkey-remove-submit');
    await find('#passkeys-none');
    await signOut();

    stage = 'RECOVERY_CODE';
    // With the passkey gone, a recovery code still finishes sign-in.
    await signInWithPassword(email);
    await click('#auth-code-switch');
    await type('#auth-code', recoveryCodes[0]);
    await click('[role="dialog"] button[type="submit"]');
    await find('.shell.authenticated');
  } catch (failure) {
    lastPage = await where();
    throw failure;
  } finally {
    if (authenticator) await command('DELETE', `/webauthn/authenticator/${authenticator}`).catch(() => {});
    await end();
    server.close();server.closeAllConnections?.();
  }
  return 'KEYNEST_FIREFOX_PASSKEYS_PASS';
}

let lastPage = '';

main().then(marker => console.log(marker), async failure => {
  // The failure's own message is the fixture's assertion text or a WebDriver error code, never page content.
  const reason = failure?.code === 'ERR_ASSERTION' || String(failure?.message).startsWith('webdriver ')
    ? String(failure.message).split('\n')[0].slice(0, 120) : failure?.name ?? 'error';
  console.log(`KEYNEST_FIREFOX_PASSKEYS_FAIL_${stage}`);
  console.log(`detail: ${reason}; page: ${lastPage}`);
  process.exitCode = 1;
});
