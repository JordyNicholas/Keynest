// Packages the built companion as keynest-companion-<version>.zip with its SHA-256 (ADR-0032 §6). The zip is
// reproducible: files in name order, one fixed timestamp, no extra metadata, so the same source built with the same
// Node (its zlib) and the locked TypeScript gives the same digest. CI pins the exact Node version.
import { createHash } from 'node:crypto';
import { copyFileSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { deflateRawSync, crc32 } from 'node:zlib';

const root = new URL('../', import.meta.url);
const dist = new URL('dist/', root);
const release = new URL('release/', root);

const version = JSON.parse(readFileSync(new URL('package.json', root), 'utf8')).version;
const manifest = JSON.parse(readFileSync(new URL('static/manifest.json', root), 'utf8'));
if (manifest.version !== version) throw new Error(`manifest version ${manifest.version} differs from package version ${version}`);
if (!/^\d+\.\d+\.\d+$/.test(version)) throw new Error(`version ${version} is not a plain release number`);

for (const name of readdirSync(new URL('static/', root))) copyFileSync(new URL(`static/${name}`, root), new URL(name, dist));

const expected = ['background.js', 'bridge.js', 'companion.css', 'manager-bridge.js', 'manifest.json', 'options.html', 'options.js',
  'popup.html', 'popup.js', 'reading.js', 'settings.js'];
const names = readdirSync(dist).sort();
if (JSON.stringify(names) !== JSON.stringify(expected)) throw new Error(`unexpected build files: ${names.join(', ')}`);

// 1980-01-01 00:00, the earliest time a zip entry can hold.
const DOS_TIME = 0;
const DOS_DATE = (0 << 9) | (1 << 5) | 1;
const local = [];
const central = [];
let offset = 0;
for (const name of names) {
  const data = readFileSync(new URL(name, dist));
  const packed = deflateRawSync(data, { level: 9 });
  const fileName = Buffer.from(name, 'utf8');
  const crc = crc32(data);
  const header = Buffer.alloc(30);
  header.writeUInt32LE(0x04034b50, 0);
  header.writeUInt16LE(20, 4);
  header.writeUInt16LE(0x0800, 6);
  header.writeUInt16LE(8, 8);
  header.writeUInt16LE(DOS_TIME, 10);
  header.writeUInt16LE(DOS_DATE, 12);
  header.writeUInt32LE(crc, 14);
  header.writeUInt32LE(packed.length, 18);
  header.writeUInt32LE(data.length, 22);
  header.writeUInt16LE(fileName.length, 26);
  header.writeUInt16LE(0, 28);
  local.push(header, fileName, packed);
  const entry = Buffer.alloc(46);
  entry.writeUInt32LE(0x02014b50, 0);
  entry.writeUInt16LE(20, 4);
  entry.writeUInt16LE(20, 6);
  entry.writeUInt16LE(0x0800, 8);
  entry.writeUInt16LE(8, 10);
  entry.writeUInt16LE(DOS_TIME, 12);
  entry.writeUInt16LE(DOS_DATE, 14);
  entry.writeUInt32LE(crc, 16);
  entry.writeUInt32LE(packed.length, 20);
  entry.writeUInt32LE(data.length, 24);
  entry.writeUInt16LE(fileName.length, 28);
  entry.writeUInt32LE(offset, 42);
  central.push(entry, fileName);
  offset += header.length + fileName.length + packed.length;
}
const directory = Buffer.concat(central);
const end = Buffer.alloc(22);
end.writeUInt32LE(0x06054b50, 0);
end.writeUInt16LE(names.length, 8);
end.writeUInt16LE(names.length, 10);
end.writeUInt32LE(directory.length, 12);
end.writeUInt32LE(offset, 16);
const zip = Buffer.concat([...local, directory, end]);

const zipName = `keynest-companion-${version}.zip`;
const digest = createHash('sha256').update(zip).digest('hex');
mkdirSync(release, { recursive: true });
writeFileSync(new URL(zipName, release), zip);
writeFileSync(new URL(`${zipName}.sha256`, release), `${digest}  ${zipName}\n`);
console.log(`${zipName} ${digest}`);
