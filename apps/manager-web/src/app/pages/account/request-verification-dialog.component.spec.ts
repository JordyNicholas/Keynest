import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { RequestVerificationDialogComponent } from './request-verification-dialog.component';

describe('Owner email verification request', () => {
  let closing: Subject<void>;
  beforeEach(() => {
    sessionStorage.clear();closing = new Subject<void>();
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' },
      { provide: MatDialogRef, useValue: { beforeClosed: () => closing, close: vi.fn() } },
    ] });
    TestBed.inject(AuthService).setSession('synthetic-initiating-session', 'owner@example.invalid');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });
  function open() {
    const fixture = TestBed.createComponent(RequestVerificationDialogComponent);fixture.detectChanges();
    const input: HTMLInputElement = fixture.nativeElement.querySelector('input');
    return { fixture, input, component: fixture.componentInstance, http: TestBed.inject(HttpTestingController),
      submit: () => { input.value = 'Synthetic current credential';fixture.componentInstance.submit(new Event('submit')); } };
  }
  it('requires explicit fresh proof, sends no identity fields, clears the form and retains the session', () => {
    const { fixture, input, component, http, submit } = open();http.expectNone(() => true);
    expect(fixture.nativeElement.querySelector('label').htmlFor).toBe(input.id);
    expect(input.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write a revealed password to their session files
    submit();component.submit(new Event('submit'));expect(input.value).toBe('');
    const request = http.expectOne('/api/v1/account/email-verification/request');
    expect(Object.keys(request.request.body)).toEqual(['currentPassword']);
    expect(request.request.headers.get('Authorization')).toBe('Bearer synthetic-initiating-session');
    request.flush({}, { status: 202, statusText: 'Accepted' });
    expect(component.notice()).toContain('same tab/session');expect(TestBed.inject(AuthService).signedIn()).toBe(true);
    component.submit(new Event('submit'));http.expectNone(() => true);
  });
  for (const status of [403, 422, 429, 503]) {
    it(`retains existing access after a ${status} refusal and never automatically retries`, () => {
      const { component, http, submit } = open();submit();
      http.expectOne('/api/v1/account/email-verification/request').flush({}, { status, statusText: 'Refused' });
      expect(component.error()).not.toBe('');expect(component.busy()).toBe(false);
      expect(TestBed.inject(AuthService).signedIn()).toBe(true);http.expectNone(() => true);
    });
  }
  it('cancels pending transport and clears idle credentials when closed or the session changes', () => {
    const { fixture, input, component, http, submit } = open();
    input.value = 'Idle credential';component.visible.set(true);component.conceal();
    expect(input.value).toBe('');expect(component.visible()).toBe(false);
    submit();const request = http.expectOne('/api/v1/account/email-verification/request');
    TestBed.inject(AuthService).setSession('replacement-session', 'other@example.invalid');fixture.detectChanges();
    expect(request.cancelled).toBe(true);expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
    closing.next();fixture.destroy();
  });
  it('reports uncertainty after a bounded timeout and never retries', async () => {
    vi.useFakeTimers();
    const { fixture, component, http, submit } = open();submit();
    const request = http.expectOne('/api/v1/account/email-verification/request');await vi.advanceTimersByTimeAsync(20001);
    expect(request.cancelled).toBe(true);expect(component.error()).toContain('may have been accepted');
    await vi.advanceTimersByTimeAsync(20000);http.expectNone(() => true);fixture.destroy();
  });
});

/** #438 review follow-up: the request dialog in browser-cookie builds. */
describe('Owner email verification request in browser-cookie builds', () => {
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: MatDialogRef, useValue: { beforeClosed: () => new Subject<void>(), close: vi.fn() } },
    ] });
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf', false);
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });
  function submitted() {
    const fixture = TestBed.createComponent(RequestVerificationDialogComponent);fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('in this browser');
    fixture.nativeElement.querySelector('input').value = 'Synthetic current credential';
    fixture.componentInstance.submit(new Event('submit'));
    const request = TestBed.inject(HttpTestingController).expectOne('/api/v1/account/email-verification/request');
    return { component: fixture.componentInstance, request };
  }
  it('sends the CSRF header and no bearer, and says where to open the link', () => {
    const { component, request } = submitted();
    expect(request.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(request.request.headers.has('Authorization')).toBe(false);
    request.flush({}, { status: 202, statusText: 'Accepted' });
    expect(component.notice()).toContain('in this browser while signed in');
  });
  it('says to try again when the tab’s session check was out of date', () => {
    const refresh = vi.spyOn(TestBed.inject(BrowserSessionService), 'refreshPresentation').mockResolvedValue(undefined);
    const { component, request } = submitted();
    request.flush({ error: 'browser_csrf_required' }, { status: 403, statusText: 'Forbidden' });
    expect(component.error()).toContain('Try again');expect(component.busy()).toBe(false);
    expect(refresh).toHaveBeenCalledTimes(1);
  });
  it('tells a refused request apart from a wrong password', () => {
    let { component, request } = submitted();
    request.flush({ error: 'browser_request_forbidden' }, { status: 403, statusText: 'Forbidden' });
    expect(component.error()).toContain('refused');
    ({ component, request } = submitted());
    request.flush({ code: 'PASSWORD_VERIFICATION_FAILED' }, { status: 403, statusText: 'Forbidden' });
    expect(component.error()).toContain('could not be verified');
  });
});
