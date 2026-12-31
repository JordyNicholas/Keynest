import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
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
    expect(fixture.nativeElement.textContent).not.toContain('Paste the website’s rules');
    // Without suggestions, the rules text is the way in, and it shows without another press.
    expect(fixture.nativeElement.querySelector('input[name=itemRules]').closest('.by-hand')).toBeNull();
    expect(fixture.nativeElement.textContent).toContain('Write the website’s rules');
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

  const canonical = 'minlength: 10; maxlength: 20; required: digit; allowed: lower, digit;';
  const suggested = { found: true, rules: canonical, converted: { rules, siteRules: canonical, notCarried: [], policyFile: null,
    notes: [], fromAccount: [], notKept: [], accountProblems: [] } };
  const button = (fixture: ReturnType<typeof open>, text: string) =>
    Array.from(fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>)
      .find((candidate) => candidate.textContent?.includes(text));

  it('asks for the pasted text first, says it isn’t the address, and keeps the rules text out of the way', () => {
    const fixture = open(true);
    const host: HTMLElement = fixture.nativeElement;
    const fields = Array.from(host.querySelectorAll<HTMLElement>('textarea, input')).map((field) => field.getAttribute('name'));
    expect(fields).toEqual(['siteText', 'aiKey', 'itemRules']);
    expect(host.textContent).toContain('Paste the text, not the website’s address.');
    expect(host.textContent).toContain('The rules show here in plain words');
    expect(host.querySelector<HTMLDetailsElement>('.by-hand')!.open).toBe(false);
    expect(button(fixture, 'Use these rules')).toBeUndefined();
  });

  it('shows the suggestion in plain words in step 2, moves the focus to it, and swaps the steps for the rules in use', async () => {
    const fixture = open(true);
    const host: HTMLElement = fixture.nativeElement;
    document.body.append(host);
    fill(fixture, 'Use 10 to 20 lowercase letters and numbers, with at least one number.');
    http.expectOne(suggest).flush(suggested);
    fixture.detectChanges();
    await fixture.whenStable();
    const result = host.querySelector<HTMLElement>('[aria-labelledby=rules-result]')!;
    expect(result.textContent).toContain('Length: 10 to 20 characters');
    expect(document.activeElement).toBe(result);
    expect(host.querySelector<HTMLDetailsElement>('.by-hand')!.open).toBe(false);

    button(fixture, 'Use these rules')!.click();
    fixture.detectChanges();
    await fixture.whenStable();
    expect(fixture.componentInstance.confirmed()).toBe(canonical);
    expect(document.activeElement?.id).toBe('rules-in-use');
    expect(host.querySelector('textarea')!.closest('[hidden]')).not.toBeNull();

    button(fixture, 'Change the rules')!.click();
    fixture.detectChanges();
    await fixture.whenStable();
    expect(host.querySelector('textarea')!.closest('[hidden]')).toBeNull();
    expect(document.activeElement?.id).toBe('rules-step-paste');
    expect(fixture.componentInstance.confirmed()).toBe(canonical);

    button(fixture, 'Stop using these rules')!.click();
    fixture.detectChanges();
    await fixture.whenStable();
    expect(fixture.componentInstance.confirmed()).toBeNull();
    expect(document.activeElement?.tagName).toBe('SUMMARY');
    host.remove();
  });

  it('doesn’t take the focus from a control the owner has moved to', async () => {
    const fixture = open(true);
    const host: HTMLElement = fixture.nativeElement;
    const other = document.createElement('input');
    document.body.append(host, other);
    fill(fixture, '10 to 20 characters');
    other.focus();
    http.expectOne(suggest).flush(suggested);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(document.activeElement).toBe(other);
    host.remove();
    other.remove();
  });

  /** The rotate form of an item with its own rules: the section is open without the owner opening it. */
  function saved() {
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    fixture.componentRef.setInput('saved', canonical);
    fixture.componentRef.setInput('confirmed', canonical);
    fixture.detectChanges();
    http.expectOne(settings).flush({ id: 'keynest.default.v1', rules, aiRulesSuggest: true, aiProviders: [openai] });
    fixture.detectChanges();
    return fixture;
  }
  const typeRules = (fixture: ReturnType<typeof open>, value: string) => {
    const field = fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement;
    field.value = value;
    field.dispatchEvent(new Event('input'));
    fixture.detectChanges();
  };

  it('keeps the section and the rules text open while the owner edits or clears a saved item’s rules', async () => {
    const fixture = saved();
    const section = fixture.nativeElement.querySelector('details.item-rules') as HTMLDetailsElement;
    button(fixture, 'Change the rules')!.click();
    fixture.detectChanges();
    typeRules(fixture, 'minlength: 12;');
    await fixture.whenStable();
    expect(section.open).toBe(true);
    typeRules(fixture, '');
    await fixture.whenStable();
    expect(section.open).toBe(true);
    expect((fixture.nativeElement.querySelector('.by-hand') as HTMLDetailsElement).open).toBe(true);
    expect(button(fixture, 'Stop using these rules')).toBeDefined();
  });

  it('offers Stop again after the owner stopped the saved rules, used new ones and edits those', () => {
    const fixture = saved();
    button(fixture, 'Stop using these rules')!.click();
    fixture.detectChanges();
    expect(button(fixture, 'Stop using these rules')).toBeUndefined();
    typeRules(fixture, 'minlength: 12;');
    button(fixture, 'Use these rules')!.click();
    fixture.detectChanges();
    button(fixture, 'Change the rules')!.click();
    fixture.detectChanges();
    typeRules(fixture, '');
    expect(button(fixture, 'Stop using these rules')).toBeDefined();
  });

  it('keeps rules in use as they are with Keep these rules', () => {
    const fixture = saved();
    button(fixture, 'Change the rules')!.click();
    fixture.detectChanges();
    button(fixture, 'Keep these rules')!.click();
    fixture.detectChanges();
    expect(fixture.componentInstance.confirmed()).toBe(canonical);
    expect(fixture.nativeElement.querySelector('textarea').closest('[hidden]')).not.toBeNull();
  });

  it('goes back to the saved rules from an edit', () => {
    const fixture = saved();
    button(fixture, 'Change the rules')!.click();
    fixture.detectChanges();
    typeRules(fixture, '');
    button(fixture, 'Keep the saved rules')!.click();
    fixture.detectChanges();
    expect(fixture.componentInstance.confirmed()).toBe(canonical);
    expect((fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement).value).toBe(canonical);
  });

  it('goes back to the saved rules after the owner stopped them', () => {
    const fixture = saved();
    button(fixture, 'Stop using these rules')!.click();
    fixture.detectChanges();
    expect(fixture.componentInstance.confirmed()).toBeNull();
    button(fixture, 'Keep the saved rules')!.click();
    fixture.detectChanges();
    expect(fixture.componentInstance.confirmed()).toBe(canonical);
    // Stop is offered again too, also while an edit waits.
    button(fixture, 'Change the rules')!.click();
    fixture.detectChanges();
    typeRules(fixture, '');
    expect(button(fixture, 'Stop using these rules')).toBeDefined();
  });

  it('moves the focus from refused rules to step 2, and doesn’t say an unsaved item keeps rules', async () => {
    const fixture = open(true);
    const host: HTMLElement = fixture.nativeElement;
    document.body.append(host);
    typeRules(fixture, 'minlength 12');
    button(fixture, 'Use these rules')!.click();
    fixture.detectChanges();
    await fixture.whenStable();
    expect(document.activeElement?.id).toBe('rules-in-use');
    // The add form drops refused rules and gives the reason together.
    fixture.componentInstance.confirmed.set(null);
    fixture.componentRef.setInput('refused', 'Keynest could not read these rules.');
    fixture.detectChanges();
    await fixture.whenStable();
    expect(host.textContent).toContain('Keynest didn’t use the new rules.');
    expect(host.textContent).not.toContain('This item keeps the rules it had.');
    expect(document.activeElement?.id).toBe('rules-step-check');
    host.remove();
  });

  it('drops a suggestion still on its way, and a typed key, once the owner uses rules', () => {
    const fixture = open(true);
    fill(fixture, '10 to 20 characters');
    const late = http.expectOne(suggest);
    typeRules(fixture, 'minlength: 12;');
    (fixture.nativeElement.querySelector('input[name=aiKey]') as HTMLInputElement).value = 'typed-not-sent';
    button(fixture, 'Use these rules')!.click();
    fixture.detectChanges();
    expect(late.cancelled).toBe(true);
    expect(fixture.componentInstance.confirmed()).toBe('minlength: 12;');
    expect((fixture.nativeElement.querySelector('input[name=aiKey]') as HTMLInputElement).value).toBe('');
  });

  it('keeps a result when nothing is sent, and drops its rules when the next text gives none', () => {
    const fixture = open(true);
    const host: HTMLElement = fixture.nativeElement;
    fill(fixture, 'First site: 10 to 20 characters');
    http.expectOne(suggest).flush(suggested);
    fixture.detectChanges();
    fill(fixture, 'Second site', '');
    http.expectNone(suggest);
    expect(host.textContent).toContain('What Keynest understood');
    fill(fixture, 'Second site');
    http.expectOne(suggest).flush({ found: false });
    fixture.detectChanges();
    expect(host.textContent).not.toContain('What Keynest understood');
    expect((host.querySelector('input[name=itemRules]') as HTMLInputElement).value).toBe('');
    expect(button(fixture, 'Use these rules')).toBeUndefined();
  });

  it('describes the result with its warnings, and waits for the server’s offer before showing the steps', () => {
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    const host: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    const details = host.querySelector('details') as HTMLDetailsElement;
    details.open = true;
    details.dispatchEvent(new Event('toggle'));
    fixture.detectChanges();
    expect(host.textContent).toContain('Loading…');
    expect(host.querySelector('input[name=itemRules]')).toBeNull();
    http.expectOne(settings).flush({ id: 'keynest.default.v1', rules, aiRulesSuggest: true, aiProviders: [openai] });
    fixture.detectChanges();
    fill(fixture, '6 to 20 characters');
    http.expectOne(suggest).flush({ ...suggested, converted: { ...suggested.converted, rules: { ...rules, minLength: 6 } } });
    fixture.detectChanges();
    expect(host.querySelector('#rules-result-lines')?.textContent).toContain('shorter than 8 characters');
  });

  it('says that saved rules stay when the server refuses new ones', () => {
    const fixture = saved();
    fixture.componentRef.setInput('refused', 'The minimum length is longer than the maximum.');
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('Keynest didn’t use the new rules.');
    expect(fixture.nativeElement.textContent).toContain('This item keeps the rules it had.');
  });

  it('lets the owner stop the saved item’s rules while an edit of them waits for confirmation', () => {
    const fixture = saved();
    fixture.detectChanges();
    const stopped = vi.fn();
    fixture.componentInstance.stopped.subscribe(stopped);
    const field = fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement;
    expect(field.value).toBe(canonical);
    field.value = 'minlength: 12;';
    field.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(fixture.componentInstance.confirmed()).toBeNull();
    expect(button(fixture, 'Use these rules')).toBeDefined();
    button(fixture, 'Stop using these rules')!.click();
    expect(stopped).toHaveBeenCalledOnce();
  });

  it('sends the text without a key to a server that needs none, and says where it runs (ADR-0042 §4)', () => {
    const own = { id: 'custom-0123456789abcdef012345678', name: 'Rented server', model: 'm', needsKey: false, ownServer: 'public' };
    const fixture = open(true, [], [own]);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('input[name=aiKey]')).toBeNull();
    expect(host.textContent).toContain('set up this server, on the public internet.');
    expect(host.textContent).toContain('Only the text above goes to Rented server, including');
    const area = host.querySelector('textarea[name=siteText]') as HTMLTextAreaElement;
    area.value = '8 characters or more';
    area.dispatchEvent(new Event('input'));
    fixture.componentInstance.suggest();
    const request = http.expectOne(suggest);
    expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
    expect(request.request.body).toEqual({ providerId: own.id, text: '8 characters or more' });
    request.flush({ found: false, reason: 'NO_RULES' });
    fixture.detectChanges();
    expect(host.textContent).toContain('Rented server found no password rules in this text.');
  });

  it('chooses none of two in advance, shows the chosen one’s notice and sends its id (ADR-0040 §3, ADR-0042 §1)', () => {
    const fixture = open(true, [], [{ id: 'gemini', name: 'Google Gemini', tried: true, notice: { company: 'Google',
      training: 'On the free tier, Google may use it.', keeps: '55 days.', place: 'Any country.',
      terms: 'https://ai.google.dev/gemini-api/terms', checkedOn: '2026-12-31' } }, openai]);
    const host: HTMLElement = fixture.nativeElement;
    const select = host.querySelector('select[name=aiProvider]') as HTMLSelectElement;
    expect(select.value).toBe('');
    expect(host.querySelector('input[name=aiKey]')).toBeNull();
    const area = host.querySelector('textarea[name=siteText]') as HTMLTextAreaElement;
    area.value = '8 characters or more';
    area.dispatchEvent(new Event('input'));
    fixture.componentInstance.suggest();
    fixture.detectChanges();
    http.expectNone(suggest);
    expect(host.querySelector('[role=alert]')?.textContent).toContain('Choose an AI provider first.');
    select.value = 'gemini';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(host.textContent).toContain('On the free tier, Google may use it.');
    expect(host.textContent).not.toContain('Not tried yet');
    expect(host.textContent).toContain('Only the text above goes to Google Gemini, with your key');
    expect(host.querySelector('input[name=aiKey]')?.closest('label')?.textContent).toContain('Google Gemini API key');
    fill(fixture, '8 characters or more');
    const first = http.expectOne(suggest);
    expect(first.request.body.providerId).toBe('gemini');
    first.flush({ error: 'AI_RATE_LIMITED' }, { status: 429, statusText: 'Too Many Requests' });
    fixture.detectChanges();
    expect(host.textContent).toContain('quota with the provider is used up');
    const key = host.querySelector('input[name=aiKey]') as HTMLInputElement;
    key.value = 'typed-for-gemini';
    select.value = 'openai';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(key.value).toBe('');
    expect(host.textContent).toContain('Only the text above goes to OpenAI');
    expect(host.textContent).not.toContain('On the free tier');
    expect(host.textContent).toContain('Not tried yet. Keynest hasn’t tried OpenAI with a real key yet.');
    expect(host.textContent).toContain('paste only the site’s public rules');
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
    const own = (host.querySelector('input[name=aiKey]') as HTMLInputElement).form!;
    expect(own).not.toBe(form);
    expect(own.elements.length).toBe(1);
    expect(own.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the key to their session files
    const saved = vi.fn();
    form.addEventListener('submit', saved);
    own.requestSubmit(); // what Enter in the key field does
    expect(saved).not.toHaveBeenCalled(); // or Enter would save the item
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
    // The way to type them opens.
    expect((fixture.nativeElement.querySelector('.by-hand') as HTMLDetailsElement).open).toBe(true);
  });

  it('opens the field to type the rules when Keynest can’t read the answer', () => {
    const fixture = open(true);
    fill(fixture, '8 to 12 characters');
    http.expectOne(suggest).flush({ error: 'AI_INVALID_OUTPUT' }, { status: 502, statusText: 'Bad Gateway' });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('You can type them instead.');
    expect((fixture.nativeElement.querySelector('.by-hand') as HTMLDetailsElement).open).toBe(true);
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

describe('Item rules editor: suggestions with a saved AI key (ADR-0041 §9)', () => {
  const key = { providerId: 'gemini', providerName: 'Google Gemini', savedAt: '2026-12-31T10:00:00Z', lastUsedAt: null, refusedAt: null };
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }] });
    TestBed.inject(AuthService).setBrowserSession('synthetic@example.test', 'session-csrf');
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => { http.verify();TestBed.inject(AuthService).clearSession(); });

  function open(keys: unknown[] = [key], aiProviders = [{ id: 'gemini', name: 'Google Gemini' }],
    confirmation: object | null = { until: '2999-01-01T00:00:00Z', usesLeft: 50, saveUntil: null }) {
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    fixture.detectChanges();
    http.expectNone('/api/v1/account/ai-keys');
    const details = fixture.nativeElement.querySelector('details') as HTMLDetailsElement;
    details.open = true;
    details.dispatchEvent(new Event('toggle'));
    fixture.detectChanges();
    http.expectOne(settings).flush({ rules, aiRulesSuggest: true, aiProviders });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('Loading…');
    http.expectOne('/api/v1/account/ai-keys').flush({ available: true, secondFactor: true, providers: aiProviders, keys, uses: 0, confirmation });
    fixture.detectChanges();
    return { fixture, host: fixture.nativeElement as HTMLElement };
  }
  function suggestFrom(host: HTMLElement, text: string) {
    const area = host.querySelector<HTMLTextAreaElement>('textarea[name=siteText]')!;
    area.value = text;
    area.dispatchEvent(new Event('input'));
    Array.from(host.querySelectorAll('button')).find((button) => button.textContent?.includes('Suggest rules'))!.click();
  }

  it('sends the text with the saved key and never a key of its own', () => {
    const { fixture, host } = open();
    expect(host.querySelector('input[name=aiKey]')).toBeNull();
    expect(host.textContent).toContain('Using your saved Google Gemini key.');
    expect(host.textContent).not.toContain('doesn’t keep it');
    suggestFrom(host, 'At least 10 characters.');
    const request = http.expectOne(suggest);
    expect(request.request.body).toEqual({ providerId: 'gemini', text: 'At least 10 characters.', savedKey: true });
    expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
    request.flush({ error: 'AI_SAVED_KEY_MISSING' }, { status: 409, statusText: 'Conflict' });
    http.expectOne('/api/v1/account/ai-keys').flush({ available: true, secondFactor: true, keys: [] });
    fixture.detectChanges();
    expect(host.textContent).toContain('Your saved Google Gemini key is gone, so nothing was sent.');
    expect(host.querySelector('input[name=aiKey]')).not.toBeNull();
    expect(host.querySelector<HTMLTextAreaElement>('textarea[name=siteText]')!.value).toBe('At least 10 characters.');
  });

  it('sends the text to the provider chosen at the press, whatever changes while Keynest checks the saved key', () => {
    const { fixture, host } = open([key], [{ id: 'gemini', name: 'Google Gemini' }, { id: 'openai', name: 'OpenAI' }], null);
    suggestFrom(host, 'At least 10 characters.');
    const select = host.querySelector<HTMLSelectElement>('select[name=aiProvider]')!;
    select.value = 'openai';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(host.textContent).not.toContain('Checking your saved key…'); // OpenAI has none
    const typed = host.querySelector<HTMLInputElement>('input[name=aiKey]')!;
    typed.value = 'typed-for-openai';
    http.expectOne('/api/v1/account/ai-keys').flush({ available: true, secondFactor: true, providers: [{ id: 'openai', name: 'OpenAI' }, { id: 'gemini', name: 'Google Gemini' }], keys: [key], uses: 0,
      confirmation: { until: '2999-01-01T00:00:00Z', usesLeft: 50, saveUntil: null } });
    const request = http.expectOne(suggest);
    expect(request.request.body).toEqual({ providerId: 'gemini', text: 'At least 10 characters.', savedKey: true });
    expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
    request.flush({ error: 'AI_SAVED_KEY_UNAVAILABLE' }, { status: 503, statusText: 'Service Unavailable' });
    fixture.detectChanges();
    expect(host.textContent).toContain('Keynest couldn’t open your saved key right now');
    // Back to Gemini: the key typed for OpenAI doesn't come along.
    select.value = 'gemini';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    host.querySelector<HTMLButtonElement>('.use-another-key')!.click();
    fixture.detectChanges();
    expect(host.querySelector<HTMLInputElement>('input[name=aiKey]')!.value).toBe('');
  });

  it('takes another key once and says it isn’t kept', () => {
    const { fixture, host } = open();
    host.querySelector<HTMLButtonElement>('.use-another-key')!.click();
    fixture.detectChanges();
    expect(host.textContent).toContain('doesn’t keep it');
    host.querySelector<HTMLInputElement>('input[name=aiKey]')!.value = 'synthetic-provider-key';
    suggestFrom(host, 'At least 10 characters.');
    const request = http.expectOne(suggest);
    expect(request.request.body).toEqual({ providerId: 'gemini', text: 'At least 10 characters.' });
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('synthetic-provider-key');
    request.flush({ found: false, reason: 'NO_RULES' });
    fixture.detectChanges();
    host.querySelector<HTMLButtonElement>('#rules-use-saved-key')!.click();
    fixture.detectChanges();
    expect(host.textContent).toContain('Using your saved Google Gemini key.');
  });

  it('refuses text with the form’s password before it asks to confirm or sends anything', () => {
    const { fixture, host } = open();
    fixture.componentRef.setInput('secrets', () => ['Synthetic-password-1']);
    fixture.detectChanges();
    suggestFrom(host, 'Rules: synthetic-password-1');
    fixture.detectChanges();
    http.expectNone(suggest);
    expect(host.textContent).toContain('contains the password or username');
  });
});
