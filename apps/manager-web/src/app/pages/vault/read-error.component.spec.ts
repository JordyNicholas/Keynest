import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { ItemRulesEditorComponent } from './item-rules-editor.component';

const settings = '/api/v1/account/password-policy';
const readError = '/api/v1/ai/rules/read-error';
const correct = '/api/v1/vault/item-rules/correct';
const gemini = { id: 'gemini', name: 'Google Gemini', model: 'gemini-test', tried: true };
const shape = (maxLength: number) => ({ minLength: 16, maxLength,
  characterSets: { allowed: ['upper', 'lower', 'digit', 'special'], required: [] }, maxConsecutive: null });
const corrected = { rules: 'allowed: ascii-printable; maxlength: 18;', changed: true, gaveWay: [], item: { ...shape(18), minLength: null },
  before: shape(128), after: shape(18), notKept: [] };
const stated = { maxLength: 18, uppercase: 'ALLOWED', lowercase: 'ALLOWED', digit: 'REQUIRED', symbol: 'ALLOWED', letterRequired: false,
  digitOrSymbolRequired: false, symbolsAllowed: 'ANY_EXCEPT_LISTED', symbolsList: '#%', spaces: 'NOT_ALLOWED' };
const errorText = 'Your password can’t be longer than 18 characters.';

