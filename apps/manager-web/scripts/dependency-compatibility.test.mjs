import assert from 'node:assert/strict';
import { mkdtemp, mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import test from 'node:test';

const require = createRequire(import.meta.url);

async function fixture(t) {
  const directory = await mkdtemp(join(tmpdir(), 'keynest-dependency-test-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  return directory;
}

test('npm package preparation retains README, native-build and executable discovery', async (t) => {
  const directory = await fixture(t);
  await mkdir(join(directory, 'bin'));
  await writeFile(join(directory, 'package.json'), JSON.stringify({
    name: 'synthetic-keynest-fixture', version: '1.0.0', directories: { bin: 'bin' },
  }));
  await writeFile(join(directory, 'README.md'), 'Synthetic package documentation');
  await writeFile(join(directory, 'binding.gyp'), '{}');
  await writeFile(join(directory, 'bin', 'synthetic-tool'), '#!/usr/bin/env node\n');
  const PackageJson = require('@npmcli/package-json');
  const prepared = await PackageJson.prepare(directory, { steps: ['readme', 'gypfile', 'binDir'] });
  assert.equal(prepared.content.readme, 'Synthetic package documentation');
  assert.equal(prepared.content.gypfile, true);
  assert.equal(prepared.content.bin['synthetic-tool'], 'bin/synthetic-tool');
});

test('cache verification keeps referenced content, reclaims orphan content and removes its cache', async (t) => {
  const directory = await fixture(t);
  const cache = join(directory, 'cache');
  const cacache = require('cacache');
  const kept = Buffer.from('Synthetic retained cache entry');
  await cacache.put(cache, 'retained', kept);
  await cacache.put(cache, 'orphan', Buffer.from('Synthetic orphan cache entry'));
  await cacache.rm.entry(cache, 'orphan');
  const stats = await cacache.verify(cache);
  assert.equal(stats.verifiedContent, 1);
  assert.equal(stats.reclaimedCount, 1);
  assert.deepEqual((await cacache.get(cache, 'retained')).data, kept);
  await cacache.rm.all(cache);
  await assert.rejects(cacache.get(cache, 'retained'), { code: 'ENOENT' });
});

test('ignore-walk preserves exclusions, negation, hidden files and nested paths', async (t) => {
  const directory = await fixture(t);
  await mkdir(join(directory, 'nested'));
  for (const name of ['keep.txt', 'drop.txt', '.hidden', 'nested/keep.txt', 'nested/drop.txt']) {
    await writeFile(join(directory, name), 'Synthetic file');
  }
  await writeFile(join(directory, '.npmignore'), '*.txt\n!keep.txt\n');
  const walk = require('ignore-walk');
  const files = await walk({ path: directory, ignoreFiles: ['.npmignore'] });
  assert.ok(files.includes('keep.txt'));
  assert.ok(files.includes('nested/keep.txt'));
  assert.ok(files.includes('.hidden'));
  assert.ok(!files.includes('drop.txt'));
  assert.ok(!files.includes('nested/drop.txt'));
});

test('TUF delegation continues to enforce component patterns and path depth', () => {
  const { DelegatedRole } = require('@tufjs/models/dist/role.js');
  const role = new DelegatedRole({
    keyIDs: ['synthetic-key'], threshold: 1, name: 'fixture', terminating: false,
    paths: ['packages/*.tgz'],
  });
  assert.equal(role.isDelegatedPath('packages/example.tgz'), true);
  assert.equal(role.isDelegatedPath('packages/example.txt'), false);
  assert.equal(role.isDelegatedPath('private/example.tgz'), false);
  assert.equal(role.isDelegatedPath('packages/nested/example.tgz'), false);
});

test('SockJS retains its CommonJS UUID v4 transport and opens a real local session', async (t) => {
  const sockjsRequire = createRequire(require.resolve('sockjs'));
  const { v4, validate, version } = sockjsRequire('uuid');
  const identifier = v4();
  assert.equal(validate(identifier), true);
  assert.equal(version(identifier), 4);
  const sockjs = require('sockjs').createServer({ log: () => {}, disconnect_delay: 10 });
  const server = createServer();
  sockjs.installHandlers(server, { prefix: '/fixture' });
  const connected = new Promise((resolve) => sockjs.on('connection', (connection) => {
    resolve(connection);
    connection.close();
  }));
  t.after(() => new Promise((resolve, reject) => {
    server.closeAllConnections();
    server.close((error) => error ? reject(error) : resolve());
  }));
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const response = await fetch(`http://127.0.0.1:${server.address().port}/fixture/000/synthetic/xhr`, {
    method: 'POST', signal: AbortSignal.timeout(5_000),
  });
  assert.equal(response.status, 200);
  assert.equal(await response.text(), 'o\n');
  const connection = await Promise.race([
    connected,
    new Promise((resolve, reject) => {
      const timeout = setTimeout(() => reject(new Error('SockJS session did not open')), 5_000);
      timeout.unref();
    }),
  ]);
  assert.equal(validate(connection.id), true);
  assert.equal(version(connection.id), 4);
});

test('HTTP proxy v3 preserves path filtering, rewriting and forwarding', async (t) => {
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

test('WebSocket driver retains RFC 6455 text transport and close through Faye', async (t) => {
  const WebSocket = require('faye-websocket');
  const sockets = new Set();
  const server = createServer();
  server.on('upgrade', (request, socket, head) => {
    sockets.add(socket);
    socket.once('close', () => sockets.delete(socket));
    const peer = new WebSocket(request, socket, head, ['fixture']);
    peer.on('message', (event) => peer.send(event.data));
    peer.on('error', () => {});
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const client = new WebSocket.Client(`ws://127.0.0.1:${server.address().port}`, ['fixture']);
  t.after(() => {
    client.close();
    for (const socket of sockets) socket.destroy();
    server.closeAllConnections();
    return new Promise((resolve) => server.close(resolve));
  });
  await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('WebSocket compatibility timeout')), 5_000);
    client.on('error', () => { clearTimeout(timeout); reject(new Error('WebSocket compatibility error')); });
    client.on('open', () => client.send('synthetic RFC 6455 frame'));
    client.on('message', (event) => {
      clearTimeout(timeout);
      try { assert.equal(event.data, 'synthetic RFC 6455 frame'); resolve(); }
      catch (error) { reject(error); }
    });
  });
  await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('WebSocket close compatibility timeout')), 5_000);
    client.once('close', (event) => {
      clearTimeout(timeout);
      try { assert.equal(event.code, 1000); resolve(); }
      catch (error) { reject(error); }
    });
    client.close(1000);
  });
});

