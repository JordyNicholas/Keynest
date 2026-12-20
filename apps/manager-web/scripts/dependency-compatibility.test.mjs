import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';

const require = createRequire(import.meta.url);

async function fixture(t) {
  const directory = await mkdtemp(join(tmpdir(), 'keynest-dependency-test-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  return directory;
}

// The dev server and @angular/build share one http-proxy-middleware (v4 since Angular 22).
test('HTTP proxy preserves path filtering, rewriting and forwarding', async (t) => {
  const { createProxyMiddleware } = require('http-proxy-middleware');
  const upstream = createServer((request, response) => response.end(request.url));
  await new Promise((resolve) => upstream.listen(0, '127.0.0.1', resolve));
  const proxy = createProxyMiddleware({
    target: `http://127.0.0.1:${upstream.address().port}`,
    pathFilter: '/api', pathRewrite: { '^/api': '' }, changeOrigin: true,
  });
  const gateway = createServer((request, response) => proxy(request, response, () => {
    response.writeHead(404); response.end();
  }));
  await new Promise((resolve) => gateway.listen(0, '127.0.0.1', resolve));
  t.after(async () => {
    for (const server of [gateway, upstream]) {
      server.closeAllConnections();
      await new Promise((resolve) => server.close(resolve));
    }
  });
  const base = `http://127.0.0.1:${gateway.address().port}`;
  const forwarded = await fetch(`${base}/api/fixture?mode=synthetic`, { signal: AbortSignal.timeout(5_000) });
  assert.equal(forwarded.status, 200);
  assert.equal(await forwarded.text(), '/fixture?mode=synthetic');
  const refused = await fetch(`${base}/outside`, { signal: AbortSignal.timeout(5_000) });
  assert.equal(refused.status, 404);
  await refused.arrayBuffer();
});

test('Terser honors omission of original sources from an input source map', async () => {
  const { minify } = require('terser');
  const marker = 'synthetic-original-source-marker';
  const result = await minify('console.log(1);', {
    sourceMap: {
      content: { version: 3, sources: ['original.js'], names: [], mappings: 'AAAA', sourcesContent: [marker] },
      includeSources: false, asObject: true,
    },
  });
  assert.equal(JSON.stringify(result.map).includes(marker), false);
  assert.equal(Object.hasOwn(result.map, 'sourcesContent'), false);
});

test('beasties keeps used rules and drops unused ones with css-what 8 selector parsing', async (t) => {
  const directory = await fixture(t);
  await writeFile(join(directory, 'styles.css'), [
    '.used { color: red; }',
    'a[href^="https"] { color: blue; }',
    'li:not(.skip) > span { color: green; }',
    '.unused-synthetic-rule { color: black; }',
  ].join('\n'));
  const html = '<html><head><link rel="stylesheet" href="styles.css"></head><body>'
    + '<p class="used">x</p><a href="https://example.test">y</a><ul><li><span>z</span></li></ul></body></html>';
  // @angular/build loads beasties with require(), so its CommonJS entry requires the ESM-only css-what 8.
  const beastiesModule = require('beasties');
  const Beasties = beastiesModule.default ?? beastiesModule;
  const beasties = new Beasties({ path: directory, logLevel: 'silent', preload: false });
  const result = await beasties.process(html);
  const inlined = result.match(/<style>([\s\S]*?)<\/style>/)?.[1] ?? '';
  assert.match(inlined, /\.used/);
  assert.match(inlined, /a\[href\^=(?:"https"|https)\]/);
  assert.match(inlined, /li:not\(\.skip\)>span|li:not\(\.skip\) > span/);
  assert.doesNotMatch(inlined, /unused-synthetic-rule/);
});