describe('Reading a website’s error in Fix the rules (ADR-0046 §2 and §4)', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }] });
    TestBed.inject(AuthService).setSession('test-session', 'synthetic@example.test');
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => {
    http.verify();
    TestBed.inject(AuthService).clearSession();
  });

  type Editor = ComponentFixture<ItemRulesEditorComponent>;
  function open(offer: Record<string, unknown> = { aiRulesError: true, aiProviders: [gemini] }, inputs: Record<string, unknown> = {}): Editor {
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    for (const [name, value] of Object.entries({ url: 'https://shop.example.test/private-path', confirmed: 'minlength: 9; maxlength: 77;',
      secrets: () => ['synthetic-password', 'synthetic-name'], ...inputs })) fixture.componentRef.setInput(name, value);
    fixture.detectChanges();
    fixture.componentInstance.openFix();
    fixture.detectChanges();
    http.expectOne(settings).flush({ mode: 'default', ...offer });
    fixture.detectChanges();
    return fixture;
  }
  const part = (fixture: Editor) => fixture.nativeElement.querySelector('kn-fix-rules') as HTMLElement;
  const find = <T extends HTMLElement>(fixture: Editor, selector: string) => part(fixture).querySelector(selector) as T;
  function enter(fixture: Editor, selector: string, value: string) {
    const field = find<HTMLInputElement>(fixture, selector);
    field.value = value;
    field.dispatchEvent(new Event('input'));
    fixture.detectChanges();
  }
  function press(fixture: Editor, label: string) {
    Array.from(part(fixture).querySelectorAll('button')).find((button) => button.textContent?.includes(label))!.click();
    fixture.detectChanges();
  }
  function ask(fixture: Editor, text = errorText) {
    enter(fixture, '[name="siteError"]', text);
    enter(fixture, '[name="fixAiKey"]', 'synthetic-key');
    press(fixture, 'Read the error');
  }

  it('isn’t there unless the server offers it: the form works without AI', () => {
    for (const offer of [{}, { aiProviders: [gemini], aiRulesError: false }, { aiRulesError: true }]) {
      const fixture = open(offer);
      expect(part(fixture).querySelector('kn-read-error')).toBeNull();
      expect(part(fixture).textContent).toContain('This uses no AI, and nothing you enter here leaves your Keynest server.');
      expect(part(fixture).textContent).toContain('Correct the rules');
      fixture.destroy();
      TestBed.inject(AuthService).setSession(`test-session-${Object.keys(offer).length}-${Math.random()}`, 'synthetic@example.test');
    }
  });

  it('sends only the pasted error, fills in the form and goes straight on to the corrected rules', () => {
    const fixture = open();
    expect(part(fixture).textContent).toContain('Nobody has tested reading website errors with this provider and model yet');
    expect(part(fixture).textContent).toContain('Only the text above goes to Google Gemini, with your key');
    ask(fixture);
    const request = http.expectOne(readError);
    expect(request.request.body).toEqual({ providerId: 'gemini', text: errorText });
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('synthetic-key');
    expect(find<HTMLInputElement>(fixture, '[name="fixAiKey"]').value).toBe('');
    expect(part(fixture).textContent).toContain('Asking Google Gemini…');
    request.flush({ found: true, stated, rules: 'maxlength: 18;' });
    fixture.detectChanges();
    expect(find<HTMLInputElement>(fixture, '[name="fixMax"]').value).toBe('18');
    expect(find<HTMLInputElement>(fixture, '[name="fixNeeds-digit"]').checked).toBe(true);
    expect(find<HTMLInputElement>(fixture, '[name="fixRefuses-space"]').checked).toBe(true);
    expect(find<HTMLInputElement>(fixture, '[name="fixRefusedSymbols"]').value).toBe('#%');
    expect(part(fixture).textContent).toContain('Google Gemini filled in the form from the error.');
    const correction = http.expectOne(correct);
    expect(correction.request.body).toEqual({ itemRules: 'minlength: 9; maxlength: 77;',
      stated: { maxLength: 18, digit: 'REQUIRED', symbolsAllowed: 'ANY_EXCEPT_LISTED', symbolsList: '#%', spaces: 'NOT_ALLOWED' } });
    correction.flush(corrected);
    fixture.detectChanges();
    expect(part(fixture).textContent).toContain('Longest length: 128 → 18');
    expect(fixture.componentInstance.confirmed()).toBe('minlength: 9; maxlength: 77;');
    press(fixture, 'Use these rules for this item');
    expect(fixture.componentInstance.confirmed()).toBe(corrected.rules);
    expect(find<HTMLTextAreaElement>(fixture, '[name="siteError"]').value).toBe('');
    expect(part(fixture).textContent).not.toContain('filled in the form');
  });

  it('lets the owner change what was filled in, and corrects from that', () => {
    const fixture = open();
    ask(fixture);
    http.expectOne(readError).flush({ found: true, stated });
    http.expectOne(correct).flush(corrected);
    fixture.detectChanges();
    enter(fixture, '[name="fixMax"]', '20');
    expect(part(fixture).querySelector('.result')).toBeNull();
    press(fixture, 'Correct the rules');
    expect(http.expectOne(correct).request.body.stated.maxLength).toBe(20);
  });

  it('drops an answer that arrives after the owner went on by hand', () => {
    const fixture = open();
    ask(fixture);
    const late = http.expectOne(readError);
    enter(fixture, '[name="fixMax"]', '12');
    expect(late.cancelled).toBe(true);
    expect(find<HTMLInputElement>(fixture, '[name="fixMax"]').value).toBe('12');
    expect(part(fixture).textContent).not.toContain('Asking Google Gemini…');
    ask(fixture);
    const second = http.expectOne(readError);
    press(fixture, 'Correct the rules');
    expect(second.cancelled).toBe(true);
    expect(http.expectOne(correct).request.body.stated).toEqual({ maxLength: 12 });
  });

  it('forgets what the last error filled in when another is read, but not what the owner entered', () => {
    const fixture = open();
    enter(fixture, '[name="fixMin"]', '10');
    ask(fixture);
    const first = http.expectOne(readError);
    expect(find<HTMLInputElement>(fixture, '[name="fixMin"]').value).toBe('10');
    first.flush({ found: true, stated });
    http.expectOne(correct).flush(corrected);
    fixture.detectChanges();
    ask(fixture, 'Another error');
    expect(find<HTMLInputElement>(fixture, '[name="fixMax"]').value).toBe('');
    expect(part(fixture).querySelector('.result')).toBeNull();
    http.expectOne(readError).flush({ found: false, reason: 'NO_RULES' });
    fixture.detectChanges();
    expect(part(fixture).textContent).toContain('Google Gemini found no rule in this error that Keynest can set.');
  });

  it('refuses the form’s password or username, an address and a missing key without a request', () => {
    const fixture = open();
    for (const [text, message] of [['', 'Paste the website’s error first'], ['Synthetic-Password is too long', 'password or username'],
      ['Hi synthetic-name, too long', 'password or username'], ['Hi pat@example.com, too long', 'email address or a link'],
      ['See https://example.com', 'email address or a link']]) {
      ask(fixture, text);
      expect(part(fixture).querySelector('.read-error-problem')?.textContent).toContain(message);
    }
    enter(fixture, '[name="siteError"]', errorText);
    press(fixture, 'Read the error');
    expect(part(fixture).textContent).toContain('Enter the Google Gemini API key without spaces.');
    http.expectNone(readError);
  });

  it('keeps the form ready when the provider fails', () => {
    const fixture = open();
    enter(fixture, '[name="fixMax"]', '18');
    ask(fixture);
    http.expectOne(readError).flush({ error: 'AI_TIMEOUT' }, { status: 504, statusText: 'Gateway Timeout' });
    fixture.detectChanges();
    expect(part(fixture).querySelector('[role="alert"]')?.textContent).toContain('took too long');
    expect(find<HTMLInputElement>(fixture, '[name="fixMax"]').value).toBe('18');
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush(corrected);
  });

  it('asks which provider first, clears a key typed for another one, and sends none to a server that needs none', () => {
    const home = { id: 'custom-home', name: 'Home computer', model: 'small', needsKey: false, ownServer: 'private' };
    const openai = { id: 'openai', name: 'OpenAI', model: 'test' };
    const fixture = open({ aiRulesError: true, aiProviders: [gemini, openai, home] });
    enter(fixture, '[name="siteError"]', errorText);
    press(fixture, 'Read the error');
    expect(part(fixture).textContent).toContain('Choose an AI provider first.');
    const choose = (id: string) => {
      const select = find<HTMLSelectElement>(fixture, '[name="fixProvider"]');
      select.value = id;
      select.dispatchEvent(new Event('change'));
      fixture.detectChanges();
    };
    choose('gemini');
    expect(part(fixture).textContent).not.toContain('Choose an AI provider first.');
    enter(fixture, '[name="fixAiKey"]', 'synthetic-key');
    choose('openai');
    expect(part(fixture).textContent).toContain('Your OpenAI API key');
    expect(find<HTMLInputElement>(fixture, '[name="fixAiKey"]').value).toBe('');
    choose('custom-home');
    press(fixture, 'Read the error');
    const request = http.expectOne(readError);
    expect(request.request.body).toEqual({ providerId: 'custom-home', text: errorText });
    expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
  });

  it('reads the error, not the whole form, when Enter is pressed in the key field', () => {
    const fixture = open();
    enter(fixture, '[name="siteError"]', errorText);
    enter(fixture, '[name="fixAiKey"]', 'synthetic-key');
    const pressed = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
    find(fixture, '[name="fixAiKey"]').dispatchEvent(pressed);
    fixture.detectChanges();
    expect(pressed.defaultPrevented).toBe(true);
    http.expectOne(readError);
    http.expectNone(correct);
  });

  it('fits a phone, with every control labelled and large enough to press', () => {
    const fixture = open({ aiRulesError: true, aiProviders: [gemini, { id: 'openai', name: 'OpenAI', model: 'a-model-with-quite-a-long-name-2027-01-01' }] });
    fixture.nativeElement.style.cssText = 'display: block; inline-size: 288px';
    const select = find<HTMLSelectElement>(fixture, '[name="fixProvider"]');
    select.value = 'openai';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    const host = part(fixture).querySelector('kn-read-error') as HTMLElement;
    expect(host.scrollWidth).toBeLessThanOrEqual(host.clientWidth + 1);
    const fields = Array.from(host.querySelectorAll<HTMLInputElement>('textarea, select, input'));
    expect(fields).toHaveLength(3);
    for (const field of fields) expect(field.labels?.[0]?.textContent?.trim()).toBeTruthy();
    for (const control of [select, ...Array.from(host.querySelectorAll('button'))]) expect(control.getBoundingClientRect().height).toBeGreaterThanOrEqual(36);
  });
});

