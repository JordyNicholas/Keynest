import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed, fakeAsync, tick } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { AuthService } from '../../auth/auth.service';
import { captureVerificationFragment, clearVerificationLink } from '../../auth/verification-fragment';
import { proofToken } from '../../auth/verification-test-data';
import { API_BASE_URL } from '../../injectionTokens';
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
    expect(fixture.nativeElement.textContent.includes(token)).toBeFalse();
    passwords(fixture.nativeElement, 'New chosen password!42');component.submit(new Event('submit'));component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/auth/registrations/activate');
    expect(Object.keys(request.request.body).sort()).toEqual(['newPassword', 'token']);expect(request.request.body.token === token).toBeTrue();
    expect(request.request.headers.has('Authorization')).toBeFalse();
    expect(fixture.nativeElement.querySelector('#verification-password').value).toBe('');
    request.flush(null, { status: 204, statusText: 'No Content' });expect(auth.signedIn()).toBeFalse();expect(component.available()).toBeFalse();
    expect(component.notice()).toContain('Sign in normally');
  });
  it('keeps malformed form input local and requires explicit correction', () => {
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'short');component.submit(new Event('submit'));
    expect(component.error()).toContain('15');http.expectNone(() => true);
    passwords(fixture.nativeElement, 'Valid chosen password!42');component.submit(new Event('submit'));
    http.expectOne('/api/v1/auth/registrations/activate').flush({ code: 'INVALID_REQUEST' }, { status: 400, statusText: 'Bad Request' });
    expect(component.available()).toBeTrue();expect(component.busy()).toBeFalse();
  });
  it('discards used/invalid or uncertain requests and never retries them', () => {
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'Valid chosen password!42');component.submit(new Event('submit'));
    http.expectOne('/api/v1/auth/registrations/activate').flush({}, { status: 503, statusText: 'Unavailable' });
    expect(component.available()).toBeFalse();expect(component.notice()).toContain('may have completed');
    component.submit(new Event('submit'));http.expectNone(() => true);
  });
  it('requires a live initiating session for owner purpose without auto-submitting', () => {
    const { component, http } = setup('EXISTING_OWNER');expect(component.available()).toBeFalse();http.expectNone(() => true);
    expect(component.notice()).toContain('same tab and session');
  });
  it('sends only the owner token with current bearer and discards it on session change', () => {
    const { fixture, component, token, http, auth } = setup('EXISTING_OWNER', 'initiating-session');
    component.submit(new Event('submit'));const request = http.expectOne('/api/v1/account/email-verification/confirm');
    expect(Object.keys(request.request.body)).toEqual(['token']);expect(request.request.body.token === token).toBeTrue();
    expect(request.request.headers.get('Authorization')).toBe('Bearer initiating-session');
    auth.setSession('different-session', 'other@example.invalid');fixture.detectChanges();expect(request.cancelled).toBeTrue();expect(component.available()).toBeFalse();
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
    expect(request.request.body.token === replacement).toBeTrue();expect(request.request.body.token === first).toBeFalse();
    request.flush(null, { status: 204, statusText: 'No Content' });
  });
  it('expires in-memory proof and times out a submitted request without retry', fakeAsync(() => {
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'Chosen replacement password!42');component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/auth/registrations/activate');tick(20001);
    expect(request.cancelled).toBeTrue();expect(component.available()).toBeFalse();expect(component.notice()).toContain('may have completed');
    tick(600000);http.expectNone(() => true);fixture.destroy();
  }));
  it('discards an unused proof after ten minutes', fakeAsync(() => {
    const { fixture, component, http } = setup();tick(600000);
    expect(component.available()).toBeFalse();component.submit(new Event('submit'));http.expectNone(() => true);fixture.destroy();
  }));
  it('cancels and discards on pagehide or destruction without assuming server rollback', () => {
    const { fixture, component, http } = setup();passwords(fixture.nativeElement, 'Valid chosen password!42');component.submit(new Event('submit'));
    const request = http.expectOne('/api/v1/auth/registrations/activate');component.leave();expect(request.cancelled).toBeTrue();expect(component.available()).toBeFalse();
    fixture.destroy();
  });
});
