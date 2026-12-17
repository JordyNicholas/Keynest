import vectors from '../../../../../../libs/keynest-policy/src/test/resources/vectors/password-policy-checks.json';
import { generateBrowserPassword } from './browser-password-generator';
import { CharacterSets, CheckedRules, effectiveAllowed, longestRun, policyViolations, setCharacters } from './character-rules';
import { defaultCharacterSelection } from './password-options';
import { describeSet, previewBuiltInPolicy } from './password-policy-checks';

type Vector = {
  name: string;
  generate?: boolean;
  username?: string;
  policy: Partial<CheckedRules>;
  checks: { password: string; violations: string[] }[];
};

function rulesOf(vector: Vector): CheckedRules {
  return { bannedSubstrings: [], ...vectors.defaults, ...vector.policy } as CheckedRules;
}

describe('Version 2 password rules in the browser', () => {
  const cases = vectors.cases as Vector[];

  it('gives the same violations as the Java policy library for every shared check', () => {
    let checked = 0;
    for (const vector of cases) {
      const rules = rulesOf(vector);
      for (const check of vector.checks) {
        expect(new Set(policyViolations(check.password, rules, vector.username)), `${vector.name}: ${check.password}`)
          .toEqual(new Set(check.violations));
        checked++;
      }
    }
    expect(checked).toBeGreaterThanOrEqual(20);
  });

  it('generates passwords that pass every shared policy marked for generation', () => {
    for (const vector of cases.filter(({ generate }) => generate)) {
      const rules = rulesOf(vector);
      const length = Math.min(rules.maxLength, Math.max(rules.minLength, 8));
      for (let attempt = 0; attempt < 25; attempt++) {
        const password = generateBrowserPassword(length, defaultCharacterSelection, '', {
          minLength: rules.minLength, maxLength: rules.maxLength, excludeAmbiguous: rules.excludeAmbiguous,
          bannedSubstrings: rules.bannedSubstrings, bannedRegexes: rules.bannedRegexes ?? [],
          username: vector.username ?? '', forbidUsernameSubstring: rules.forbidUsernameSubstring,
          forbidWhitespace: rules.forbidWhitespace, characterSets: rules.characterSets,
          maxConsecutive: rules.maxConsecutive, minCategories: rules.minCategories,
          requiredGroups: { lower: rules.requireLower, upper: rules.requireUpper, digits: rules.requireDigit, symbols: rules.requireSymbol },
        });
        expect(password.length, vector.name).toBe(length);
        expect(policyViolations(password, rules, vector.username), `${vector.name}: ${password}`).toEqual([]);
      }
    }
  });

  it('places one character for each category the count needs, even when one symbol is allowed', () => {
    const characterSets: CharacterSets = { allowed: ['lower', 'upper', 'digit', { custom: '!' }] };
    const rules = { ...rulesOf({ name: 'categories', policy: {}, checks: [] }), maxLength: 8, minCategories: 4, characterSets };
    for (let attempt = 0; attempt < 200; attempt++) {
      const password = generateBrowserPassword(8, defaultCharacterSelection, '', {
        minLength: 8, maxLength: 8, minCategories: 4, characterSets, bannedSubstrings: [], bannedRegexes: [],
        requiredGroups: { lower: false, upper: false, digits: false, symbols: false },
      });
      expect(policyViolations(password, rules), password).toEqual([]);
    }
  });

  it('keeps a keyword inside the allowed characters', () => {
    const characterSets: CharacterSets = { allowed: ['lower', 'digit'] };
    for (let attempt = 0; attempt < 20; attempt++) {
      const password = generateBrowserPassword(20, defaultCharacterSelection, 'Secure', { characterSets, maxConsecutive: 2 });
      expect(password).toMatch(/^[a-z0-9]{20}$/);
      expect(password).toMatch(/[s5][e3]cur[e3]/);
      expect(longestRun(password)).toBeLessThanOrEqual(2);
    }
    expect(() => generateBrowserPassword(20, defaultCharacterSelection, 'abc', { characterSets: { allowed: ['digit'] } }))
      .toThrowError(/keyword needs/);
  });

  it('refuses rules no password can meet', () => {
    expect(() => generateBrowserPassword(10, defaultCharacterSelection, '', {
      characterSets: { allowed: ['lower'], required: [['digit']] },
    })).toThrowError(/does not allow/);
    expect(() => generateBrowserPassword(8, defaultCharacterSelection, '', {
      characterSets: { allowed: ['digit'] }, excludeAmbiguous: true, maxConsecutive: 1,
      bannedSubstrings: ['2', '3', '4', '5', '6', '7', '8', '9'],
    })).toThrowError(/conflicts/);
    expect(() => generateBrowserPassword(8, defaultCharacterSelection, '', {
      characterSets: { allowed: [{ custom: ' ' }] }, forbidWhitespace: true,
    })).toThrowError(/no characters/);
  });

  it('applies a run limit to version 1 rules too', () => {
    const digits = { lower: false, upper: false, digits: true, symbols: false };
    for (let attempt = 0; attempt < 20; attempt++) {
      expect(longestRun(generateBrowserPassword(30, digits, '', { maxConsecutive: 1 }))).toBe(1);
    }
  });

  it('reads sets as the Java library does', () => {
    expect(setCharacters(['digit', { custom: '-a' }, { custom: 'a_' }])).toBe('-0123456789_a');
    expect(effectiveAllowed({ characterSets: { allowed: ['digit', 'special'] }, excludeAmbiguous: true, forbidWhitespace: true }))
      .not.toMatch(/[ 01]/);
    expect(effectiveAllowed({ characterSets: null, excludeAmbiguous: false, forbidWhitespace: false })).toBeNull();
    expect(describeSet(['lower', 'digit', { custom: '- ' }])).toBe('lowercase letters, numbers and - space');
  });

  it('shows the version 2 checks before the API confirms them', () => {
    const rules = rulesOf(cases[1]);
    const checks = previewBuiltInPolicy('abcDEF12@@x', { ...rules, bannedSubstrings: [...rules.bannedSubstrings] } as never);
    const byId = Object.fromEntries(checks.map((check) => [check.id, check.met]));
    expect(byId['password.char_not_allowed']).toBe(false);
    expect(byId['password.require_set']).toBe(false);
    expect(byId['password.max_consecutive']).toBe(true);
  });
});
