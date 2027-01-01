import assert from 'node:assert/strict';
import { randomBytes, randomUUID, createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

// Browser-only authority fixture, not mailbox receipt. Raw proofs stay in this process/page, never SQL or logs.
export function proof(email, purpose, session) {
  const token = randomBytes(32).toString('base64url');
  const args = [fileURLToPath(new URL('../../../scripts/disposable_verification.py', import.meta.url)), '--disposable',
    '--email', email, '--digest', createHash('sha256').update(token).digest('hex'), '--purpose', purpose];
  if (session) args.push('--session-digest', createHash('sha256').update(session).digest('hex'));
  execFileSync('python3', args, { stdio: 'ignore', timeout: 20000 });return token;
}
async function landing(page, url, purpose, token) {
  let privateRequest = false, externalResource = false;
  const observe = request => {
    // Chrome diagnostics retain navigation fragments; HTTP request targets never include them.
    const target = new URL(request.url());target.hash = '';
    if (target.href.includes(token) || (request.headers().referer ?? '').includes(token)) privateRequest = true;
    if (['font', 'stylesheet', 'script'].includes(request.resourceType()) && new URL(request.url()).origin !== new URL(url).origin) externalResource = true;
  };
  page.on('request', observe);
  try {
    const response = await page.goto(url + 'verify-email#purpose=' + purpose + '&token=' + token, { waitUntil: 'networkidle0' });
    if (response) assert.equal(response.headers()['cache-control'], 'no-store');
    assert.ok(!privateRequest && !externalResource);
  } finally { page.off('request', observe); }
  await page.waitForSelector('#verify-heading', { visible: true });
  assert.ok(await page.evaluate(value => !location.hash && !location.search && !location.href.includes(value)
    && !JSON.stringify(history.state).includes(value) && !document.body.textContent.includes(value) && !Object.values(sessionStorage).some(item => item.includes(value))
    && !Object.values(localStorage).some(item => item.includes(value)), token));
}
export async function signupLifecycle(page, url, stage) {
  stage('SIGNUP_MAIL_UNAVAILABLE');
  await page.goto(url + '?auth=signup', { waitUntil: 'networkidle0' });
  await page.waitForSelector('#auth-email', { visible: true });
  assert.ok(await page.evaluate(() => !document.querySelector('#auth-password')));
  const email = `csp-${randomUUID()}@example.invalid`, password = 'Chosen synthetic signup password!42';
  await page.locator('#auth-email').fill(email);
  const unavailable = page.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/auth/registrations/request');
  await page.locator('[role="dialog"] button[type="submit"]').click();assert.equal((await unavailable).status(), 503);
  stage('SIGNUP_FRAGMENT');
  const token = proof(email, 'NEW_ACCOUNT');
  let submissions = 0;
  const observe = request => { if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/v1/auth/registrations/activate') submissions++; };
  page.on('request', observe);
  try {
    await landing(page, url, 'NEW_ACCOUNT', token);assert.equal(submissions, 0);
    assert.ok(await page.evaluate(() => !sessionStorage.getItem('keynest.token')));
    stage('SIGNUP_MOBILE_KEYBOARD');
    await page.setViewport({ width: 390, height: 844 });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth
      && document.querySelector('label[for="verification-password"]') && document.querySelector('label[for="verification-confirmation"]')));
    await page.locator('button[aria-controls~="verification-password"]').click();
    await page.waitForFunction(() => document.querySelector('#verification-password')?.type === 'text');
    await page.keyboard.press('Space');
    await page.waitForFunction(() => document.querySelector('#verification-password')?.type === 'password');
    await page.setViewport({ width: 1280, height: 900 });
    stage('SIGNUP_EXPLICIT_ACTIVATION');
    await page.locator('#verification-password').fill(password);await page.locator('#verification-confirmation').fill(password);
    const result = page.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/auth/registrations/activate');
    await page.locator('#verification-submit').click();assert.equal((await result).status(), 204);
    stage('SIGNUP_ACTIVATION_COUNT');
    await page.waitForSelector('#verification-notice', { visible: true });assert.equal(submissions, 1);
    stage('SIGNUP_ACTIVATION_NO_SESSION');
    assert.ok(await page.evaluate(() => !sessionStorage.getItem('keynest.token') && !document.querySelector('#verification-password')));
    stage('SIGNUP_REPLAY');await landing(page, url, 'NEW_ACCOUNT', token);
    await page.locator('#verification-password').fill('Different synthetic password!42');
    await page.locator('#verification-confirmation').fill('Different synthetic password!42');
    const replay = page.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/auth/registrations/activate');
    await page.locator('#verification-submit').click();assert.equal((await replay).status(), 400);
    stage('SIGNUP_ORDINARY_SIGNIN');await page.goto(url + '?auth=signin', { waitUntil: 'networkidle0' });
    await page.locator('#auth-email').fill(email);await page.locator('#auth-password').fill(password);
    await page.locator('[role="dialog"] button[type="submit"]').click();await page.waitForSelector('.shell.authenticated', { visible: true });
    await page.locator('.session-controls button').click();await page.waitForSelector('#home-heading', { visible: true });
  } finally { page.off('request', observe); }
}
export async function ownerVerificationLifecycle(page, url, email, password, stage) {
  stage('OWNER_VERIFICATION_REQUEST');await page.goto(url + 'account', { waitUntil: 'networkidle0' });
  await page.waitForSelector('#request-email-verification', { visible: true });await page.locator('#request-email-verification').click();
  await page.waitForSelector('#owner-verification-form input', { visible: true });await page.locator('#owner-verification-form input').fill(password);
  const request = page.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/account/email-verification/request');
  await page.locator('button[form="owner-verification-form"]').click();assert.equal((await request).status(), 503);
  const session = await page.evaluate(() => sessionStorage.getItem('keynest.token'));
  const token = proof(email, 'EXISTING_OWNER', session);
  stage('OWNER_VERIFICATION_CONFIRM');await landing(page, url, 'EXISTING_OWNER', token);
  const result = page.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/account/email-verification/confirm');
  await page.locator('#verification-submit').click();assert.equal((await result).status(), 204);
  await page.waitForSelector('#verification-notice', { visible: true });
  await page.goto(url + 'account', { waitUntil: 'networkidle0' });
  await page.waitForSelector('#auth-heading', { visible: true });
  assert.ok(await page.evaluate(() => !document.querySelector('#email-verification-pending')));
  assert.ok(await page.evaluate(value => sessionStorage.getItem('keynest.token') === value, session));
}
