import { correctionChanges, correctionFailure, gaveWayLines, NOTHING_SAID, RulesCorrection, RulesShape, siteSaidError, SiteSaid, stated, stillFits, weakerThanAccount } from './fix-rules';

const said = (part: Partial<SiteSaid>): SiteSaid => ({ ...NOTHING_SAID, ...part });
const printable: RulesShape = { minLength: 16, maxLength: 128,
  characterSets: { allowed: ['upper', 'lower', 'digit', 'special'], required: [['lower'], ['digit']] }, maxConsecutive: null };
const answer = (part: Partial<RulesCorrection>): RulesCorrection => ({ rules: 'maxlength: 18;', changed: true, gaveWay: [],
  item: printable, before: printable, after: printable, notKept: [], ...part });

describe('Fix the rules: what the website said (ADR-0046 §2)', () => {
  it('sends each part of the form as the field the server knows, and leaves out what nobody filled in', () => {
    expect(stated(said({ maxLength: ' 18 ' }))).toEqual({ maxLength: 18 });
    expect(stated(said({ minLength: '8', maxLength: '12', needs: ['lowercase', 'digit'], refuses: ['uppercase', 'space'], maxConsecutive: '2' })))
      .toEqual({ minLength: 8, maxLength: 12, lowercase: 'REQUIRED', digit: 'REQUIRED', uppercase: 'NOT_ALLOWED', spaces: 'NOT_ALLOWED', maxConsecutive: 2 });
    expect(stated(said({ needs: ['letter', 'digitOrSymbol'] }))).toEqual({ letterRequired: true, digitOrSymbolRequired: true });
    expect(stated(said({ refuses: ['symbol'] }))).toEqual({ symbol: 'NOT_ALLOWED' });
    expect(stated(said({ refusedSymbols: '# %' }))).toEqual({ symbolsAllowed: 'ANY_EXCEPT_LISTED', symbolsList: '# %' });
    expect(stated(said({ onlySymbols: '!_-' }))).toEqual({ symbolsAllowed: 'ONLY_LISTED', symbolsList: '!_-' });
  });

  it('asks for a symbol when the error lists the ones that count, unless a number would do too', () => {
    expect(stated(said({ requiredSymbols: '!@' }))).toEqual({ symbol: 'REQUIRED', requiredSymbolsList: '!@' });
    expect(stated(said({ requiredSymbols: '!@', needs: ['digitOrSymbol'] }))).toEqual({ digitOrSymbolRequired: true, requiredSymbolsList: '!@' });
  });

  it('says what is wrong with the form before anything is sent', () => {
    expect(siteSaidError(NOTHING_SAID)).toContain('Say what the website complained about');
    for (const maxLength of ['0', '1025', 'ten', '-4', '1.5', '1e3']) expect(siteSaidError(said({ maxLength }))).toContain('whole number from 1 to 1024');
    for (const maxConsecutive of ['0', '17', 'x']) expect(siteSaidError(said({ maxConsecutive }))).toContain('from 1 to 16');
    for (const refusedSymbols of ['hash', '12', '£', 'spaces and #', '# 1']) expect(siteSaidError(said({ refusedSymbols }))).toContain('Enter only the symbols themselves');
    expect(siteSaidError(said({ refusedSymbols: '#', onlySymbols: '!' }))).toContain('not both');
    expect(siteSaidError(said({ needs: ['digit'], refuses: ['digit'] }))).toContain('both need something and refuse it');
    expect(siteSaidError(said({ refuses: ['symbol'], requiredSymbols: '!' }))).toContain('both need something and refuse it');
    for (const symbols of ['-', '/', '[]', '`', '~', '"']) expect(siteSaidError(said({ refusedSymbols: symbols }))).toBeNull();
    expect(siteSaidError(said({ maxLength: '18' }))).toBeNull();
  });
});

