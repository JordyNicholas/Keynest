/** ADR-0039 §1: the impact preview's counts in one sentence; no Angular here so plain specs can run it. */

/** POST /account/password-policy/preview: counts only, never an item, a label or a length. */
export type PolicyImpact = {
  checkedCount: number;
  failingNowCount: number;
  wouldFailCount: number;
  byReason: Record<string, number>;
  notAffectedCount: number;
  uncheckedCount: number;
};

const reasons: Record<string, string> = {
  'password.too_short': 'too short',
  'password.too_long': 'too long',
  'password.whitespace_forbidden': 'with whitespace',
  'password.ambiguous_chars': 'with look-alike characters',
  'password.require_upper': 'missing an uppercase letter',
  'password.require_lower': 'missing a lowercase letter',
  'password.require_digit': 'missing a number',
  'password.require_symbol': 'missing a symbol',
  'password.min_categories': 'with too few kinds of character',
  'password.contains_username': 'containing the username',
  'password.banned_substring': 'containing a blocked string',
  'password.banned_regex': 'with four or more identical characters in a row',
  'password.char_not_allowed': 'with characters these rules don’t allow',
  'password.require_set': 'missing a required group of characters',
  'password.max_consecutive': 'with too long a run of one character',
  'password.common': 'on your server’s list of common passwords',
};

function items(count: number): string {
  return count === 1 ? '1 item' : `${count} items`;
}

/** The reasons, most common first, as "9 too short, 6 missing a number". */
export function impactReasons(byReason: Record<string, number>): string {
  return Object.entries(byReason)
    .sort(([codeA, a], [codeB, b]) => b - a || codeA.localeCompare(codeB))
    .map(([code, count]) => `${count} ${reasons[code] ?? 'for another reason'}`)
    .join(', ');
}

/** For example "14 of your 120 checked items wouldn’t meet these rules, 3 more than today (9 too short, 6 missing a number)." */
export function impactSummary(impact: PolicyImpact): string {
  const unchecked = impact.uncheckedCount
    ? ` Keynest couldn’t open ${items(impact.uncheckedCount)} to check ${impact.uncheckedCount === 1 ? 'it' : 'them'}.` : '';
  if (!impact.checkedCount) return `You have no items Keynest can check.${unchecked}`;
  const checked = impact.checkedCount === 1 ? 'your 1 checked item' : `your ${impact.checkedCount} checked items`;
  if (!impact.wouldFailCount) {
    const now = impact.failingNowCount;
    const today = now ? `, and ${now} ${now === 1 ? 'doesn’t' : 'don’t'} meet your saved rules today` : '';
    const all = impact.checkedCount === 1 ? 'Your 1 checked item' : `All of ${checked}`;
    return `${all} would meet these rules${today}.${unchecked}`;
  }
  const change = impact.wouldFailCount - impact.failingNowCount;
  const compared = change > 0 ? `${change} more than today` : change < 0 ? `${-change} fewer than today` : 'the same number as today';
  const why = impactReasons(impact.byReason);
  return `${impact.wouldFailCount} of ${checked} wouldn’t meet these rules, ${compared}${why ? ` (${why})` : ''}.${unchecked}`;
}
