// The companion's lock takes its resolution from Manager Web's, which the dependency scan covers (ADR-0032 notes).
// This fails when an entry is no longer in Manager Web's lock as the same version from the same place.
import { readFileSync } from 'node:fs';

const read = (path) => JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));
const companion = read('../package-lock.json').packages;
const web = read('../../manager-web/package-lock.json').packages;
const drift = Object.entries(companion)
  .filter(([path]) => path !== '')
  .filter(([path, entry]) => {
    const other = web[path];
    return !other || other.version !== entry.version || other.resolved !== entry.resolved || other.integrity !== entry.integrity;
  })
  .map(([path]) => path);
if (drift.length) {
  console.error(`Not covered by Manager Web's lock and its dependency scan: ${drift.join(', ')}`);
  process.exit(1);
}
console.log(`${Object.keys(companion).length - 1} lock entries match Manager Web's lock.`);
