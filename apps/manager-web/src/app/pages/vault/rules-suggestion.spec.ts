import { suggestionFailure, suggestionNone, suggestionNotes, suggestTextError, SUGGEST_TEXT_MAX_LENGTH } from './rules-suggestion';

const rules = { minLength: 10, maxLength: 20, minCategories: 0, requireLower: false, requireUpper: false,
  requireDigit: true, requireSymbol: false, excludeAmbiguous: false, forbidWhitespace: false,
  forbidUsernameSubstring: true, bannedSubstrings: [], bannedRegexes: [] };
const converted = (overrides: object = {}) => ({ rules, siteRules: null, notCarried: [], policyFile: null, notes: [],
  fromAccount: [], notKept: [], accountProblems: [], ...overrides });

describe('rules suggestion (ADR-0039 §2)', () => {
  it('refuses text that contains the form’s password or username, ignoring case', () => {
    const text = 'Passwords need 10 to 20 characters and a number.';
    expect(suggestTextError(text, ['Synthetic-Password-9', 'owner'])).toBeNull();
    expect(suggestTextError('use SYNTHETIC-password-9 here', ['Synthetic-Password-9'])).toContain('password or username');
    expect(suggestTextError('Hello Owner, 10 characters', ['', 'owner'])).toContain('password or username');
    // Values under 4 characters are too common to refuse on.
    expect(suggestTextError('a number', ['num'])).toBeNull();
    expect(suggestTextError('   ', [])).toContain('Paste');
    expect(suggestTextError('x'.repeat(SUGGEST_TEXT_MAX_LENGTH + 1), [])).toContain('2,048');
  });

  it('describes the suggestion with what is weaker, what can’t be carried and a short-password warning', () => {
    const notes = suggestionNotes({ found: true, rules: 'minlength: 10; maxlength: 20; required: digit;',
      converted: converted({ notKept: ['minLength', 'requireSymbol'], notCarried: ['bannedSubstrings'] }) });
    expect(notes.lines).toEqual(['Length: 10 to 20 characters', 'Needs a number']);
    expect(notes.weaker).toEqual(['Minimum length', 'Require symbols']);
    expect(suggestionNotes({ found: true, rules: 'allowed: lower, digit; required: digit;', converted: converted({
      rules: { ...rules, characterSets: { allowed: ['lower', 'digit'], required: [['digit']] } }, notKept: ['characterSets'] }) }))
      .toEqual(expect.objectContaining({ weaker: [], lines: expect.arrayContaining([expect.stringMatching(/^Allows only /),
        expect.stringMatching(/^Must include /)]) }));
    expect(notes.notCarried).toEqual(['Blocked strings']);
    expect(notes.short).toBe(false);
    expect(suggestionNotes({ found: true, rules: 'minlength: 6;', converted: converted({ rules: { ...rules, minLength: 6 } }) }).short)
      .toBe(true);
  });

  it('turns fixed failure codes into plain words', () => {
    expect(suggestionFailure(503, 'AI_DISABLED')).toContain('turned off');
    expect(suggestionFailure(502, 'AI_INVALID_OUTPUT')).toContain('couldn’t turn this text into rules');
    expect(suggestionFailure(400, 'AI_CREDENTIAL_INVALID')).toContain('did not accept this key');
    expect(suggestionFailure(500, undefined)).toContain('Try again later');
  });

  it('says why a suggestion found nothing, by the fixed reason', () => {
    expect(suggestionNone('NO_RULES', 'Google Gemini')).toContain('Google Gemini found no password rules');
    expect(suggestionNone('UNREADABLE', 'Google Gemini')).toContain('rules Keynest couldn’t read');
    expect(suggestionNone('NOT_USABLE')).toContain('can’t use them for an item');
    expect(suggestionNone(undefined)).toContain('couldn’t turn this text into rules');
  });
});
