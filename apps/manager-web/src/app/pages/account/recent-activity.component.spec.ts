import { describe, expect, it } from 'vitest';
import { activityLabel, outcomeNote } from './recent-activity.component';

describe('activityLabel', () => {
  it('names known actions in plain words', () => {
    expect(activityLabel('VAULT_REVEAL')).toBe('Revealed a password');
    expect(activityLabel('PASSKEY_REQUIRED_ON')).toBe('Turned on Passkey required');
    expect(activityLabel('AUTH_SECOND_FACTOR_PASSKEY')).toBe('Signed in with a passkey');
    expect(activityLabel('ACCOUNT_POLICY_PREVIEW')).toBe('Checked the impact of new password rules');
    expect(activityLabel('BROWSER_UNLOCK')).toBe('Confirmed the password to reveal more');
  });

  it('keeps unknown actions readable', () => {
    expect(activityLabel('SOMETHING_ADDED_LATER')).toBe('Something added later');
  });

  it('says why an entry did not succeed', () => {
    expect(outcomeNote('SUCCESS')).toBe('');expect(outcomeNote('REJECTED')).toBe('refused');expect(outcomeNote('ERROR')).toBe('failed');
  });
});
