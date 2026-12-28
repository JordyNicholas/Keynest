import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { PolicyExplanationComponent } from './policy-explanation.component';

describe('PolicyExplanationComponent', () => {
  const endpoint = '/api/v1/ai/policy/explain';
  const settings = '/api/v1/account/password-policy';
  const openai = { id: 'openai', name: 'OpenAI' };
  const gemini = { id: 'gemini', name: 'Google Gemini' };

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

  it('names the provider and sends its id; with two, the owner chooses (ADR-0040 §3)', () => {
    const fixture = create([gemini, openai]);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('button[type=submit]')?.textContent).toContain('Explain with Google Gemini');
    expect(host.textContent).toContain('Google may use what you send to improve its products');
    const select = host.querySelector('select') as HTMLSelectElement;
    host.querySelector('input')!.value = 'typed-for-gemini';
    select.value = 'openai';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(host.querySelector('input')!.value).toBe('');
    expect(host.querySelector('label[for=provider-key]')?.textContent).toContain('OpenAI API key');
    expect(host.textContent).not.toContain('Google may use');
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
});
