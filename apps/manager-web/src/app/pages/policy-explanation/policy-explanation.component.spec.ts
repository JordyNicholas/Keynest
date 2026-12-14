import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { PolicyExplanationComponent } from './policy-explanation.component';

describe('PolicyExplanationComponent', () => {
  const endpoint = '/api/v1/ai/policy/explain';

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

  function submit() {
    const fixture = TestBed.createComponent(PolicyExplanationComponent);
    fixture.detectChanges();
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

  it('keeps provider error details out of the page', () => {
    const { fixture, host, request } = submit();
    request.flush({ error: 'AI_TIMEOUT', message: 'provider-internal-detail' }, { status: 504, statusText: 'Gateway Timeout' });
    fixture.detectChanges();
    expect(host.querySelector('[role=alert]')?.textContent).toContain('Could not get');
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
