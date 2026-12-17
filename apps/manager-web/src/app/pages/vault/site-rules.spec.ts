import { browserCanGenerate, changePasswordLink, SiteRulesLookup, siteRulesDifferences } from './site-rules';

const accountRules = {
  minLength: 16, maxLength: 128, requireUpper: false, requireLower: false, requireDigit: false, requireSymbol: false,
  minCategories: 0, excludeAmbiguous: false, forbidWhitespace: false, forbidUsernameSubstring: false,
  bannedSubstrings: [], bannedRegexes: [],
};

function lookup(overrides: Partial<SiteRulesLookup> = {}): SiteRulesLookup {
  return {
    host: 'devstore.cn', site: { domain: 'devstore.cn', rules: 'minlength: 6; maxlength: 12;', dataset: '2026-12-15' },
    status: 'APPLIED', policy: { id: 'keynest.site.devstore.cn.2026-12-15', rules: { ...accountRules, minLength: 12, maxLength: 12 } },
    accountPolicy: { id: 'keynest.default.v1', rules: accountRules }, notKept: ['minLength'],
    changePasswordUrl: 'https://devstore.cn/.well-known/change-password', ...overrides,
  } as SiteRulesLookup;
}

describe('Site rules helpers (ADR-0030 §3, §4)', () => {
  it('lists how applied site rules differ from the account rules, and nothing otherwise', () => {
    expect(siteRulesDifferences(lookup())).toEqual(['Minimum length: 16 → 12', 'Maximum length: 128 → 12']);
    expect(siteRulesDifferences(lookup({ status: 'SWITCHED_OFF' }))).toEqual([]);
    expect(siteRulesDifferences(lookup({ status: 'NOT_LISTED', site: null }))).toEqual([]);
  });

  it('generates only from 8 characters up', () => {
    expect(browserCanGenerate({ ...accountRules, maxLength: 8 })).toBe(true);
    expect(browserCanGenerate({ ...accountRules, maxLength: 7 })).toBe(false);
  });

  it('passes on only https change-password links', () => {
    expect(changePasswordLink(lookup())).toBe('https://devstore.cn/.well-known/change-password');
    for (const url of ['http://devstore.cn/', 'javascript:alert(1)', 'data:text/html,x', 'not a url', '', null]) {
      expect(changePasswordLink({ changePasswordUrl: url })).toBeNull();
    }
    expect(changePasswordLink(null)).toBeNull();
  });
});
