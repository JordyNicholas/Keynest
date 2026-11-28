import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import puppeteer from 'puppeteer-core';
import { startRotationDiagnostics, rotationDiagnosticOutcome, stopRotationDiagnostics } from './rotation-diagnostics.mjs';

/** Exercise the observation boundary in Chrome, without an application/API or real user data. */
export async function verifyRotationDiagnostics() {
  const profile = await mkdtemp(join(tmpdir(), 'keynest-rotation-probe-'));
  let browser;
  try {
    browser = await puppeteer.launch({
      ...(process.env.CHROME_BIN ? { executablePath: process.env.CHROME_BIN } : { channel: 'chrome' }),
      headless: true, pipe: true, dumpio: false, userDataDir: profile,
      args: ['--no-sandbox', '--disable-dev-shm-usage', '--disable-background-networking'],
    });
    const page = await browser.newPage();page.setDefaultTimeout(5000);
    await page.setContent(`<kn-vault-update-page><kn-inline-error></kn-inline-error>
      <form id="rotation-form"><input id="rotation-password" type="password"></form>
      <details class="rotation-generator" open><summary>Options</summary><div class="generator-content">
        <div class="row"><button type="button">Generate replacement</button></div>
      </div></details></kn-vault-update-page>`);
    await startRotationDiagnostics(page);
    assert.equal(await rotationDiagnosticOutcome(page), 'ACTION_NOT_OBSERVED');
    await page.evaluate(() => document.querySelector('details button').click());
    assert.equal(await rotationDiagnosticOutcome(page), 'ACTION_NOT_OBSERVED');
    await page.locator('details button').click();
    assert.equal(await rotationDiagnosticOutcome(page), 'ACTION_WITHOUT_VALUE');
    await page.evaluate(() => { document.querySelector('#rotation-password').value = 'x'.repeat(7); });
    assert.equal(await rotationDiagnosticOutcome(page), 'UNEXPECTED_VALUE_LENGTH');
    await page.evaluate(() => { document.querySelector('#rotation-password').value = 'x'.repeat(20); });
    assert.equal(await rotationDiagnosticOutcome(page), 'EXPECTED_VALUE_OBSERVED_AFTER_TIMEOUT');
    await page.evaluate(() => {
      document.querySelector('#rotation-password').value = '';
      const error = document.createElement('div');error.setAttribute('role', 'alert');
      error.textContent = 'Private synthetic diagnostic control';
      document.querySelector('kn-inline-error').append(error);
    });
    await page.waitForFunction(() => window.__fixtureRotationDiagnostics?.flags.errorObserved === true);
    await page.evaluate(() => document.querySelector('[role="alert"]').remove());
    assert.equal(await rotationDiagnosticOutcome(page), 'LOCAL_ERROR_OBSERVED');
    await stopRotationDiagnostics(page);
    assert.ok(await page.evaluate(() => !('__fixtureRotationDiagnostics' in window)));
    await startRotationDiagnostics(page);
    await page.evaluate(() => { document.querySelector('details').open = false; });
    assert.equal(await rotationDiagnosticOutcome(page), 'GENERATOR_CLOSED');
    await page.evaluate(() => document.querySelector('#rotation-password').remove());
    assert.equal(await rotationDiagnosticOutcome(page), 'INPUT_MISSING');
    await page.evaluate(() => document.querySelector('#rotation-form').remove());
    assert.equal(await rotationDiagnosticOutcome(page), 'ROUTE_MISSING');
    await stopRotationDiagnostics(page);
    console.log('Rotation diagnostic Chrome controls passed: trusted action, transient error, bounded flags and cleanup');
  } catch {
    throw new Error('Rotation diagnostic Chrome controls failed (payload omitted)');
  } finally {
    if (browser) await browser.close().catch(() => {});
    await rm(profile, { recursive: true, force: true });
  }
}