describe('Reading a website’s error with a saved AI key (ADR-0041 §9)', () => {
  const key = { providerId: 'gemini', providerName: 'Google Gemini', savedAt: '2026-12-31T10:00:00Z', lastUsedAt: null, refusedAt: null };

  it('sends the error with the saved key and never a key of its own', () => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }] });
    TestBed.inject(AuthService).setBrowserSession('synthetic@example.test', 'session-csrf');
    const http = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    fixture.componentRef.setInput('url', 'https://shop.example.test');
    fixture.detectChanges();
    fixture.componentInstance.openFix();
    fixture.detectChanges();
    http.expectOne(settings).flush({ mode: 'default', aiRulesError: true, aiProviders: [gemini] });
    http.expectOne('/api/v1/account/ai-keys').flush({ available: true, secondFactor: true, providers: [gemini], keys: [key], uses: 0,
      confirmation: { until: '2999-01-01T00:00:00Z', usesLeft: 50, saveUntil: null } });
    fixture.detectChanges();
    const host = fixture.nativeElement.querySelector('kn-read-error') as HTMLElement;
    expect(host.querySelector('[name="fixAiKey"]')).toBeNull();
    expect(host.textContent).toContain('Using your saved Google Gemini key.');
    host.querySelector('textarea')!.value = errorText;
    Array.from(host.querySelectorAll('button')).find((button) => button.textContent?.includes('Read the error'))!.click();
    const request = http.expectOne(readError);
    expect(request.request.body).toEqual({ providerId: 'gemini', text: errorText, savedKey: true });
    expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
    request.flush({ error: 'AI_SAVED_KEY_MISSING' }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    expect(host.textContent).toContain('Your saved Google Gemini key is gone, so nothing was sent.');
    http.match('/api/v1/account/ai-keys');
    http.verify();
    TestBed.inject(AuthService).clearSession();
  });
});
