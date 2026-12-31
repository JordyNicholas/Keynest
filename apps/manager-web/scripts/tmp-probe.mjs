import { createServer } from 'node:http';
import { mkdtemp, readdir, readFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import puppeteer from 'puppeteer-core';
const server = createServer((req, res) => { res.setHeader('Content-Type', 'text/html');
  res.end('<title>Control</title><form><input id="control" name="control"></form><form autocomplete="off"><input id="off" name="off"></form>'); });
await new Promise(done => server.listen(0, '127.0.0.1', done));
const url = `http://127.0.0.1:${server.address().port}/plain`;
async function where(profile, value) {
  const out = [];
  for (const entry of await readdir(profile, { recursive: true, withFileTypes: true })) {
    if (!entry.isFile()) continue;
    const file = await readFile(join(entry.parentPath, entry.name)).catch(() => Buffer.alloc(0));
    if (file.includes(value, 0, 'utf8') || file.includes(value, 0, 'utf16le')) out.push(join(entry.parentPath, entry.name).slice(profile.length));
  }
  return out;
}
const args = ['--no-sandbox', '--disable-dev-shm-usage', '--disable-background-networking', '--ignore-certificate-errors', '--host-resolver-rules=MAP localhost 127.0.0.1'];
await Promise.all([[true, []], [true, ['--enable-automation']], [false, []], [false, ['--enable-automation']]].map(async ([headless, ignoreDefaultArgs]) => {
  const name = `headless=${headless} without=${ignoreDefaultArgs}`;
  const profile = await mkdtemp(join(tmpdir(), 'probe-'));
  const browser = await puppeteer.launch({ channel: 'chrome', headless, pipe: true, userDataDir: profile, args, ignoreDefaultArgs });
  const page = await browser.newPage();await page.goto(url);
  await page.type('#control', 'controlvalue-7391');await page.type('#off', 'offvalue-7391');
  const start = Date.now();let seen = [];
  while (!seen.length && Date.now() - start < 40000) { await new Promise(done => setTimeout(done, 500));seen = await where(profile, 'controlvalue-7391'); }
  console.log(name, 'open', Date.now() - start, seen);
  await new Promise(done => setTimeout(done, 4000));
  console.log(name, 'off field, open', await where(profile, 'offvalue-7391'), 'sessions', await readdir(join(profile, 'Default/Sessions')).catch(() => 'no folder'));
  await browser.close();await new Promise(done => setTimeout(done, 1000));
  console.log(name, 'closed', await where(profile, 'controlvalue-7391'), await where(profile, 'offvalue-7391'));
}));
server.close();
