// Temporary: pictures of the site rules section with a synthetic API. Not for merging.
import { createServer } from 'node:http';
import { readFile, mkdir } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { join, extname } from 'node:path';
import puppeteer from '../apps/manager-web/node_modules/puppeteer-core/lib/puppeteer/puppeteer-core.js';
const [variant, root, bin] = process.argv.slice(2);
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' };
const rules = { minLength: 16, maxLength: 128, minCategories: 3, requireLower: true, requireUpper: true, requireDigit: true,
  requireSymbol: true, excludeAmbiguous: true, forbidWhitespace: true, forbidUsernameSubstring: true, bannedSubstrings: ['password'], bannedRegexes: [], maxAgeDays: 90 };
const site = { ...rules, minLength: 8, maxLength: 20, minCategories: 0, requireUpper: false, requireSymbol: false, excludeAmbiguous: false };
const policy = { id: 'keynest.default.v1', rules };
const text = 'minlength: 8; maxlength: 20; required: lower; required: digit; allowed: ascii-printable;';
let offered = true;
const api = (path, body) => ({
  '/auth/me': { email: 'owner@example.test' },
  '/account/password-policy': { ...policy, aiRulesSuggest: offered, aiProviders: offered ? [{ id: 'gemini', name: 'Google Gemini' }] : undefined },
  '/tools/policy': policy,
  '/ai/rules/suggest': { found: true, rules: text, converted: { rules: site, siteRules: text, notCarried: [], policyFile: null, notes: [], fromAccount: [], notKept: ['minLength'], accountProblems: [] } },
  '/vault/site-rules': { host: 'shop.example', site: null, status: body?.itemRules ? 'ITEM_RULES' : 'NOT_LISTED', policy: body?.itemRules ? { id: 'keynest.page.0123456789abcdef0123456789abcdef', rules: site } : policy, accountPolicy: policy, notKept: body?.itemRules ? ['minLength'] : [], changePasswordUrl: null },
})[path];
const server = createServer(async (req, res) => {
  const path = new URL(req.url, 'http://x').pathname;
  if (path.startsWith('/api/v1/')) {
    let raw = '';
    for await (const chunk of req) raw += chunk;
    const body = api(path.slice(7), raw ? JSON.parse(raw) : null);
    res.writeHead(body ? 200 : 404, { 'content-type': 'application/json' });
    return res.end(JSON.stringify(body ?? { error: 'none' }));
  }
  const file = join(root, path);
  const target = extname(path) && existsSync(file) ? file : join(root, 'index.html');
  res.writeHead(200, { 'content-type': types[extname(target)] ?? 'application/octet-stream' });
  res.end(await readFile(target));
}).listen(4300, '127.0.0.1');
/** The visible text and controls with their boxes and colours, to read a layout from the log. */
const measure = (root) => {
  const out = [];
  for (const el of document.querySelector(root).querySelectorAll('summary,p,label,textarea,input,select,button,li,legend,.step-number,.rules-card,.btn,h1,h2')) {
    if (!el.checkVisibility()) continue;
    const b = el.getBoundingClientRect(), c = getComputedStyle(el);
    if (!b.height) continue;
    const words = (el.value || el.placeholder || el.innerText || '').replace(/\s+/g, ' ').slice(0, 40);
    out.push([el.tagName.toLowerCase(), [b.x, b.y + scrollY, b.width, b.height].map(Math.round).join(','), c.fontSize, c.color, el.scrollWidth > el.clientWidth + 1 && !/^(INPUT|SPAN)$/.test(el.tagName) && c.display !== 'inline' ? 'CLIPPED' : '', words].join(' '));
  }
  return '\n  ' + out.join('\n  ');
};
await mkdir('shots', { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const browser = await puppeteer.launch({ executablePath: bin, args: ['--no-sandbox'] });
for (const [size, width] of [['wide', 1100], ['phone', 390]]) {
  for (const ai of [true, false]) {
    offered = ai;
    const page = await browser.newPage();
    page.on('pageerror', (e) => console.log('PAGE ERROR', variant, e.message));
    await page.setViewport({ width, height: 1000, deviceScaleFactor: 2 });
    await page.goto('http://localhost:4300/robots.html');
    await page.evaluate(() => sessionStorage.setItem('keynest.token', 'synthetic-session'));
    await page.goto('http://localhost:4300/vault/new', { waitUntil: 'networkidle0' });
    await page.type('input[name=label]', 'Shop');
    await page.type('input[name=url]', 'https://shop.example');
    await page.click('.item-rules > summary');
    await sleep(900);
    const shot = async (label) => {
      if (variant === 'after') console.log('LAYOUT', size, ai, label, await page.evaluate(measure, 'kn-item-rules-editor'));
      const over = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
      const el = await page.$('kn-item-rules-editor');
      await el.screenshot({ path: `shots/${variant}-${size}-${ai ? 'ai' : 'noai'}-${label}.png` });
      console.log(variant, size, ai, label, 'overflow', over, 'focus', await page.evaluate(() => document.activeElement.id || document.activeElement.tagName + '.' + document.activeElement.className));
    };
    await shot('1-open');
    if (ai) {
      await page.type('textarea[name=siteText]', 'Your password must be 8 to 20 characters long and include at least one lowercase letter and one number.');
      await page.type('input[name=aiKey]', 'synthetic-key');
      await (await page.$$('kn-item-rules-editor button')).at(0).evaluate(() => {});
      await page.evaluate(() => [...document.querySelectorAll('kn-item-rules-editor button')].find((b) => b.textContent.includes('Suggest rules')).focus());
      await page.keyboard.press('Enter');
      await sleep(900);
      await shot('2-suggested');
      await page.evaluate(() => [...document.querySelectorAll('kn-item-rules-editor button')].find((b) => b.textContent.includes('Use these rules')).click());
      await sleep(1200);
      await shot('3-in-use');
    }
    await page.close();
  }
}
if (variant === 'after') {
  const { pathToFileURL } = await import('node:url');
  for (const width of [360, 700, 1200]) {
    const page = await browser.newPage();
    page.on('pageerror', (e) => console.log('PREVIEW ERROR', e.message));
    await page.setViewport({ width, height: 1000 });
    await page.goto(pathToFileURL('tmp-layout/preview.html').href, { waitUntil: 'networkidle0' });
    const look = async (state) => console.log('PREVIEW', width, state, 'overflow', await page.evaluate(() => document.documentElement.scrollWidth - innerWidth), await page.evaluate(measure, state === 'start' ? 'main' : '.new'));
    await look('start');
    for (const id of ['ask', 'use', 'change', 'stop']) { await page.click('#' + id); await look(id); }
  }
}
await browser.close();
server.close();
