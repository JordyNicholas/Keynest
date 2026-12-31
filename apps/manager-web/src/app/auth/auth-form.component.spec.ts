import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { API_BASE_URL } from '../injectionTokens';
import { AuthFormComponent, INSECURE_PAGE, insecurePage } from './auth-form.component';
import { API_READY_SIGN_IN_AGAIN, API_STARTING_WAIT, API_STILL_STARTING } from './api-wake';
import { AuthService } from './auth.service';

const WAKING_PAGE = '<!doctype html><title>Service waking up</title>';
const HEALTHY = { status: 'ok', product: 'keynest-manager-api', policyId: 'default' };

describe('Shared account-entry form', () => {
  beforeEach(() => {
    sessionStorage.clear();
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), { provide: API_BASE_URL, useValue: '/api/v1' }] });
  });
  afterEach(() => {
    TestBed.inject(HttpTestingController).verify();
    TestBed.inject(AuthService).clearSession();
  });

  function setup(mode: 'signup' | 'signin' = 'signin') {
    const fixture = TestBed.createComponent(AuthFormComponent);
    fixture.componentRef.setInput('mode', mode);fixture.detectChanges();
    const form = fixture.componentInstance;
    form.email.set('sample@example.test');form.password.set('Sample master password');
    return { fixture, form, http: TestBed.inject(HttpTestingController), auth: TestBed.inject(AuthService) };
  }

  it('refuses a cookie sign-in on a plain-HTTP page other than this machine (ADR-0033 §1)', () => {
    expect(insecurePage(true, { protocol: 'http:', hostname: 'vault.example.test' })).toBe(true);
    for (const hostname of ['localhost', '127.0.0.1', '[::1]']) expect(insecurePage(true, { protocol: 'http:', hostname })).toBe(false);
    expect(insecurePage(true, { protocol: 'https:', hostname: 'vault.example.test' })).toBe(false);
    expect(insecurePage(false, { protocol: 'http:', hostname: 'vault.example.test' })).toBe(false);
    const { form, fixture, http } = setup();
    Object.defineProperty(form, 'insecure', { value: true });form.submit();fixture.detectChanges();
    expect(form.error()).toBe(INSECURE_PAGE);http.expectNone('/api/v1/auth/login');
  });

  it('requests an email-only signup link without choosing a password or establishing a session', () => {
    const { form, fixture, http, auth } = setup('signup');
    expect(fixture.nativeElement.querySelector('form')).not.toBeNull();
    expect(fixture.nativeElement.querySelector('input[type=password]')).toBeNull();
    form.submit();expect(form.password()).toBe('');expect(auth.signedIn()).toBe(false);
    const request = http.expectOne('/api/v1/auth/registrations/request');
    expect(Object.keys(request.request.body)).toEqual(['email']);
    request.flush({ message: 'accepted' });
    expect(form.notice()).toContain('If this address can be used');
    http.expectNone('/api/v1/auth/register');http.expectNone('/api/v1/auth/login');
    form.switchMode();fixture.detectChanges();
    form.email.set('invalid');form.submit();expect(form.error()).toContain('valid email');
    form.email.set('sample@example.test');form.password.set('short');form.submit();
    http.expectOne('/api/v1/auth/login').flush({}, { status: 401, statusText: 'Unauthorized' });
    expect(form.error()).toBe('The email address or Keynest password is incorrect.');
  });

  it('submits once, announces pending state, then establishes a session and clears the password', async () => {
    const { form, fixture, http, auth } = setup();const complete = vi.fn();form.authenticated.subscribe(complete);
    form.submit();form.submit();fixture.detectChanges();await fixture.whenStable();fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('form').getAttribute('aria-busy')).toBe('true');
    expect(fixture.nativeElement.querySelector('input').disabled).toBe(true);
    const request = http.expectOne('/api/v1/auth/login');
    request.flush({ token: 'tab-session', email: 'sample@example.test' });
    expect(auth.token()).toBe('tab-session');expect(form.password()).toBe('');expect(form.pending()).toBe(false);expect(complete).toHaveBeenCalledTimes(1);
  });

  it('cancels immediately and discards fields without establishing a session', () => {
    const { form, http, auth } = setup();form.submit();const request = http.expectOne('/api/v1/auth/login');
    form.cancel();expect(request.cancelled).toBe(true);expect(form.email()).toBe('');expect(form.password()).toBe('');expect(form.pending()).toBe(false);expect(auth.signedIn()).toBe(false);
  });

  it('cancels pending requests on destruction and when another session replaces the attempt', () => {
    const { form, fixture, http, auth } = setup();form.submit();const request = http.expectOne('/api/v1/auth/login');
    auth.setSession('other-session', 'other@example.test');fixture.detectChanges();
    expect(request.cancelled).toBe(true);expect(auth.token()).toBe('other-session');
    form.email.set('sample@example.test');form.password.set('sample-password');form.submit();
    const second = http.expectOne('/api/v1/auth/login');fixture.destroy();expect(second.cancelled).toBe(true);expect(form.password()).toBe('');
  });

  it('ignores a stale response before a session-change effect runs', () => {
    const { form, http, auth } = setup();form.submit();const request = http.expectOne('/api/v1/auth/login');
    auth.setSession('other-session', 'other@example.test');request.flush({ token: 'late-session', email: 'sample@example.test' });
    expect(auth.token()).toBe('other-session');
  });

  it('clears a cancelled attempt on mode change and permits retry after failure', () => {
    const { form, fixture, http } = setup();form.submit();const request = http.expectOne('/api/v1/auth/login');
    form.switchMode();fixture.detectChanges();expect(request.cancelled).toBe(true);expect(form.password()).toBe('');
    expect(fixture.nativeElement.querySelector('input[type=password]')).toBeNull();
    form.switchMode();fixture.detectChanges();form.email.set('sample@example.test');
    form.password.set('Long enough existing password');form.submit();http.expectOne('/api/v1/auth/login').flush({}, { status: 429, statusText: 'Too Many Requests' });
    expect(form.pending()).toBe(false);expect(form.error()).toContain('Too many attempts');
    form.submit();http.expectOne('/api/v1/auth/login').flush({}, { status: 503, statusText: 'Unavailable' });expect(form.error()).toContain('busy');
  });

  describe('two-step sign-in (ADR-0029)', () => {
    const STEP = '/api/v1/auth/login/second-factor';
    function challenge(http: HttpTestingController, expiresAt = new Date(Date.now() + 5 * 60_000).toISOString()) {
      http.expectOne('/api/v1/auth/login').flush({ secondFactorRequired: true, challenge: 'synthetic-challenge', expiresAt });
    }

    it('asks for a code after the password and signs in with it', () => {
      const { form, fixture, http, auth } = setup();const complete = vi.fn();form.authenticated.subscribe(complete);
      form.submit();challenge(http);fixture.detectChanges();
      expect(form.step()).toBe('code');expect(form.password()).toBe('');expect(auth.signedIn()).toBe(false);
      const element = fixture.nativeElement as HTMLElement;
      expect(element.querySelector('#auth-password')).toBeNull();
      const field = element.querySelector<HTMLInputElement>('#auth-code')!;
      expect(field.getAttribute('autocomplete')).toBe('one-time-code');
      expect(field.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files
      form.code.set('12 34 5');form.submit();
      expect(form.error()).toContain('6-digit');http.expectNone(STEP);
      form.code.set('123 456');form.submit();
      const request = http.expectOne(STEP);
      expect(request.request.body).toEqual({ challenge: 'synthetic-challenge', code: '123456' });
      request.flush({ token: 'tab-session', email: 'sample@example.test' });
      expect(auth.token()).toBe('tab-session');expect(complete).toHaveBeenCalledTimes(1);
      expect(form.step()).toBe('password');expect(form.code()).toBe('');
    });

    it('keeps the step after a wrong code and sends the owner back to the password after five', () => {
      const { form, http, auth } = setup();
      form.submit();challenge(http);
      for (let i = 0; i < 4; i++) {
        form.code.set('000000');form.submit();
        http.expectOne(STEP).flush({ code: 'INVALID_CREDENTIALS' }, { status: 401, statusText: 'Unauthorized' });
        expect(form.step()).toBe('code');expect(form.error()).toContain('not accepted');expect(form.code()).toBe('');
      }
      form.code.set('000000');form.submit();
      http.expectOne(STEP).flush({}, { status: 401, statusText: 'Unauthorized' });
      expect(form.step()).toBe('password');expect(form.error()).toContain('Too many wrong codes');
      expect(auth.signedIn()).toBe(false);
    });

    it('takes a recovery code instead, and Start over drops the challenge without a request', () => {
      const { form, fixture, http, auth } = setup();
      fixture.detectChanges();expect((fixture.nativeElement as HTMLElement).querySelector('form')!.hasAttribute('autocomplete')).toBe(false);
      form.submit();challenge(http);
      form.toggleRecoveryCode();expect(form.useRecoveryCode()).toBe(true);
      fixture.detectChanges();
      const field = (fixture.nativeElement as HTMLElement).querySelector<HTMLInputElement>('#auth-code')!;
      expect(field.name).toBe('recoveryCode');expect(field.getAttribute('autocomplete')).toBe('one-time-code'); // or Edge keeps the code in its form data
      expect(field.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files
      form.code.set('abcd efgh jkmn pqrs');form.submit();
      const request = http.expectOne(STEP);
      expect(request.request.body).toEqual({ challenge: 'synthetic-challenge', recoveryCode: 'abcd efgh jkmn pqrs' });
      request.flush({ token: 'tab-session', email: 'sample@example.test' });
      expect(auth.signedIn()).toBe(true);
      auth.clearSession();
      form.email.set('sample@example.test');form.password.set('Sample master password');form.submit();challenge(http);
      form.startOver();
      expect(form.step()).toBe('password');expect(form.useRecoveryCode()).toBe(false);
      form.code.set('123456');form.submit();http.expectNone(STEP);
    });

    it('ends an expired step without sending the code', () => {
      const { form, http } = setup();
      form.submit();challenge(http, new Date(Date.now() - 1000).toISOString());
      form.code.set('123456');form.submit();
      http.expectNone(STEP);
      expect(form.step()).toBe('password');expect(form.error()).toContain('expired');
    });

    it('keeps the step on a busy or rate-limited answer and ends it on any other refusal', () => {
      const { form, http } = setup();
      form.submit();challenge(http);
      form.code.set('123456');form.submit();
      http.expectOne(STEP).flush({ code: 'RATE_LIMITED' }, { status: 429, statusText: 'Too Many Requests' });
      expect(form.step()).toBe('code');expect(form.error()).toContain('Too many attempts');
      form.code.set('123456');form.submit();
      http.expectOne(STEP).flush({ code: 'LOGIN_INVALID_REQUEST' }, { status: 400, statusText: 'Bad Request' });
      expect(form.step()).toBe('password');expect(form.error()).toContain('Sign in again');
    });
  });

  describe('while the API is starting (#467)', () => {
    it('waits for the API when a host page answered instead, then signs in once more', async () => {
      vi.useFakeTimers();
      const { form, fixture, http, auth } = setup();const complete = vi.fn();form.authenticated.subscribe(complete);
      form.submit();
      const first = http.expectOne('/api/v1/auth/login');
      first.flush(WAKING_PAGE, { status: 503, statusText: 'Service Unavailable' });
      fixture.detectChanges();
      expect(form.pending()).toBe(true);expect(form.waiting()).toBe(true);expect(form.error()).toBe('');
      expect(fixture.nativeElement.querySelector('[role=status]').textContent).toContain(API_STARTING_WAIT);
      http.expectNone('/api/v1/auth/login');
      await vi.advanceTimersByTimeAsync(1000);http.expectOne('/api/v1/tools/health').flush(HEALTHY);
      const second = http.expectOne('/api/v1/auth/login');
      expect(second.request.body).toEqual({ email: 'sample@example.test', password: 'Sample master password' });
      second.flush({ token: 'tab-session', email: 'sample@example.test' });
      expect(auth.token()).toBe('tab-session');expect(form.waiting()).toBe(false);expect(complete).toHaveBeenCalledTimes(1);
    });

    it('does not repeat a sign-in a gateway may have passed on, and asks for a new attempt once the API answers', async () => {
      vi.useFakeTimers();
      const { form, http, auth } = setup();
      form.submit();
      http.expectOne('/api/v1/auth/login').flush(WAKING_PAGE, { status: 504, statusText: 'Gateway Timeout' });
      await vi.advanceTimersByTimeAsync(1000);http.expectOne('/api/v1/tools/health').flush(HEALTHY);
      http.expectNone('/api/v1/auth/login');
      expect(form.pending()).toBe(false);expect(form.waiting()).toBe(false);expect(form.error()).toBe(API_READY_SIGN_IN_AGAIN);
      expect(auth.signedIn()).toBe(false);
      form.submit();http.expectOne('/api/v1/auth/login').flush({ token: 'tab-session', email: 'sample@example.test' });
      expect(auth.signedIn()).toBe(true);
    });

    it('sends the sign-in again at most once per attempt', async () => {
      vi.useFakeTimers();
      const { form, http } = setup();
      form.submit();
      http.expectOne('/api/v1/auth/login').flush(WAKING_PAGE, { status: 503, statusText: 'Service Unavailable' });
      await vi.advanceTimersByTimeAsync(1000);http.expectOne('/api/v1/tools/health').flush(HEALTHY);
      http.expectOne('/api/v1/auth/login').flush(WAKING_PAGE, { status: 503, statusText: 'Service Unavailable' });
      await vi.advanceTimersByTimeAsync(60000);http.expectNone('/api/v1/tools/health');http.expectNone('/api/v1/auth/login');
      expect(form.pending()).toBe(false);expect(form.error()).toBe(API_STILL_STARTING);
    });

    it('stops waiting on cancel, and says so when the API never answers', async () => {
      vi.useFakeTimers();
      const { form, http } = setup();
      form.submit();
      http.expectOne('/api/v1/auth/login').flush(WAKING_PAGE, { status: 503, statusText: 'Service Unavailable' });
      await vi.advanceTimersByTimeAsync(1000);const probe = http.expectOne('/api/v1/tools/health');
      form.cancel();expect(probe.cancelled).toBe(true);expect(form.waiting()).toBe(false);expect(form.pending()).toBe(false);
      await vi.advanceTimersByTimeAsync(120000);http.expectNone('/api/v1/tools/health');http.expectNone('/api/v1/auth/login');
      form.email.set('sample@example.test');form.password.set('Sample master password');form.submit();
      http.expectOne('/api/v1/auth/login').flush(WAKING_PAGE, { status: 503, statusText: 'Service Unavailable' });
      for (let i = 0; i < 20; i++) {
        await vi.advanceTimersByTimeAsync(5000);
        for (const request of http.match('/api/v1/tools/health')) request.flush(WAKING_PAGE, { status: 503, statusText: 'Service Unavailable' });
      }
      http.expectNone('/api/v1/auth/login');
      expect(form.pending()).toBe(false);expect(form.error()).toBe(API_STILL_STARTING);
    });

    it('keeps the API\'s own JSON 503 as a busy answer without waiting', () => {
      const { form, http } = setup();
      form.submit();http.expectOne('/api/v1/auth/login').flush({ error: 'PASSWORD_OPERATIONS_BUSY' }, { status: 503, statusText: 'Unavailable' });
      expect(form.waiting()).toBe(false);expect(form.error()).toContain('busy');http.expectNone('/api/v1/tools/health');
    });
  });
});
