import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { captureVerificationFragment, clearVerificationLink } from '../../auth/verification-fragment';
import { proofToken } from '../../auth/verification-test-data';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { VerifyEmailComponent } from './verify-email.component';

describe('Explicit verification landing', () => {
  beforeEach(() => {
    sessionStorage.clear();TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(), { provide: API_BASE_URL, useValue: '/api/v1' }] });
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();clearVerificationLink();TestBed.inject(AuthService).clearSession(); });
  function setup(purpose = 'NEW_ACCOUNT', session = '') {
    if (session) TestBed.inject(AuthService).setSession(session, 'owner@example.invalid');
    const token = proofToken();captureVerificationFragment({ pathname: '/verify-email', search: '', hash: '#purpose=' + purpose + '&token=' + token }, { replaceState: () => {} });
    const fixture = TestBed.createComponent(VerifyEmailComponent);fixture.detectChanges();
    return { fixture, component: fixture.componentInstance, token, http: TestBed.inject(HttpTestingController), auth: TestBed.inject(AuthService) };
  }
  function passwords(host: HTMLElement, value: string) {
    host.querySelector<HTMLInputElement>('#verification-password')!.value = value;
    host.querySelector<HTMLInputElement>('#verification-confirmation')!.value = value;
  }
  it('is inert on load and submits exactly once without a session or confirmation field', () => {
    const { fixture, component, token, http, auth } = setup();http.expectNone(() => true);
    expect(fixture.nativeElement.textContent.includes(token)).toBe(false);
    for (const id of ['#verification-password', '#verification-confirmation']) {
      expect(fixture.nativeElement.querySelector(id).form.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write a revealed password to their session files
    }
    passwords(fixture.nativeElement, 'New chosen password!42');component.submit(new Event('submit'));component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/auth/registrations/activate');
    expect(Object.keys(request.request.body).sort()).toEqual(['newPassword', 'token']);expect(request.request.body.token === token).toBe(true);
    expect(request.request.headers.has('Authorization')).toBe(false);
    expect(fixture.nativeElement.querySelector('#verification-password').value).toBe('');
    request.flush(null, { status: 204, statusText: 'No Content' });expect(auth.signedIn()).toBe(false);expect(component.available()).toBe(false);
    expect(component.notice()).toContain('Sign in normally');
  });
  it('keeps malformed form input local and requires explicit correction', () => {
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'short');component.submit(new Event('submit'));
    expect(component.error()).toContain('15');http.expectNone(() => true);
    passwords(fixture.nativeElement, 'Valid chosen password!42');component.submit(new Event('submit'));
    http.expectOne('/api/v1/auth/registrations/activate').flush({ code: 'INVALID_REQUEST' }, { status: 400, statusText: 'Bad Request' });
    expect(component.available()).toBe(true);expect(component.busy()).toBe(false);
  });
  it('discards used/invalid or uncertain requests and never retries them', () => {
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'Valid chosen password!42');component.submit(new Event('submit'));
    http.expectOne('/api/v1/auth/registrations/activate').flush({}, { status: 503, statusText: 'Unavailable' });
    expect(component.available()).toBe(false);expect(component.notice()).toContain('may have completed');
    component.submit(new Event('submit'));http.expectNone(() => true);
  });
  it('requires a live initiating session for owner purpose without auto-submitting', () => {
    const { component, http } = setup('EXISTING_OWNER');expect(component.available()).toBe(false);http.expectNone(() => true);
    expect(component.notice()).toContain('same tab and session');
  });
  it('sends only the owner token with current bearer and discards it on session change', () => {
    const { fixture, component, token, http, auth } = setup('EXISTING_OWNER', 'initiating-session');
    component.submit(new Event('submit'));const request = http.expectOne('/api/v1/account/email-verification/confirm');
    expect(Object.keys(request.request.body)).toEqual(['token']);expect(request.request.body.token === token).toBe(true);
    expect(request.request.headers.get('Authorization')).toBe('Bearer initiating-session');
    auth.setSession('different-session', 'other@example.invalid');fixture.detectChanges();expect(request.cancelled).toBe(true);expect(component.available()).toBe(false);
  });
  it('accepts a second same-document link without an automatic submission or retained first proof', () => {
    const { fixture, component, token: first, http } = setup();
    passwords(fixture.nativeElement, 'Secret entered before replacement!42');
    const replacement = proofToken();
    captureVerificationFragment({ pathname: '/verify-email', search: '', hash: '#purpose=NEW_ACCOUNT&token=' + replacement }, { replaceState: () => {} });
    fixture.detectChanges();http.expectNone(() => true);
    expect(fixture.nativeElement.querySelector('#verification-password').value).toBe('');
    passwords(fixture.nativeElement, 'Chosen replacement password!42');component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/auth/registrations/activate');
    expect(request.request.body.token === replacement).toBe(true);expect(request.request.body.token === first).toBe(false);
    request.flush(null, { status: 204, statusText: 'No Content' });
  });
  it('expires in-memory proof and times out a submitted request without retry', async () => {
    vi.useFakeTimers();
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'Chosen replacement password!42');component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/auth/registrations/activate');await vi.advanceTimersByTimeAsync(20001);
    expect(request.cancelled).toBe(true);expect(component.available()).toBe(false);expect(component.notice()).toContain('may have completed');
    await vi.advanceTimersByTimeAsync(600000);http.expectNone(() => true);fixture.destroy();
  });
  it('discards an unused proof after ten minutes', async () => {
    vi.useFakeTimers();
    const { fixture, component, http } = setup();await vi.advanceTimersByTimeAsync(600000);
    expect(component.available()).toBe(false);component.submit(new Event('submit'));http.expectNone(() => true);fixture.destroy();
  });
  it('cancels and discards on pagehide or destruction without assuming server rollback', () => {
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'Valid chosen password!42');component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/auth/registrations/activate');component.leave();expect(request.cancelled).toBe(true);expect(component.available()).toBe(false);
    fixture.destroy();
  });
});

