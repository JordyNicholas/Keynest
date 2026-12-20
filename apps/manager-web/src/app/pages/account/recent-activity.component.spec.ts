import { describe, expect, it } from 'vitest';
import { activityLabel } from './recent-activity.component';

describe('activityLabel', () => {
  it('names known actions in plain words', () => {
    expect(activityLabel('VAULT_REVEAL')).toBe('Revealed a password');
    expect(activityLabel('BROWSER_UNLOCK')).toBe('Confirmed the password to reveal more');
  });

  it('keeps unknown actions readable', () => {
    expect(activityLabel('OWNER_VERIFICATION_REQUEST')).toBe('Owner verification request');
  });
});
