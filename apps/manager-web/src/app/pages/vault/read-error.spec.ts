import examples from './read-error-examples.json';
import { NOTHING_SAID, siteSaidError, stated } from './fix-rules';
import { errorTextProblem, holdsAddress, nothingRead, readErrorFailure, saidFrom } from './read-error';

const neutral = { uppercase: 'ALLOWED', lowercase: 'ALLOWED', digit: 'ALLOWED', symbol: 'ALLOWED', letterRequired: false,
  digitOrSymbolRequired: false, symbolsAllowed: 'ANY', spaces: 'NOT_MENTIONED' };

describe('Reading a website’s error (ADR-0046 §4)', () => {
  it('refuses the same texts with an address as the server, and no other', () => {
    expect(examples.refused.filter((text) => !holdsAddress(text))).toEqual([]);
    expect(examples.accepted.filter((text) => holdsAddress(text))).toEqual([]);
  });

  it('stays quick on text made to be slow', () => {
    const started = Date.now();
    for (const part of ['a.', 'a-', '1.a', 'a@', 'a._%+\'-', 'www.', 'a+']) holdsAddress(part.repeat(Math.floor(1000 / part.length)));
    expect(Date.now() - started).toBeLessThan(2000);
  });

  it('refuses nothing, too much, the form’s password or username, and addresses, before anything is sent', () => {
    expect(errorTextProblem(' \n', [])).toContain('Paste the website’s error first');
    expect(errorTextProblem('x'.repeat(1001), [])).toContain('1,000');
    expect(errorTextProblem('x'.repeat(1000), [])).toBeNull();
    expect(errorTextProblem('“Synthetic-Pass” is too long', ['synthetic-pass', 'pat'])).toContain('password or username');
    expect(errorTextProblem('Dear SyntheticName, too long', ['', 'syntheticname'])).toContain('password or username');
    expect(errorTextProblem('The pat is too short to count', ['pat'])).toBeNull();
    expect(errorTextProblem('Too long, pat@example.com', [])).toContain('email address or a link');
  });

  it('fills in every field of the form, and the form says the same back', () => {
    const read = { ...neutral, minLength: 8, maxLength: 18, uppercase: 'REQUIRED', lowercase: 'NOT_ALLOWED', digit: 'REQUIRED', symbol: 'REQUIRED',
      letterRequired: true, symbolsAllowed: 'ONLY_LISTED', symbolsList: '!#%', requiredSymbolsList: '!', spaces: 'NOT_ALLOWED', maxConsecutive: 2 };
    const said = saidFrom(read);
    expect(said).toEqual({ minLength: '8', maxLength: '18', needs: ['uppercase', 'digit', 'symbol', 'letter'], refuses: ['lowercase', 'space'],
      refusedSymbols: '', onlySymbols: '!#%', requiredSymbols: '!', maxConsecutive: '2' });
    expect(siteSaidError(said)).toBeNull();
    expect({ ...neutral, letterRequired: false, ...stated(said) }).toEqual(read);
  });

  it('keeps refused symbols, and a number or a symbol, apart', () => {
    const read = { ...neutral, digitOrSymbolRequired: true, symbolsAllowed: 'ANY_EXCEPT_LISTED', symbolsList: '<>&', requiredSymbolsList: '!?' };
    const said = saidFrom(read);
    expect(said).toMatchObject({ needs: ['digitOrSymbol'], refusedSymbols: '<>&', onlySymbols: '', requiredSymbols: '!?' });
    expect({ ...neutral, ...stated(said) }).toEqual(read);
  });

  it('takes nothing that the form doesn’t know', () => {
    expect(saidFrom(undefined)).toEqual(NOTHING_SAID);
    expect(saidFrom({ minLength: '8', maxLength: 1.5, symbolsAllowed: 'ONLY_LISTED', symbolsList: 'call 555 <b>#</b>', letterRequired: 'yes',
      uppercase: 'SOMETIMES' })).toEqual({ ...NOTHING_SAID, onlySymbols: '<>#</>' });
  });

  it('says what to do next when nothing came back', () => {
    expect(nothingRead('NO_RULES', 'Gemini')).toContain('Gemini found no rule');
    expect(nothingRead('UNREADABLE', 'Gemini')).toContain('fill in the form below');
    for (const code of ['AI_CREDENTIAL_INVALID', 'AI_DISABLED', 'AI_PROVIDER_UNSUPPORTED', 'AI_INVALID_OUTPUT', 'AI_RATE_LIMITED', 'AI_INVALID_REQUEST', 'AI_TIMEOUT'])
      expect(readErrorFailure(400, code, 'Gemini')).not.toContain('couldn’t read the error');
    expect(readErrorFailure(502, 'AI_UNAVAILABLE', 'Gemini')).toContain('fill in the form below');
  });
});
