// Removes the previous build so that the package holds only this build's files.
import { rmSync } from 'node:fs';

for (const directory of ['dist', 'release']) rmSync(new URL(`../${directory}`, import.meta.url), { recursive: true, force: true });
