import { afterEach, describe, expect, it } from 'vitest';
import { RawPage, buildReading, pageOrigin, readPasswordFields, rulesFor } from '../src/reading';
import signUp from './fixtures/sign-up.html?raw';
import lengthsOnly from './fixtures/lengths-only.html?raw';
import noRules from './fixtures/no-rules.html?raw';
import unusable from './fixtures/unusable.html?raw';

const NOW = 1_766_000_000_000;

function load(html: string): void {
  document.body.innerHTML = html;
}

function onPage(page: RawPage, href = 'https://shop.example/register'): RawPage {
  return { ...page, href };
}

afterEach(() => {
  document.body.innerHTML = '';
});

describe('reading a fixture page', () => {
  it('reads the declared rules of visible password fields and their form, once per distinct field', () => {
    load(signUp);
    const page = readPasswordFields();
    expect(page.fields).toHaveLength(2);
    expect(page.fields.every((field) => field.form === 'signup')).toBe(true);
    const outcome = buildReading(onPage(page), NOW);
    expect(outcome).toEqual({
      ok: true,
      unusable: 0,
      more: false,
      reading: {
        type: 'keynest-companion-reading',
        version: 1,
        origin: 'https://shop.example',
        readAt: NOW,
        fields: [{ form: 'signup', rules: 'minlength: 12; required: lower; required: upper; required: digit; allowed: ascii-printable;' }],
      },
    });
  });

  it('never reads what was typed into a field', () => {
    load(signUp + lengthsOnly + noRules);
    const read = JSON.stringify(readPasswordFields().fields);
    expect(read).not.toContain('typed-secret');
  });

  it('turns minlength and maxlength into rules when no passwordrules is declared', () => {
    load(lengthsOnly);
    const outcome = buildReading(onPage(readPasswordFields()), NOW);
    expect(outcome.ok && outcome.reading.fields).toEqual([{ form: null, rules: 'minlength: 10; maxlength: 64;' }]);
  });

  it('sends nothing for a page that declares no rules', () => {
    load(noRules);
    expect(buildReading(onPage(readPasswordFields()), NOW)).toEqual({ ok: false, reason: 'no_rules', unusable: 0 });
  });

  it('leaves out rules Manager Web would refuse and keeps the usable ones', () => {
    load(unusable);
    const outcome = buildReading(onPage(readPasswordFields()), NOW);
    expect(outcome).toMatchObject({ ok: true, unusable: 1 });
    expect(outcome.ok && outcome.reading.fields).toEqual([{ form: 'spaced form', rules: 'maxlength: 16;' }]);
  });

  it('reads at most 10 fields and says there were more', () => {
    load(Array.from({ length: 12 }, (_, i) => `<input type="password" minlength="${i + 8}" />`).join(''));
    const page = readPasswordFields();
    expect(page.fields).toHaveLength(10);
    expect(page.more).toBe(true);
    const outcome = buildReading(onPage(page), NOW);
    expect(outcome.ok && outcome.reading.fields).toHaveLength(10);
    expect(outcome.ok && outcome.more).toBe(true);
  });

  it('counts a rule over 2,048 characters as unusable even with spaces around it', () => {
    load(`<input type="password" passwordrules="${' '.repeat(10)}minlength: 8; ${'required: lower; '.repeat(130)}" />`);
    const page = readPasswordFields();
    expect(page.fields[0]!.passwordRules!.length).toBe(2049);
    expect(buildReading(onPage(page), NOW)).toEqual({ ok: false, reason: 'no_rules', unusable: 1 });
  });

  it('is not fooled by a form control named getAttribute', () => {
    load('<form name="real"><input name="getAttribute" /><input type="password" minlength="9" /></form>');
    expect(readPasswordFields().fields).toEqual([{ form: 'real', passwordRules: null, minLength: '9', maxLength: null }]);
  });
});

describe('what may be sent', () => {
  it('takes only https pages, or http://localhost for development', () => {
    expect(pageOrigin('https://Shop.Example:8443/a?b#c')).toBe('https://shop.example:8443');
    expect(pageOrigin('http://localhost:4200/x')).toBe('http://localhost:4200');
    expect(pageOrigin('http://shop.example/')).toBeNull();
    expect(pageOrigin('http://127.0.0.1/')).toBeNull();
    expect(pageOrigin('https://[::1]/')).toBeNull();
    expect(pageOrigin('file:///tmp/a.html')).toBeNull();
    expect(pageOrigin('chrome://settings')).toBeNull();
    expect(pageOrigin('not a url')).toBeNull();
    expect(buildReading({ href: 'http://shop.example/', fields: [{ form: null, passwordRules: 'minlength: 8;', minLength: null, maxLength: null }], more: false }, NOW))
      .toEqual({ ok: false, reason: 'not_https', unusable: 0 });
  });

  it('keeps rules to 2,048 printable ASCII characters and form names to 200', () => {
    const long = `minlength: 8; ${'required: lower; '.repeat(200)}`.trim();
    expect(long.length).toBeGreaterThan(2048);
    const page: RawPage = {
      href: 'https://shop.example/',
      more: false,
      fields: [
        { form: 'x'.repeat(300), passwordRules: long, minLength: null, maxLength: null },
        { form: 'x'.repeat(300), passwordRules: 'minlength: 8;\n', minLength: null, maxLength: null },
      ],
    };
    const outcome = buildReading(page, NOW);
    expect(outcome).toMatchObject({ ok: true, unusable: 1 });
    expect(outcome.ok && outcome.reading.fields).toEqual([{ form: 'x'.repeat(200), rules: 'minlength: 8;' }]);
  });

  it('prefers a declared passwordrules over the length attributes', () => {
    expect(rulesFor({ form: null, passwordRules: ' maxlength: 20; ', minLength: '8', maxLength: '30' })).toBe('maxlength: 20;');
    expect(rulesFor({ form: null, passwordRules: null, minLength: ' 8 ', maxLength: null })).toBe('minlength: 8;');
    expect(rulesFor({ form: null, passwordRules: null, minLength: '1e3', maxLength: '0' })).toBeNull();
  });
});
