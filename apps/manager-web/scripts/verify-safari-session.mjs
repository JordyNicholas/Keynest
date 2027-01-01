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
 * budget and the password prompt that lifts it; add an item; delete it, recover it from Recently deleted, delete it
 * again and delete it for good; two-step sign-in turned on, then a made-up AI provider key saved with a code, used and
 * removed (ADR-0041); a second tab that shares the session; sign-out in one tab ending the other; and that a bearer sent from the page is refused. Output is a stage name, plus on failure the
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
import { ORIGIN, eventually, front, nextCode, seed, webDriver } from './webdriver-fixture.mjs';

const DRIVER = process.env.KEYNEST_SAFARI_DRIVER ?? 'http://127.0.0.1:4444';
const SESSION = '__Host-keynest-session';
const PASSWORD = 'Synthetic Safari owner password!42';

assert.deepEqual(process.argv.slice(2), ['--disposable'], 'requires an explicitly disposable API');
for (const name of ['KEYNEST_SAFARI_CERT', 'KEYNEST_SAFARI_KEY', 'KEYNEST_SAFARI_API_LOG', 'KEYNEST_SAFARI_REVEAL_BUDGET'])
  assert.ok(process.env[name], `${name} is required`);
const budget = Number(process.env.KEYNEST_SAFARI_REVEAL_BUDGET);
assert.ok(Number.isInteger(budget) && budget >= 1 && budget <= 5, 'a small reveal budget keeps the run short');

let stage = 'START';
/** API paths and statuses the front forwarded, for failure reports (no bodies, headers or values). */
const forwarded = [];
const { command, elements, find, arrives, click, unfold, type, textOf, waitText, waitTextStarts, gone, path, keynestCookies, start, end,
  where } = webDriver(DRIVER, forwarded);

async function reveal(secret) {
  await click('.reveal-action');
  await waitText('output.secret', secret);
  await click('.reveal-action');
  await gone('output.secret');
}

async function main() {
  stage = 'FRONT';
  const server = await front(process.env.KEYNEST_SAFARI_CERT, process.env.KEYNEST_SAFARI_KEY, forwarded);
  try {
    stage = 'SEED';
    const email = `safari-${randomUUID()}@example.invalid`;
    const { secret } = await seed(process.env.KEYNEST_SAFARI_API_LOG, email, PASSWORD, 'Safari fixture');

    stage = 'LAUNCH';
    await start({ browserName: 'safari', unhandledPromptBehavior: 'ignore' });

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
    await arrives('.shell.authenticated');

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

    // ADR-0036 step 2: deleting moves the item to Recently deleted; recover it, delete it again, then delete it for good.
    stage = 'RECENTLY_DELETED_MOVE';
    const deleteItem = async () => {
      await click("//mat-expansion-panel-header[contains(., 'Safari-added item')]", 'xpath');
      // The delete asks with a native confirm. Click until it is open, without a retry dismissing it (prompts are
      // left alone for this session), then accept it.
      await eventually(async () => {
        if (await command('GET', '/alert/text').then(() => true, () => false)) return;
        await command('POST', `/element/${await find('button[aria-label="Delete item Safari-added item"]')}/click`, {});
      });
      await eventually(async () => command('POST', '/alert/accept', {}));
      await eventually(async () => assert.equal((await elements("//mat-panel-title[contains(., 'Safari-added item')]", 'xpath')).length, 0));
    };
    await deleteItem();
    stage = 'RECENTLY_DELETED_RECOVER';
    await click('a[href="/vault/recently-deleted"]');
    await click('button[aria-label="Recover Safari-added item"]');
    await gone('button[aria-label="Recover Safari-added item"]');
    await click('nav a[href="/vault"]');
    await eventually(async () => assert.ok((await elements("//mat-panel-title[contains(., 'Safari-added item')]", 'xpath')).length));
    stage = 'RECENTLY_DELETED_FOR_GOOD';
    await deleteItem();
    await click('a[href="/vault/recently-deleted"]');
    await click('button[aria-label="Delete Safari-added item for good"]');
    await type('#batch-delete-count', '1');
    await type('#batch-delete-account-password', PASSWORD);
    await click('[role="dialog"] button[type="submit"]');
    await gone('#batch-delete-count');
    await gone('button[aria-label="Delete Safari-added item for good"]');

    // ADR-0041: the runner's hosts file leads both AI providers' names back to the runner, where nothing listens on 443,
    // so no key leaves it: Keynest saves the key unchecked, and a use fails only once the key was read.
    stage = 'TWO_STEP';
    await command('POST', '/url', { url: ORIGIN + '/account' });
    await click('#two-step-enable');
    await type('#two-step-password', PASSWORD);
    await click('#two-step-sign-in form button[type="submit"]');
    const key = (await textOf('#two-step-secret')).replace(/\s/g, '');
    await type('#two-step-confirm-code', await nextCode(key));
    await click('#two-step-sign-in form button[type="submit"]');
    await find('#two-step-recovery-codes');
    await click('#two-step-saved');
    await click('#two-step-done');
    await waitTextStarts('#two-step-state', 'On.');

    stage = 'AI_KEY_SAVE';
    const aiKey = `AIza-fixture-${randomUUID()}`;
    const cookieBefore = (await keynestCookies()).find(entry => entry.name === SESSION).value;
    await unfold('#ai-settings details');
    await click('#saved-key-add');
    await type('#saved-key-value', aiKey);
    await click('#saved-key-save');
    await type('#confirm-ai-key-password', PASSWORD);
    await type('#confirm-ai-key-code', await nextCode(key));
    await click('button[form="confirm-ai-key-form"]');
    await find('#saved-keys-list');
    const cookieAfter = (await keynestCookies()).find(entry => entry.name === SESSION).value;
    assert.ok(cookieBefore !== cookieAfter, 'the confirmation replaced the session cookie');

    stage = 'AI_KEY_USE';
    await unfold('#ai-settings details + details');
    await find('kn-saved-key-note');
    assert.equal((await elements('#provider-key')).length, 0, 'no key field while the saved key is used');
    await click('kn-policy-explanation button[type="submit"]');
    await eventually(async () => assert.ok(forwarded.some(entry => entry.startsWith('POST /api/v1/ai/policy/explain 502')),
      'the saved key was used and the provider can not be reached'));
    assert.equal((await elements('#confirm-ai-key-code')).length, 0, 'saving already confirmed this session');

    stage = 'AI_KEY_REMOVE';
    await click('.saved-key-remove');
    await click('#saved-key-remove-confirm');
    await gone('#saved-keys-list');
    await find('#saved-key-add');
    const stored = await command('POST', '/execute/sync', { args: [],
      script: 'return JSON.stringify([Object.assign({}, sessionStorage), Object.assign({}, localStorage)]);' });
    assert.ok(!stored.includes(aiKey), 'no AI key in storage');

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
    await end();
    server.close();server.closeAllConnections?.();
  }
  return 'KEYNEST_SAFARI_SESSION_PASS';
}

let lastPage = '';

main().then(marker => console.log(marker), async failure => {
  // The failure's own message is the fixture's assertion text or a WebDriver error code, never page content.
  const reason = failure?.code === 'ERR_ASSERTION' || String(failure?.message).startsWith('webdriver ')
    ? String(failure.message).split('\n')[0].slice(0, 120) : failure?.name ?? 'error';
  console.log(`KEYNEST_SAFARI_SESSION_FAIL_${stage}`);
  console.log(`detail: ${reason}; page: ${lastPage}`);
  process.exitCode = 1;
});
