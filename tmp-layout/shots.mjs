// Temporary: pictures of the breach page with a made-up API. Not for merging.
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { existsSync, readFileSync } from 'node:fs';
import { join, extname } from 'node:path';
import puppeteer from '../apps/manager-web/node_modules/puppeteer-core/lib/puppeteer/puppeteer-core.js';
const [root, bin] = process.argv.slice(2);
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' };
const notice = JSON.parse(readFileSync('tmp-layout/notice.json', 'utf8'));
const info = (company) => ({ company, training: `On the free tier, ${company} may use what you send to improve its products.`, keeps: 'It keeps what you send for up to 55 days.', place: 'It may be handled in any country.', terms: 'https://terms.example/ai', checkedOn: '2026-12-31' });
const id = (n) => `00000000-0000-0000-0000-00000000000${n}`;
const report = (b) => ({ searched: b, affected: b.companies.includes('Nowhere') ? [] : [
  { id: id(1), label: 'Fernhollow', username: 'marina.duarte@example.net', kind: 'login', match: 'SITE', status: 'CHANGE', lastChangedAt: null, addedAt: '2025-02-01T12:00:00Z', changePasswordUrl: 'https://fernhollow.example/.well-known/change-password',
    sharedWith: [{ id: id(2), label: 'Garden forum', changePasswordUrl: 'https://garden.example/.well-known/change-password' }, { id: id(3), label: 'Library card with a rather long name for a phone', changePasswordUrl: null }] },
  { id: id(4), label: 'Fernhollow recovery codes', kind: 'recovery-codes', match: 'SITE', status: 'CHANGE', lastChangedAt: null, addedAt: '2025-02-01T12:00:00Z', sharedWith: [] },
  { id: id(5), label: 'Fernhollow shop account', username: 'marina', kind: 'login', match: 'NAME', status: 'CHANGED_SINCE', lastChangedAt: '2026-06-07T12:00:00Z', addedAt: '2024-01-02T12:00:00Z', sharedWith: [] }],
  uncheckedCount: 1, notComparedCount: 0 });
const posts = [];
let offered = true;
const api = (path, body) => ({
  '/auth/me': { email: 'owner@example.test' },
  '/account/password-policy': { id: 'keynest.default.v1', rules: {}, aiBreachHelper: offered, aiProviders: offered ? [
    { id: 'gemini', name: 'Google Gemini', model: 'gemini-3.5-flash-lite', tried: true, notice: info('Google') },
    { id: 'mistral', name: 'Mistral', model: 'mistral-small', tried: false, notice: info('Mistral') }] : undefined },
  '/ai/breach/clean': notice.cleaned,
  '/ai/breach/read': { sent: true, found: true, sites: [], companies: ['Fernhollow'], lastDay: '2026-03-19', precision: 'DAY', exposed: { passwords: 'EXPOSED', paymentDetails: 'NOT_EXPOSED', idNumbers: 'NOT_SAID', contactDetails: 'EXPOSED' } },
  '/vault/breach-check': body?.companies && report(body),
})[path];
const server = createServer(async (req, res) => {
  const path = new URL(req.url, 'http://x').pathname;
  if (path.startsWith('/api/v1/')) {
    let raw = '';
    for await (const chunk of req) raw += chunk;
    if (req.method === 'POST') posts.push([path.slice(7), raw ? JSON.parse(raw) : null]);
    const body = api(path.slice(7), raw ? JSON.parse(raw) : null);
    res.writeHead(body ? 200 : 404, { 'content-type': 'application/json' });
    return res.end(JSON.stringify(body ?? { error: 'none' }));
  }
  const file = join(root, path);
  const target = extname(path) && existsSync(file) ? file : join(root, 'index.html');
  res.writeHead(200, { 'content-type': types[extname(target)] ?? 'application/octet-stream' });
  res.end(await readFile(target));
}).listen(4300, '127.0.0.1');
await mkdir('shots', { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const browser = await puppeteer.launch({ executablePath: bin, args: ['--no-sandbox'] });
for (const theme of ['dark', 'light']) for (const [size, width] of [['wide', 1100], ['phone', 390]]) {
  offered = true;
  const page = await browser.newPage();
  page.on('pageerror', (e) => console.log('PAGE ERROR', e.message));
  page.on('console', (m) => { if (['error', 'warn'].includes(m.type())) console.log('CONSOLE', m.text().slice(0, 300)); });
  await page.setViewport({ width, height: 900, deviceScaleFactor: 1 });
  await page.goto('http://localhost:4300/robots.html');
  await page.evaluate(() => sessionStorage.setItem('keynest.token', 'synthetic-session'));
  const open = async () => {
    await page.goto('http://localhost:4300/breach', { waitUntil: 'networkidle0' });
    await page.evaluate((t) => { document.documentElement.dataset.theme = t; }, theme);
    await sleep(500);
  };
  const shot = async (label) => {
    await sleep(500);
    const facts = await page.evaluate(() => {
      const doc = document.documentElement;
      const small = [...document.querySelectorAll('kn-breach-check button, kn-breach-check a, kn-breach-check input, kn-breach-check select')].filter((e) => e.checkVisibility())
        .map((e) => [e.tagName, (e.textContent || e.name || '').trim().slice(0, 30), Math.round(e.getBoundingClientRect().width), Math.round(e.getBoundingClientRect().height)].join(' '));
      const clipped = [...document.querySelectorAll('kn-breach-check *')].filter((e) => e.scrollWidth > e.clientWidth + 1 && getComputedStyle(e).display !== 'inline' && !e.classList.contains('kn-sr-only')).map((e) => e.tagName + '.' + e.className);
      return { overflow: doc.scrollWidth - doc.clientWidth, focus: document.activeElement.id || document.activeElement.tagName, small, clipped };
    });
    console.log('FACTS', theme, size, label, JSON.stringify(facts));
    await page.screenshot({ path: `shots/${theme}-${size}-${label}.webp`, type: 'webp', quality: 55, fullPage: true });
  };
  await open();
  await shot('1-empty');
  await page.evaluate((t) => { document.querySelector('#breach-paste').value = t; }, notice.pasted);
  await page.click('#breach-clean');
  await page.waitForSelector('#breach-send');
  await page.select('select[name=aiProvider]', 'mistral');
  console.log('BOX', theme, size, await page.$eval('#breach-send', (e) => JSON.stringify([e.selectionStart, e.scrollTop, e.clientHeight, e.scrollHeight])));
  await shot('2-preview');
  await page.type('input[name=aiKey]', 'synthetic-key');
  const box = await page.$eval('#breach-send', (e) => e.value);
  await page.click('#breach-read');
  await page.waitForSelector('.from-email');
  const sent = posts.filter(([path]) => path === '/ai/breach/read').at(-1)[1];
  console.log('SENT EQUALS PREVIEW', theme, size, sent.text === box && box === notice.cleaned.text, 'fields', Object.keys(sent).join());
  await shot('3-filled');
  await page.click('#breach-search button[type=submit]');
  await page.waitForSelector('#breach-result');
  await shot('4-results');
  offered = false;
  await open();
  await shot('5-no-ai');
  await page.type('input[name=companies]', 'Nowhere');
  await page.click('#breach-search button[type=submit]');
  await page.waitForSelector('#breach-result');
  await shot('6-none');
  await page.close();
}
await browser.close();
server.close();
