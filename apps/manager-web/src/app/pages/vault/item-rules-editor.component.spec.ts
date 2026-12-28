import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { ItemRulesEditorComponent } from './item-rules-editor.component';

const settings = '/api/v1/account/password-policy';
const suggest = '/api/v1/ai/rules/suggest';
const rules = { minLength: 10, maxLength: 20, minCategories: 0, requireLower: true, requireUpper: false,
  requireDigit: true, requireSymbol: false, excludeAmbiguous: false, forbidWhitespace: false,
  forbidUsernameSubstring: true, bannedSubstrings: [], bannedRegexes: [] };

describe('Item rules editor: rules suggested from a site’s text (ADR-0039 §2)', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }] });
    TestBed.inject(AuthService).setSession('test-session', 'synthetic@example.test');
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => { http.verify();TestBed.inject(AuthService).clearSession(); });

  const openai = { id: 'openai', name: 'OpenAI' };
  function open(offered: boolean, secrets: string[] = [], providers: unknown = offered ? [openai] : undefined) {
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    fixture.componentRef.setInput('secrets', () => secrets);
    fixture.detectChanges();
    http.expectNone(settings);
    const details = fixture.nativeElement.querySelector('details') as HTMLDetailsElement;
    details.open = true;
    details.dispatchEvent(new Event('toggle'));
    fixture.detectChanges();
    http.expectOne(settings).flush({ id: 'keynest.default.v1', rules, aiRulesSuggest: offered, aiProviders: providers });
    fixture.detectChanges();
    return fixture;
  }

  function fill(fixture: ReturnType<typeof open>, text: string, key = 'synthetic-provider-key') {
    const area = fixture.nativeElement.querySelector('textarea[name=siteText]') as HTMLTextAreaElement;
    area.value = text;
    area.dispatchEvent(new Event('input'));
    (fixture.nativeElement.querySelector('input[name=aiKey]') as HTMLInputElement).value = key;
    const button = Array.from(fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>)
      .find((candidate) => candidate.textContent?.includes('Suggest rules'))!;
    button.click();
    fixture.detectChanges();
  }

  it('hides the area when the server doesn’t offer suggestions', () => {
    const fixture = open(false);
    expect(fixture.nativeElement.querySelector('textarea[name=siteText]')).toBeNull();
    expect(fixture.nativeElement.textContent).not.toContain('Suggest from the site’s text');
  });

  it('says what leaves Keynest, sends only the text with the key, and fills the field without applying it', () => {
    const fixture = open(true);
    expect(fixture.nativeElement.textContent).toContain('Only the text above goes to OpenAI, with your key');
    expect(fixture.nativeElement.textContent).toContain('Not this item’s name, address, username or password.');
    fill(fixture, 'Use 10 to 20 lowercase letters and numbers, with at least one number.');
    const request = http.expectOne(suggest);
    expect(request.request.body).toEqual({ providerId: 'openai',
      text: 'Use 10 to 20 lowercase letters and numbers, with at least one number.' });
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('synthetic-provider-key');
    expect((fixture.nativeElement.querySelector('input[name=aiKey]') as HTMLInputElement).value).toBe('');
    const canonical = 'minlength: 10; maxlength: 20; required: digit; allowed: lower, digit;';
    request.flush({ found: true, rules: canonical, converted: { rules, siteRules: canonical, notCarried: [], policyFile: null,
      notes: [], fromAccount: [], notKept: ['minLength'], accountProblems: [] } });
    fixture.detectChanges();
    expect((fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement).value).toBe(canonical);
    expect(fixture.componentInstance.confirmed()).toBeNull();
    expect(fixture.nativeElement.textContent).toContain('Weaker than your account rules: Minimum length.');
    expect(fixture.nativeElement.textContent).toContain('Nothing applies until you choose');
  });

  it('names the chosen provider, notes Gemini’s free tier and sends the chosen id (ADR-0040 §3)', () => {
    const fixture = open(true, [], [{ id: 'gemini', name: 'Google Gemini' }, openai]);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.textContent).toContain('Only the text above goes to Google Gemini, with your key');
    expect(host.textContent).toContain('so paste only the site’s public rules.');
    expect(host.querySelector('input[name=aiKey]')?.closest('label')?.textContent).toContain('Google Gemini API key');
    fill(fixture, '8 characters or more');
    const first = http.expectOne(suggest);
    expect(first.request.body.providerId).toBe('gemini');
    first.flush({ error: 'AI_RATE_LIMITED' }, { status: 429, statusText: 'Too Many Requests' });
    fixture.detectChanges();
    expect(host.textContent).toContain('quota with the provider is used up');
    const select = host.querySelector('select[name=aiProvider]') as HTMLSelectElement;
    const key = host.querySelector('input[name=aiKey]') as HTMLInputElement;
    key.value = 'typed-for-gemini';
    select.value = 'openai';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(key.value).toBe('');
    expect(host.textContent).toContain('Only the text above goes to OpenAI');
    expect(host.textContent).not.toContain('public rules');
    fill(fixture, '8 characters or more');
    const second = http.expectOne(suggest);
    expect(second.request.body.providerId).toBe('openai');
    second.flush({ error: 'AI_PROVIDER_AUTH_FAILED' }, { status: 502, statusText: 'Bad Gateway' });
    fixture.detectChanges();
    expect(host.textContent).toContain('OpenAI did not accept this key');
  });

  it('takes the key in a masked text field, which browsers don’t offer to save as a password', () => {
    const key = open(true).nativeElement.querySelector('input[name=aiKey]') as HTMLInputElement;
    expect(key.type).toBe('text');
    expect(getComputedStyle(key).getPropertyValue('-webkit-text-security')).toBe('disc');
    expect(key.getAttribute('autocomplete')).toBe('one-time-code');
    expect(key.getAttribute('spellcheck')).toBe('false');
    expect(key.hasAttribute('data-1p-ignore')).toBe(true);
  });

  it('keeps the key out of the item’s form, so no browser saves it as that item’s username', () => {
    const host: HTMLElement = open(true).nativeElement;
    const form = document.createElement('form');
    host.replaceWith(form);
    form.append(host);
    expect((host.querySelector('input[name=itemRules]') as HTMLInputElement).form).toBe(form);
    expect((host.querySelector('input[name=aiKey]') as HTMLInputElement).form).toBeNull();
    form.replaceWith(host);
  });

  it('hides the area when suggestions are on but no provider is offered', () => {
    const fixture = open(true, [], []);
    expect(fixture.nativeElement.querySelector('textarea[name=siteText]')).toBeNull();
  });

  it('refuses text that contains the form’s password or username before sending anything', () => {
    const fixture = open(true, ['Synthetic-Pass-42', 'owner-name']);
    fill(fixture, 'my password is synthetic-pass-42, rules: 8 characters');
    http.expectNone(suggest);
    expect(fixture.nativeElement.textContent).toContain('contains the password or username from this form');
    fill(fixture, 'Rules for OWNER-NAME: 8 characters');
    http.expectNone(suggest);
  });

  it('says plainly when the text gave no rules, and keeps the field as it was', () => {
    const fixture = open(true);
    fill(fixture, 'Welcome to our store!');
    http.expectOne(suggest).flush({ found: false });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('couldn’t turn this text into rules. You can type them instead.');
    expect((fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement).value).toBe('');
  });

  it('tells "no rules found" apart from an answer Keynest couldn’t read', () => {
    const fixture = open(true);
    fill(fixture, 'Welcome to our store!');
    http.expectOne(suggest).flush({ found: false, reason: 'NO_RULES' });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('OpenAI found no password rules in this text.');
    fill(fixture, 'Use 8 symbols');
    http.expectOne(suggest).flush({ found: false, reason: 'UNREADABLE' });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('OpenAI answered with rules Keynest couldn’t read');
  });
});