describe('Fix the rules: what changes, in words', () => {
  it('names changed lengths and a repeat limit, and nothing that stayed', () => {
    expect(correctionChanges(answer({ after: { ...printable, maxLength: 18 } }))).toEqual(['Longest length: 128 → 18']);
    expect(correctionChanges(answer({ after: { ...printable, minLength: 20, maxConsecutive: 2 } })))
      .toEqual(['Shortest length: 16 → 20', 'The same character in a row: no limit → at most 2']);
    expect(correctionChanges(answer({ changed: false }))).toEqual([]);
  });

  it('counts the same characters written in another way as no change', () => {
    const custom: RulesShape = { ...printable, characterSets: {
      allowed: ['lower', 'upper', { custom: ' !"#$%&\'()*+,-./:;<=>?@[\\]^_`{|}~' }, { custom: '9876543210' }],
      required: [['digit'], [{ custom: 'abcdefghijklmnopqrstuvwxyz' }]] } };
    expect(correctionChanges(answer({ changed: false, after: custom }))).toEqual([]);
    // Should the server ever see a change that these words can't tell, the page doesn't hide it.
    expect(correctionChanges(answer({ after: custom }))).toEqual([expect.stringContaining('Which characters a password must include')]);
  });

  it('names a whole kind that goes, and single symbols one by one', () => {
    expect(correctionChanges(answer({ after: { ...printable, characterSets: { ...printable.characterSets, allowed: ['lower', 'upper', 'digit'] } } })))
      .toEqual(['No longer used: symbols, spaces']);
    const some = '!"$&\'()*+,-./:;<=>?@[\\]^_`{|}~ ';
    expect(correctionChanges(answer({ after: { ...printable, characterSets: { ...printable.characterSets, allowed: ['lower', 'upper', 'digit', { custom: some }] } } })))
      .toEqual(['No longer used: # %']);
  });

  it('names a whole kind without the look-alikes that the account leaves out', () => {
    const noLookAlikes: RulesShape = { ...printable, characterSets: { allowed: ['lower', { custom: 'ABCDEFGHJKLMNPQRSTUVWXYZ' }, { custom: '23456789' }], required: [['lower']] } };
    expect(correctionChanges(answer({ before: noLookAlikes, after: { ...noLookAlikes, characterSets: { allowed: ['lower', { custom: '23456789' }], required: [['lower']] } } })))
      .toEqual(['No longer used: uppercase letters']);
  });

  it('names what every password must now include, and what it no longer must', () => {
    expect(correctionChanges(answer({ after: { ...printable, characterSets: { allowed: printable.characterSets.allowed,
      required: [['digit'], ['upper', 'lower'], ['digit', { custom: '!@' }]] } } })))
      .toEqual(['Now always includes: a letter, a number or one of ! @', 'No longer always includes: a lowercase letter']);
    expect(correctionChanges(answer({ after: { ...printable, characterSets: { allowed: printable.characterSets.allowed,
      required: [['lower'], ['digit'], ['special']] } } }))).toEqual(['Now always includes: a symbol or a space']);
    // The Password Rules class for symbols holds the space: leaving it out is a change, and the page says so.
    const symbols = { custom: '!"#$%&\'()*+,-./:;<=>?@[\\]^_`{|}~' };
    const sets = (required: RulesShape['characterSets']['required']) => ({ ...printable, characterSets: { allowed: printable.characterSets.allowed, required } });
    expect(correctionChanges(answer({ before: sets([['special']]), after: sets([[symbols]]) })))
      .toEqual(['Now always includes: a symbol', 'No longer always includes: a symbol or a space']);
  });

  it('lists the old rules that had to go and the account rules that are weaker now', () => {
    expect(gaveWayLines(answer({ gaveWay: ['LENGTH', 'ALL'] }))).toEqual([
      'The old length limits contradict the website’s, so the website’s replace them.',
      'No password could meet the old rules and the website’s, so only the website’s are left.']);
    expect(weakerThanAccount(answer({ notKept: ['minLength', 'characterSets'] }))).toEqual(['Minimum length']);
  });

  it('tests a password against the corrected rules alone', () => {
    const item: RulesShape = { minLength: null, maxLength: 12, characterSets: { allowed: ['lower', 'digit'], required: [['digit']] }, maxConsecutive: 2 };
    expect(stillFits('abcdef1', answer({ item }))).toBe(true);
    expect(stillFits('abcdefghijkl1', answer({ item }))).toBe(false);
    expect(stillFits('abcdefg', answer({ item }))).toBe(false);
    expect(stillFits('abc111', answer({ item }))).toBe(false);
    expect(stillFits('ABC1', answer({ item }))).toBe(false);
    expect(stillFits('', answer({ item }))).toBe(false);
  });

  it('explains each refusal without showing a code', () => {
    expect(correctionFailure(400, 'item_rules.contradicts')).toContain('contradict each other');
    expect(correctionFailure(400, 'item_rules.cannot_apply')).toContain('together with your account rules');
    expect(correctionFailure(400, 'item_rules.nothing_stated')).toContain('Say what the website complained about');
    expect(correctionFailure(400, 'item_rules.switched_off')).toBe('Websites’ own rules are turned off in Account settings, so your account rules apply.');
    expect(correctionFailure(400, 'rules.unknown_class')).toContain('can’t read the rules this item has');
    for (const status of [0, 400, 401, 403, 404, 413, 429, 500]) expect(correctionFailure(status, undefined)).not.toMatch(/_|[0-9]{3}/);
  });
});
