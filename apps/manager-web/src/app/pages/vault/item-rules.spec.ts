import { COMPANION_READING, companionReadingFrom, itemRulesInputError, itemRulesMessage, normalizeItemRules,
  parseCompanionReading, READING_MAX_AGE_MS } from './item-rules';

const now = 1_800_000_000_000;
const rules = 'minlength: 8; maxlength: 12; allowed: ascii-printable;';

function reading(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return { type: COMPANION_READING, version: 1, origin: 'https://shop.example.test', readAt: now - 1_000,
    fields: [{ form: 'signup', rules }], ...overrides };
}

describe('item rules', () => {
  it('trims rules and refuses blank, over-long and non-ASCII strings', () => {
    expect(normalizeItemRules(`  ${rules}  `)).toBe(rules);
    expect(normalizeItemRules('   ')).toBeNull();
    expect(itemRulesInputError(rules)).toBeNull();
    expect(itemRulesInputError(' ')).toContain('Enter the site’s rules');
    expect(itemRulesInputError('x'.repeat(2049))).toContain('2048 characters');
    expect(itemRulesInputError('minlength: 8;é')).toContain('plain letters');
  });

  it('says in plain words why the server refused rules', () => {
    expect(itemRulesMessage('item_rules.listed_site')).toContain('shared list');
    expect(itemRulesMessage('item_rules.too_short_to_generate')).toContain('fewer than 8 characters');
    expect(itemRulesMessage('rules.expected_colon')).toContain('could not read these rules');
    expect(itemRulesMessage(undefined)).toBe('Keynest could not use these rules.');
  });

  it('accepts only a reading of the exact shape, from a usable origin, made in the last five minutes', () => {
    expect(parseCompanionReading(reading(), now)).toEqual({ origin: 'https://shop.example.test', fields: [{ form: 'signup', rules }] });
    expect(parseCompanionReading(reading({ origin: 'http://localhost:4200' }), now)?.origin).toBe('http://localhost:4200');
    for (const bad of [
      reading({ type: 'other' }), reading({ version: 2 }), reading({ extra: true }),
      reading({ origin: 'http://shop.example.test' }), reading({ origin: 'https://shop.example.test/path' }),
      reading({ origin: 'javascript:alert(1)' }), reading({ readAt: now - READING_MAX_AGE_MS - 1 }),
      reading({ readAt: now + 120_000 }), reading({ readAt: '1' }), reading({ fields: [] }),
      reading({ fields: Array.from({ length: 11 }, () => ({ form: null, rules })) }),
      reading({ fields: [{ form: null, rules: ' ' }] }), reading({ fields: [{ form: null, rules: 'x'.repeat(2049) }] }),
      reading({ fields: [{ form: null, rules, value: 'secret' }] }), reading({ fields: [{ form: 3, rules }] }),
      null, 'text', [reading()],
    ]) {
      expect(parseCompanionReading(bad, now)).toBeNull();
    }
  });

  it('takes a reading only from this window and this origin', () => {
    const data = reading();
    expect(companionReadingFrom(new MessageEvent('message', { data, origin: window.location.origin, source: window }), window, now))
      .not.toBeNull();
    expect(companionReadingFrom(new MessageEvent('message', { data, origin: 'https://evil.example.test', source: window }), window, now))
      .toBeNull();
    expect(companionReadingFrom(new MessageEvent('message', { data, origin: window.location.origin, source: null }), window, now))
      .toBeNull();
  });
});
