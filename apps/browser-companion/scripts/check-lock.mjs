// The companion's lock takes its resolution from Manager Web's, which the dependency scan covers (ADR-0032 notes).
// This fails when a package in the companion's lock is not in Manager Web's lock as the same version from the same
// place. npm may hoist a package to a different folder in each lock, so a package counts wherever it sits.
import { readFileSync } from 'node:fs';

const read = (path) => JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));
const companion = read('../package-lock.json').packages;
const web = read('../../manager-web/package-lock.json').packages;
const name = (path) => path.slice(path.lastIndexOf('node_modules/') + 'node_modules/'.length);
const key = (path, entry) => [name(path), entry.version, entry.resolved, entry.integrity].join(' ');
const covered = new Set(Object.entries(web).filter(([path]) => path !== '').map(([path, entry]) => key(path, entry)));
const drift = Object.entries(companion)
  .filter(([path]) => path !== '')
  .filter(([path, entry]) => !covered.has(key(path, entry)))
  .map(([path]) => path);
if (drift.length) {
  console.error(`Not covered by Manager Web's lock and its dependency scan: ${drift.join(', ')}`);
  process.exit(1);
}
console.log(`${Object.keys(companion).length - 1} lock entries match Manager Web's lock.`);
