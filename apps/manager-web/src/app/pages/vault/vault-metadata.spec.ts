import { expiryStatus, ITEM_UNAVAILABLE, missingItemsMessage } from './vault-metadata';

describe('Expiry labels use exact duration boundaries', () => {
  const now = Date.parse('2026-11-21T12:00:00Z');
  it('keeps rounding separate from the 14/30-day groups and handles absent/invalid expiry', () => {
    const samples = [30, 29.9, 14, 13.9, 0.5, 0];
    expect(samples.map(days => expiryStatus(new Date(now + days * 86400000).toISOString(), now))).toEqual([
      { tone: 'healthy', label: '30 days left' }, { tone: 'warning', label: '29 days left' },
      { tone: 'warning', label: '14 days left' }, { tone: 'urgent', label: '13 days left' },
      { tone: 'urgent', label: 'Less than a day left' }, { tone: 'urgent', label: 'Expired' },
    ]);
    expect(expiryStatus(undefined, now)).toEqual({ tone: 'neutral', label: 'No expiry' });
    expect(expiryStatus('invalid', now)).toEqual({ tone: 'neutral', label: 'No expiry' });
  });
});

describe('Rollback-anchor read checks (ADR-0025)', () => {
  it('says nothing when no item is missing and counts missing items in plain words otherwise', () => {
    expect(missingItemsMessage(undefined)).toBe('');
    expect(missingItemsMessage(0)).toBe('');
    expect(missingItemsMessage(1)).toBe('1 saved item is missing from the vault and can\'t be shown. Ask whoever runs Keynest to check the vault.');
    expect(missingItemsMessage(3)).toContain('3 saved items are missing');
    expect(ITEM_UNAVAILABLE).toContain('won\'t show or change it');
  });
});
