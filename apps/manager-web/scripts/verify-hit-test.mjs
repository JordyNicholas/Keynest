import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import puppeteer from 'puppeteer-core';
import { waitHitTestable, coveredAtCentre } from './hit-test.mjs';

/** Reproduce the #328 clip-reveal hazard in Chrome and prove the hit-test wait avoids it. No app or user data. */
export async function verifyHitTest() {
  const profile = await mkdtemp(join(tmpdir(), 'keynest-hit-test-probe-'));
  let browser;
  try {
    browser = await puppeteer.launch({
      ...(process.env.CHROME_BIN ? { executablePath: process.env.CHROME_BIN } : { channel: 'chrome' }),
      headless: true, pipe: true, dumpio: false, userDataDir: profile,
      args: ['--no-sandbox', '--disable-dev-shm-usage', '--disable-background-networking'],
    });
    const page = await browser.newPage();page.setDefaultTimeout(5000);
    const track = () => page.evaluate(() => {
      window.__acted = false;
      document.querySelector('button').addEventListener('click', event => { window.__acted ||= event.isTrusted; });
    });
    // Ungated: a stable, partly revealed button whose centre is clipped passes Puppeteer's visible/enabled/stable
    // checks, and the click at its centre misses it. Deterministic: nothing moves.
    await page.setContent(`<div style="overflow: clip; height: 160px"><button type="button"
      style="margin-top: 150px; height: 40px">Act</button></div><p>Below</p>`);
    await track();
    assert.equal(await coveredAtCentre(page, 'button'), true, 'centre is clipped');
    await page.locator('button').click();
    assert.equal(await page.evaluate(() => window.__acted), false, 'ungated click lands on the clip (the #328 hazard)');
    // Gated: the clip grows like the app's disclosures; the click is sent only once the centre is reachable.
    await page.setContent(`<style>.clip { overflow: clip; height: 0; transition: height 600ms linear; }
      .clip.open { height: 220px; } button { margin-top: 150px; height: 40px; }</style>
      <div class="clip"><button type="button">Act</button></div><p>Below</p>`);
    await track();
    await page.evaluate(() => {
      document.querySelector('.clip').getBoundingClientRect();
      document.querySelector('.clip').classList.add('open');
    });
    await waitHitTestable(page, 'button');
    await page.locator('button').click();
    assert.equal(await page.evaluate(() => window.__acted), true, 'hit-test-gated click reaches the button');
    await page.setContent('<div style="position:relative"><button type="button">Covered</button>'
      + '<div style="position:absolute;inset:0"></div></div>');
    await assert.rejects(waitHitTestable(page, 'button'), 'a permanently covered element times out');
    await page.close();
    console.log('Hit-test click gating verified');
  } finally {
    await browser?.close();
    await rm(profile, { recursive: true, force: true });
  }
}
