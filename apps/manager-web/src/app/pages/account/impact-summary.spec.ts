import { impactReasons, impactSummary, PolicyImpact } from './impact-summary';

const impact = (overrides: Partial<PolicyImpact> = {}): PolicyImpact => ({ checkedCount: 120, failingNowCount: 11,
  wouldFailCount: 14, byReason: { 'password.require_digit': 6, 'password.too_short': 9 }, notAffectedCount: 31,
  uncheckedCount: 0, ...overrides });

describe('impact summary (ADR-0039 §1)', () => {
  it('says how many items would fail, compared with today, most common reason first', () => {
    expect(impactSummary(impact())).toBe(
      '14 of your 120 checked items wouldn’t meet these rules, 3 more than today (9 too short, 6 missing a number).');
    expect(impactSummary(impact({ failingNowCount: 20 }))).toContain('6 fewer than today');
    expect(impactSummary(impact({ failingNowCount: 14 }))).toContain('the same number as today');
  });

  it('says when every item would pass, and what couldn’t be checked', () => {
    expect(impactSummary(impact({ wouldFailCount: 0, failingNowCount: 0, byReason: {} })))
      .toBe('All of your 120 checked items would meet these rules.');
    expect(impactSummary(impact({ wouldFailCount: 0, byReason: {}, uncheckedCount: 2 })))
      .toBe('All of your 120 checked items would meet these rules, and 11 don’t meet your saved rules today. Keynest couldn’t open 2 items to check them.');
    expect(impactSummary(impact({ checkedCount: 0, wouldFailCount: 0, failingNowCount: 0, byReason: {} })))
      .toBe('You have no items Keynest can check.');
  });

  it('names an unknown reason plainly', () => {
    expect(impactReasons({ 'password.something_new': 2 })).toBe('2 for another reason');
  });
});
