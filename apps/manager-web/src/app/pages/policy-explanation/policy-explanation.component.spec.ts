import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { AiProviders, providerList } from '../ai-providers';
import { PolicyExplanationComponent } from './policy-explanation.component';

describe('PolicyExplanationComponent', () => {
  const endpoint = '/api/v1/ai/policy/explain';
  const settings = '/api/v1/account/password-policy';
  const openai = { id: 'openai', name: 'OpenAI', model: 'gpt-6-luna', tried: false };
  const gemini = { id: 'gemini', name: 'Google Gemini', model: 'gemini-3.5-flash-lite', tried: true, notice: { company: 'Google', training: 'On the free tier, Google may use it.',
    keeps: '55 days.', place: 'Any country.', terms: 'https://ai.google.dev/gemini-api/terms', checkedOn: '2026-12-31' } };

  function create(providers: unknown = [openai]) {
    const fixture = TestBed.createComponent(PolicyExplanationComponent);
    fixture.detectChanges();
    TestBed.inject(HttpTestingController).expectOne(settings).flush({ id: 'keynest.default.v1', aiProviders: providers });
    fixture.detectChanges();
    return fixture;
  }

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: API_BASE_URL, useValue: '/api/v1' },
      ],
    });
    TestBed.inject(AuthService).setSession('test-session', 'test@example.com');
  });

  afterEach(() => {
    TestBed.inject(HttpTestingController).verify();
    TestBed.inject(AuthService).clearSession();
  });

  function submit(providers: unknown = [openai]) {
    const fixture = create(providers);
    const host: HTMLElement = fixture.nativeElement;
    const input = host.querySelector('input')!;
    input.value = 'test-provider-key';
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = TestBed.inject(HttpTestingController).expectOne(endpoint);
    expect(input.value).toBe('');
    return { fixture, host, request };
  }

  it('sends the credential only in a header and passes the explanation in transient navigation info', () => {
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    const { request } = submit();
    expect(request.request.method).toBe('POST');
    expect(request.request.headers.get('Authorization')).toBe('Bearer test-session');
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('test-provider-key');
    expect(request.request.body).toEqual({ providerId: 'openai', policyId: 'keynest.default.v1' });
    request.flush({ explanation: '<strong>Example</strong>' });
    expect(navigate).toHaveBeenCalledExactlyOnceWith(['/tools'], {
      queryParams: { tool: 'check' },
      fragment: 'why-these-rules',
      info: { policyExplanation: '<strong>Example</strong>' },
    });
  });

  it('takes the key in a masked text field, which browsers don’t offer to save as a password', () => {
    const key = create().nativeElement.querySelector('#provider-key') as HTMLInputElement;
    expect(key.type).toBe('text');
    expect(getComputedStyle(key).getPropertyValue('-webkit-text-security')).toBe('disc');
    expect(key.getAttribute('autocomplete')).toBe('one-time-code');
    expect(key.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the key to their session files
    expect(key.getAttribute('spellcheck')).toBe('false');
    expect(key.maxLength).toBe(4096);
    expect(key.required).toBe(true);
  });

  it('keeps provider error details out of the page', () => {
    const { fixture, host, request } = submit();
    request.flush({ error: 'AI_TIMEOUT', message: 'provider-internal-detail' }, { status: 504, statusText: 'Gateway Timeout' });
    fixture.detectChanges();
    expect(host.querySelector('[role=alert]')?.textContent).toContain('OpenAI took too long to answer');
    expect(host.textContent).not.toContain('provider-internal-detail');
  });

  it('keeps the form open with key guidance when the provider rejects the credential', () => {
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    const { fixture, host, request } = submit();
    request.flush({ error: 'AI_PROVIDER_AUTH_FAILED' }, { status: 502, statusText: 'Bad Gateway' });
    fixture.detectChanges();
    expect(host.querySelector('[role=alert]')?.textContent).toContain('did not accept this key');
    expect(host.querySelector('input')?.disabled).toBe(false);
    expect(navigate).not.toHaveBeenCalled();
  });

  it('asks a server that needs no key without one, and says where it runs (ADR-0042 §4)', () => {
    const own = { id: 'custom-0123456789abcdef012345678', name: 'Home computer', model: 'qwen3:8b', tried: false, needsKey: false, ownServer: 'private' };
    const fixture = create([own]);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('input')).toBeNull();
    expect(host.textContent).toContain('It needs no key.');
    expect(host.textContent).not.toContain('charges may apply');
    expect(host.textContent).toContain('Keynest hasn’t tried Home computer with the model qwen3:8b yet.');
    expect(host.textContent).toContain('Your Keynest operator set up this server, on a private network. Keynest can’t see what it does with your text');
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = TestBed.inject(HttpTestingController).expectOne(endpoint);
    expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
    expect(request.request.body).toEqual({ providerId: own.id, policyId: 'keynest.default.v1' });
    request.flush({ error: 'AI_TIMEOUT' }, { status: 504, statusText: 'Gateway Timeout' });
    fixture.detectChanges();
    expect(host.querySelector('[role=alert]')?.textContent).toContain('Home computer took too long to answer');
  });

  it('takes a missing or odd needsKey as yes and an unknown network as none', () => {
    const listed = providerList([{ id: 'a', name: 'A' }, { id: 'b', name: 'B', needsKey: 'no', ownServer: 'office' },
      { id: 'c', name: 'C', needsKey: false, checksKey: false, ownServer: 'public' }]);
    expect(listed.map(({ needsKey }) => needsKey)).toEqual([true, true, false]);
    expect(listed.map(({ checksKey }) => checksKey)).toEqual([true, true, false]);
    expect(listed.map(({ ownServer }) => ownServer)).toEqual([null, null, 'public']);
  });

  it('chooses none of two in advance, names the chosen one and sends its id (ADR-0040 §3, ADR-0042 §1)', () => {
    const fixture = create([gemini, openai]);
    const host: HTMLElement = fixture.nativeElement;
    const select = host.querySelector('select') as HTMLSelectElement;
    expect(select.value).toBe('');
    expect(host.querySelector('input')).toBeNull();
    expect(host.querySelector('button[type=submit]')).toBeNull();
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    TestBed.inject(HttpTestingController).expectNone(endpoint);
    select.value = 'gemini';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(host.querySelector('button[type=submit]')?.textContent).toContain('Explain with Google Gemini');
    expect(host.textContent).toContain('On the free tier, Google may use it.');
    expect(host.textContent).not.toContain('Not tried yet');
    expect(host.querySelector('kn-ai-provider-notice a')?.getAttribute('href')).toBe('https://ai.google.dev/gemini-api/terms');
    expect(host.textContent).toMatch(/on .*31.*2026|on .*2026.*31/);
    host.querySelector('input')!.value = 'typed-for-gemini';
    select.value = 'openai';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(host.querySelector('input')!.value).toBe('');
    expect(host.querySelector('label[for=provider-key]')?.textContent).toContain('OpenAI API key');
    expect(host.textContent).not.toContain('Google may use');
    expect(host.textContent).toContain('Not tried yet. Keynest hasn’t tried OpenAI with the model gpt-6-luna with a real key yet.');
    expect(host.textContent).toContain('Keynest has no notes on what OpenAI does');
    host.querySelector('input')!.value = 'test-provider-key';
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = TestBed.inject(HttpTestingController).expectOne(endpoint);
    expect(request.request.body).toEqual({ providerId: 'openai', policyId: 'keynest.default.v1' });
    request.flush({ code: 'AI_DISABLED' }, { status: 503, statusText: 'Service Unavailable' });
  });

  it('sends a Gemini request when Gemini is the only provider', () => {
    const { request, host } = submit([gemini]);
    expect(host.querySelector('select')).toBeNull();
    expect(request.request.body).toEqual({ providerId: 'gemini', policyId: 'keynest.default.v1' });
    request.flush({ explanation: 'Example' });
  });

  it('drops a notice with a part missing or a link that isn’t a web address', () => {
    for (const notice of [{ ...gemini.notice, terms: 'javascript:alert(1)' }, { ...gemini.notice, keeps: 7 },
      { ...gemini.notice, checkedOn: 'soon' }, 'x']) {
      expect(providerList([{ ...gemini, notice }])[0].notice).toBeNull();
    }
    expect(providerList([gemini])[0].notice).toEqual(gemini.notice);
  });

  it('shows no form when the server offers no provider, and ignores malformed entries', () => {
    const fixture = create([{ id: 'Bad Id', name: 'x' }, { id: 'ok' }]);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('form')).toBeNull();
    expect(host.textContent).toContain('aren’t set up on this Keynest server');
  });

  it('cancels the outstanding request when leaving the page', () => {
    const { fixture, request } = submit();
    fixture.destroy();
    expect(request.cancelled).toBe(true);
  });
});

