import assert from 'node:assert/strict';
import { waitHitTestable } from './hit-test.mjs';

// ADR-0028 step 2: the Overview's Password health card on the synthetic account the Vault lifecycle left behind.
// Retains fixed categories and counts only; never a response body, label or password.
export async function healthLifecycle(page, stage) {
  stage('HEALTH_NAV');
  await page.locator('nav a[href="/overview"]').click();
  stage('HEALTH_CARD');
  await waitHitTestable(page, 'button.health-check');
  const isHealth = request => request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/vault/health');
  let requests = 0;
  const count = request => { if (isHealth(request)) requests++; };
  page.on('request', count);
  try {
    stage('HEALTH_CHECK');
    const [reply] = await Promise.all([page.waitForResponse(response => isHealth(response.request()), { timeout: 30000 }),
      page.locator('button.health-check').click()]);
    if (!reply.ok()) stage('HEALTH_CHECK' + (reply.status() === 429 ? '_RATE_LIMIT' : reply.status() >= 500 ? '_SERVER_FAILURE' : '_HTTP_FAILURE'));
    assert.ok(reply.ok());
    assert.equal(reply.headers()['cache-control'], 'no-store');
    stage('HEALTH_JSON');
    const report = await reply.json();
    // The Vault lifecycle leaves one restored item with a strong password, no expiry and a new rotation date.
    assert.ok(report.checkedCount === 1 && report.attentionCount === 0 && report.unchecked.length === 0);
    stage('HEALTH_RENDER');
    await page.waitForFunction(() => document.querySelector('kn-password-health [role="status"]')?.textContent.includes('No checked item needs attention.'));
    assert.equal(await page.$('output.secret'), null);
    assert.equal(requests, 1);
    stage('HEALTH_CSP');
    assert.ok(await page.evaluate(() => window.__fixtureViolations.length === 0));
    stage('HEALTH_LEAVE');
    await page.locator('nav a[href="/vault"]').click();
    await page.waitForFunction(() => !document.querySelector('kn-password-health'));
    // Coming back shows the button again, with no result and no new check: the result went with the page.
    stage('HEALTH_RETURN');
    await page.locator('nav a[href="/overview"]').click();
    await waitHitTestable(page, 'button.health-check');
    assert.ok(await page.$eval('kn-password-health', node => !node.querySelector('[data-finding], [role="status"]')
      && node.querySelector('button.health-check').textContent.includes('Check my passwords')));
    assert.equal(requests, 1);
  } finally {
    page.off('request', count);
  }
  await page.locator('nav a[href="/vault"]').click();
  await page.waitForFunction(() => !document.querySelector('kn-password-health'));
}
