import { describe, expect, it } from 'vitest';
import manifest from '../static/manifest.json';
import pkg from '../package.json';

describe('the manifest (ADR-0032 §1)', () => {
  it('asks for the pressed tab, script injection and storage only, and for no site up front', () => {
    expect(manifest.manifest_version).toBe(3);
    expect(manifest.permissions).toEqual(['activeTab', 'scripting', 'storage']);
    expect(manifest.optional_host_permissions).toEqual(['https://*/*', 'http://localhost/*']);
    expect(manifest).not.toHaveProperty('host_permissions');
    expect(manifest).not.toHaveProperty('content_scripts');
    expect(manifest).not.toHaveProperty('web_accessible_resources');
    expect(manifest).not.toHaveProperty('externally_connectable');
  });

  it('is versioned with Keynest', () => {
    expect(manifest.version).toBe(pkg.version);
  });
});