/** #413 slice 8a: browser-cookie builds send the CSRF header and the key header, never a bearer. */
const KEY = { providerId: 'gemini', providerName: 'Google Gemini', savedAt: '2026-12-31T10:00:00Z', lastUsedAt: null, refusedAt: null };
const NO_KEYS = { available: true, secondFactor: true, providers: [{ id: 'openai', name: 'OpenAI' }, { id: 'gemini', name: 'Google Gemini' }], keys: [], uses: 0, usesSince: null, confirmation: null };
const CONFIRMED = { ...NO_KEYS, keys: [KEY], confirmation: { until: '2999-01-01T00:00:00Z', usesLeft: 50, saveUntil: null } };

describe('PolicyExplanationComponent in browser-cookie builds', () => {
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }] });
    TestBed.inject(AuthService).setBrowserSession('owner@example.test', 'session-csrf');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  it('explains with the CSRF header and the key header only', () => {
    const fixture = TestBed.createComponent(PolicyExplanationComponent);fixture.detectChanges();
    TestBed.inject(HttpTestingController).expectOne('/api/v1/account/password-policy')
      .flush({ id: 'keynest.default.v1', aiProviders: [{ id: 'openai', name: 'OpenAI' }] });
    TestBed.inject(HttpTestingController).expectOne('/api/v1/account/ai-keys').flush(NO_KEYS);
    fixture.detectChanges();
    const host: HTMLElement = fixture.nativeElement;
    host.querySelector('input')!.value = 'synthetic-provider-key';
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = TestBed.inject(HttpTestingController).expectOne('/api/v1/ai/policy/explain');
    expect(request.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('synthetic-provider-key');
    expect(request.request.headers.has('Authorization')).toBe(false);
    request.flush({ code: 'AI_DISABLED' }, { status: 503, statusText: 'Service Unavailable' });
  });

  function openWith(keys: object, providers = [{ id: 'openai', name: 'OpenAI' }, { id: 'gemini', name: 'Google Gemini' }]) {
    const fixture = TestBed.createComponent(PolicyExplanationComponent);fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/account/password-policy').flush({ id: 'keynest.default.v1', aiProviders: providers });
    http.expectOne('/api/v1/account/ai-keys').flush(keys);
    fixture.detectChanges();
    return { fixture, http, host: fixture.nativeElement as HTMLElement };
  }
  const press = (host: HTMLElement) => host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));

  it('uses the saved key without asking for one, starting with the provider it is for (ADR-0041 §9)', () => {
    const { fixture, host, http } = openWith(CONFIRMED);
    expect(host.querySelector<HTMLSelectElement>('#provider-choice')!.value).toBe('gemini');
    expect(host.querySelector('#provider-key')).toBeNull();
    expect(host.textContent).toContain('Using your saved Google Gemini key.');
    expect(host.textContent).not.toContain('used once');
    press(host);
    const request = http.expectOne('/api/v1/ai/policy/explain');
    expect(request.request.body).toEqual({ providerId: 'gemini', policyId: 'keynest.default.v1', savedKey: true });
    expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
    request.flush({ error: 'AI_PROVIDER_AUTH_FAILED' }, { status: 502, statusText: 'Bad Gateway' });
    http.expectOne('/api/v1/account/ai-keys').flush({ ...CONFIRMED, keys: [{ ...KEY, refusedAt: '2026-12-31T12:00:00Z' }] });
    fixture.detectChanges();
    expect(host.textContent).toContain('Google Gemini refused your saved key. Replace it in Account settings');
    expect(host.textContent).toContain('Google Gemini refused your saved key on ');
  });

  it('takes another key once, sends no saved-key field with it, and goes back to the saved one', () => {
    const { fixture, host, http } = openWith(CONFIRMED);
    host.querySelector<HTMLButtonElement>('.use-another-key')!.click();fixture.detectChanges();
    expect(host.textContent).toContain('Your API key is used once');
    host.querySelector<HTMLInputElement>('#provider-key')!.value = 'synthetic-provider-key';
    press(host);
    const request = http.expectOne('/api/v1/ai/policy/explain');
    expect(request.request.body).toEqual({ providerId: 'gemini', policyId: 'keynest.default.v1' });
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('synthetic-provider-key');
    request.flush({ error: 'AI_TIMEOUT' }, { status: 504, statusText: 'Gateway Timeout' });fixture.detectChanges();
    host.querySelector<HTMLButtonElement>('#use-saved-key')!.click();fixture.detectChanges();
    expect(host.querySelector('#provider-key')).toBeNull();
  });

  it('never keeps a typed key under another provider that becomes the choice', () => {
    const { fixture, host, http } = openWith({ ...CONFIRMED, keys: [{ ...KEY, providerId: 'openai', providerName: 'OpenAI' }] });
    host.querySelector<HTMLButtonElement>('.use-another-key')!.click();fixture.detectChanges();
    host.querySelector<HTMLInputElement>('#provider-key')!.value = 'synthetic-openai-key';
    // A Gemini key saved in the section above makes Gemini the provider to start with.
    TestBed.inject(AiProviders).prefer('gemini');fixture.detectChanges();
    expect(host.querySelector<HTMLInputElement>('#provider-key')!.value).toBe('');
    expect(host.textContent).toContain('Google Gemini API key');
    http.expectNone('/api/v1/ai/policy/explain');
  });

  it('shows the key field when the list can’t be loaded', () => {
    const fixture = TestBed.createComponent(PolicyExplanationComponent);fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/account/password-policy').flush({ aiProviders: [{ id: 'openai', name: 'OpenAI' }] });
    http.expectOne('/api/v1/account/ai-keys').flush(null, { status: 404, statusText: 'Not Found' });
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('#provider-key')).not.toBeNull();
  });
});