/** #413 slice 8b: owner verification with the browser session; account activation without any credential. */
describe('Explicit verification landing in browser-cookie builds', () => {
  beforeEach(() => {
    sessionStorage.clear();TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }] });
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();clearVerificationLink();TestBed.inject(AuthService).clearSession(); });
  function open(purpose: string, signedIn: boolean) {
    const auth = TestBed.inject(AuthService);
    if (signedIn) auth.setBrowserSession('owner@example.invalid', 'session-csrf', false);
    const token = proofToken();captureVerificationFragment({ pathname: '/verify-email', search: '', hash: '#purpose=' + purpose + '&token=' + token }, { replaceState: () => {} });
    const fixture = TestBed.createComponent(VerifyEmailComponent);fixture.detectChanges();
    return { fixture, component: fixture.componentInstance, token, http: TestBed.inject(HttpTestingController), auth };
  }
  it('confirms an owner link with the CSRF header and no bearer, then reports the mailbox verified', () => {
    const { component, token, http, auth } = open('EXISTING_OWNER', true);
    expect(component.available()).toBe(true);
    component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/account/email-verification/confirm');
    expect(Object.keys(request.request.body)).toEqual(['token']);expect(request.request.body.token === token).toBe(true);
    expect(request.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(request.request.headers.has('Authorization')).toBe(false);
    request.flush(null, { status: 204, statusText: 'No Content' });
    expect(auth.emailVerified()).toBe(true);expect(component.notice()).toContain('verified');
  });
  it('asks to sign in in this browser when no session is present, without keeping the proof', () => {
    const { component, http } = open('EXISTING_OWNER', false);
    expect(component.available()).toBe(false);expect(component.notice()).toContain('in this browser');http.expectNone(() => true);
  });
  function activate(signedIn: boolean) {
    const opened = open('NEW_ACCOUNT', signedIn);
    opened.http.expectNone(() => true);expect(opened.component.available()).toBe(true);
    for (const id of ['#verification-password', '#verification-confirmation'])
      opened.fixture.nativeElement.querySelector(id).value = 'New chosen password!42';
    opened.component.submit(new Event('submit'));opened.component.submit(new Event('submit'));
    return { ...opened, request: opened.http.expectOne('/api/v1/auth/registrations/activate') };
  }
  it('activates a new account without any credential or session', () => {
    const { component, token, auth, request } = activate(false);
    // The API refuses this route when a Keynest browser cookie comes along (400 ambiguous_credentials).
    expect(request.request.credentials).toBe('omit');expect(request.request.withCredentials).toBe(false);
    expect(request.request.headers.has('Authorization')).toBe(false);expect(request.request.headers.has(BROWSER_CSRF_HEADER)).toBe(false);
    expect(Object.keys(request.request.body).sort()).toEqual(['newPassword', 'token']);expect(request.request.body.token === token).toBe(true);
    request.flush(null, { status: 204, statusText: 'No Content' });
    expect(auth.signedIn()).toBe(false);expect(component.available()).toBe(false);expect(component.notice()).toContain('Sign in normally');
  });
  it('activates a new account beside a signed-in one, leaves that session alone and says to sign out first', () => {
    const { component, auth, request } = activate(true);const session = auth.token();
    expect(request.request.credentials).toBe('omit');expect(request.request.headers.has(BROWSER_CSRF_HEADER)).toBe(false);
    request.flush(null, { status: 204, statusText: 'No Content' });
    expect(auth.token()).toBe(session);expect(auth.email()).toBe('owner@example.invalid');expect(component.notice()).toContain('sign out first');
  });
  it('keeps the outcome when another tab then signs out, and can take a second link afterwards', () => {
    const { fixture, component, http, auth, request } = activate(true);
    request.flush(null, { status: 204, statusText: 'No Content' });
    auth.clearSession();fixture.detectChanges();
    expect(component.notice()).toContain('The new account is activated');
    captureVerificationFragment({ pathname: '/verify-email', search: '', hash: '#purpose=NEW_ACCOUNT&token=' + proofToken() }, { replaceState: () => {} });
    fixture.detectChanges();expect(component.available()).toBe(true);
    for (const id of ['#verification-password', '#verification-confirmation'])
      fixture.nativeElement.querySelector(id).value = 'New chosen password!42';
    component.submit(new Event('submit'));
    http.expectOne('/api/v1/auth/registrations/activate').flush(null, { status: 204, statusText: 'No Content' });
    expect(component.busy()).toBe(false);expect(component.notice()).toContain('Sign in normally');
  });
  it('says an activation may have completed when the session changes before the answer', () => {
    const { fixture, component, auth, request } = activate(true);
    auth.clearSession();fixture.detectChanges();
    expect(request.cancelled).toBe(true);expect(component.busy()).toBe(false);expect(component.notice()).toContain('may have completed');
  });
  it('drops an unsent activation link when the session changes, and says how to go on', () => {
    const { fixture, component, http, auth } = open('NEW_ACCOUNT', true);
    auth.clearSession();fixture.detectChanges();
    expect(component.available()).toBe(false);expect(component.notice()).toContain('Open the link from your mailbox again');
    component.submit(new Event('submit'));http.expectNone(() => true);
  });
  it('discards a used or expired activation link', () => {
    const { component, http, request } = activate(false);
    request.flush({ code: 'VERIFICATION_LINK_INVALID' }, { status: 400, statusText: 'Bad Request' });
    expect(component.available()).toBe(false);expect(component.notice()).toContain('Request a new link');
    component.submit(new Event('submit'));http.expectNone(() => true);
  });
  it('discards an owner proof when another tab switches accounts', () => {
    const { fixture, component, http, auth } = open('EXISTING_OWNER', true);
    component.submit(new Event('submit'));const request = http.expectOne('/api/v1/account/email-verification/confirm');
    auth.setBrowserSession('other@example.invalid', 'other-csrf');fixture.detectChanges();
    expect(request.cancelled).toBe(true);expect(component.available()).toBe(false);
  });
});