test('webpack-dev-server retains the proxy v2 context API', async (t) => {
  const webpackRequire = createRequire(require.resolve('webpack-dev-server'));
  const { createProxyMiddleware } = webpackRequire('http-proxy-middleware');
  const upstream = createServer((request, response) => response.end('synthetic upstream'));
  await new Promise((resolve) => upstream.listen(0, '127.0.0.1', resolve));
  const proxy = createProxyMiddleware('/api', { target: `http://127.0.0.1:${upstream.address().port}` });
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
  assert.equal(await (await fetch(`${base}/api/fixture`, { signal: AbortSignal.timeout(5_000) })).text(), 'synthetic upstream');
  const refused = await fetch(`${base}/outside`, { signal: AbortSignal.timeout(5_000) });
  assert.equal(refused.status, 404);
  await refused.arrayBuffer();
});


test('patched tar v7 retains pacote pack/file extraction and node-gyp stream extraction', async (t) => {
  const directory = await fixture(t);
  const source = join(directory, 'source');
  const restored = join(directory, 'restored');
  const headers = join(directory, 'headers');
  await Promise.all([source, restored, headers].map((path) => mkdir(path)));
  const manifest = { name: 'synthetic-keynest-archive', version: '1.0.0', files: ['fixture.h'] };
  await writeFile(join(source, 'package.json'), JSON.stringify(manifest));
  await writeFile(join(source, 'fixture.h'), 'synthetic header content');
  const pacote = require('pacote');
  const options = { ignoreScripts: true, cache: join(directory, 'cache') };
  // Pacote requires an explicit package tree; this synthetic package has no dependency edges.
  const archive = await pacote.tarball(source, {
    ...options, tree: { path: source, package: manifest, isProjectRoot: true, edgesOut: new Map() },
  });
  const file = join(directory, 'fixture.tgz');
  await writeFile(file, archive);
  await pacote.extract(file, restored, options);
  assert.equal(await readFile(join(restored, 'fixture.h'), 'utf8'), 'synthetic header content');
  const gypRequire = createRequire(require.resolve('node-gyp'));
  const tar = gypRequire('tar');
  await pipeline(Readable.from([archive]), tar.extract({
    cwd: headers, strip: 1, filter: (path) => path.endsWith('.h'),
  }));
  assert.equal(await readFile(join(headers, 'fixture.h'), 'utf8'), 'synthetic header content');
  await assert.rejects(readFile(join(headers, 'package.json')), { code: 'ENOENT' });
});

test('the MCP SDK resolves patched cross-spawn and runs a child with arguments and exit code intact', async () => {
  // @angular/cli reaches cross-spawn only through the MCP SDK's stdio client, so resolve it from there.
  const sdkRequire = createRequire(require.resolve('@modelcontextprotocol/sdk/client/stdio.js'));
  const spawnPath = sdkRequire.resolve('cross-spawn');
  const { version } = JSON.parse(await readFile(join(spawnPath, '..', 'package.json'), 'utf8'));
  assert.equal(version, '7.1.1');
  const spawn = sdkRequire('cross-spawn');
  // The argument escaping cross-spawn patches runs only on Windows; on Linux this checks the spawn path still works.
  const argument = 'synthetic "quoted" value with spaces';
  const child = spawn(process.execPath, ['-e', 'process.stdout.write(process.argv[1]); process.exit(3)', argument]);
  let output = '';
  child.stdout.on('data', (chunk) => { output += chunk; });
  const code = await new Promise((resolve, reject) => {
    child.on('error', reject);
    child.on('close', resolve);
  });
  assert.equal(output, argument);
  assert.equal(code, 3);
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
