import type { Mock } from 'vitest';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AuthService, BROWSER_CSRF_HEADER } from '../auth/auth.service';
import { BrowserSessionService } from '../auth/browser-session.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../injectionTokens';
import { httpErrorMessage } from './http-error-message';
import { BROWSER_CSRF_RETRY, SessionFailures, VAULT_WRITE_UNCERTAIN } from './session-failure';
import { VaultPageComponent } from './vault/vault.component';

const SEARCH = '/api/v1/vault/items/search';
const STALE = { error: 'browser_csrf_required' };

/** #435: stale-CSRF and expired-session answers on Vault requests reconcile the session instead of a generic message. */
describe('SessionFailures (#435)', () => {
  let refresh: Mock;

  function configure(transport: 'bearer' | 'browser-cookie') {
    refresh = vi.fn().mockResolvedValue(undefined);
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: transport },
      { provide: BrowserSessionService, useValue: { enabled: transport === 'browser-cookie', supported: () => true,
        discover: () => Promise.resolve(false), refreshPresentation: refresh } }] });
  }

  beforeEach(() => { sessionStorage.clear();localStorage.clear(); });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  it('refreshes the presentation once and asks for a retry on a browser-cookie CSRF refusal', () => {
    configure('browser-cookie');
    const auth = TestBed.inject(AuthService);
    auth.setBrowserSession('owner@example.invalid', 'stale-csrf');
    const marker = auth.token();
    expect(TestBed.inject(SessionFailures).message({ status: 403, error: STALE }, 'save this Vault item')).toBe(BROWSER_CSRF_RETRY);
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(auth.token()).toBe(marker);
    // The session was replaced while the request was on its way (ADR-0041 §9).
    expect(TestBed.inject(SessionFailures).stale({ status: 403, error: { error: 'browser_csrf_replaced' } })).toBe(BROWSER_CSRF_RETRY);
    expect(TestBed.inject(SessionFailures).stale({ status: 403, error: { code: 'EXPORT_REAUTH_FAILED' } })).toBeNull();
  });

  it('keeps the shared message for any other 403 and in bearer builds', () => {
    configure('browser-cookie');
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const failures = TestBed.inject(SessionFailures);
    for (const error of [null, {}, { error: 'denied' }, { error: 42 }, 'browser_csrf_required']) {
      expect(failures.message({ status: 403, error }, 'load Vault')).toBe(httpErrorMessage(403, 'load Vault'));
    }
    expect(failures.message({ status: 503, error: { error: 'browser_csrf_unavailable' } }, 'load Vault'))
      .toBe(httpErrorMessage(503, 'load Vault'));
    expect(refresh).not.toHaveBeenCalled();
  });

  it('says an uncertain Vault write may have been saved, and keeps the shared 503 message otherwise', () => {
    configure('bearer');
    const failures = TestBed.inject(SessionFailures);
    expect(failures.message({ status: 503, error: { code: 'VAULT_WRITE_UNCERTAIN' } }, 'save this Vault item'))
      .toBe(VAULT_WRITE_UNCERTAIN);
    for (const error of [null, {}, { code: 'VAULT_ANCHOR_UNAVAILABLE' }, { code: 42 }, { error: 'VAULT_WRITE_UNCERTAIN' }]) {
      expect(failures.message({ status: 503, error }, 'save this Vault item')).toBe(httpErrorMessage(503, 'save this Vault item'));
    }
    expect(failures.message({ status: 500, error: { code: 'VAULT_WRITE_UNCERTAIN' } }, 'save this Vault item'))
      .toBe(httpErrorMessage(500, 'save this Vault item'));
  });

  it('does not treat a CSRF-looking 403 as stale in bearer builds', () => {
    configure('bearer');
    sessionStorage.setItem('keynest.token', 'session-token');
    expect(TestBed.inject(SessionFailures).message({ status: 403, error: STALE }, 'load Vault')).toBe(httpErrorMessage(403, 'load Vault'));
    expect(refresh).not.toHaveBeenCalled();
  });

  it('drops the tab state on a 401', () => {
    configure('browser-cookie');
    const auth = TestBed.inject(AuthService);
    auth.setBrowserSession('owner@example.invalid', 'session-csrf');
    expect(TestBed.inject(SessionFailures).message({ status: 401 }, 'load Vault')).toBe(httpErrorMessage(401, 'load Vault'));
    expect(auth.signedIn()).toBe(false);
    expect(auth.authHeaders().has(BROWSER_CSRF_HEADER)).toBe(false);
    expect(refresh).not.toHaveBeenCalled();
  });

  describe('on the Vault page in a browser-cookie build', () => {
    beforeEach(() => {
      configure('browser-cookie');
      TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'stale-csrf');
      vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    });

    it('asks for a retry after a stale-CSRF refusal and keeps the tab signed in', () => {
      const fixture = TestBed.createComponent(VaultPageComponent);
      const http = TestBed.inject(HttpTestingController);
      http.expectOne(SEARCH).flush(STALE, { status: 403, statusText: 'Forbidden' });
      fixture.detectChanges();
      expect(fixture.componentInstance.loadFailure()).toBe(BROWSER_CSRF_RETRY);
      expect(refresh).toHaveBeenCalledTimes(1);
      expect(TestBed.inject(AuthService).signedIn()).toBe(true);
      fixture.destroy();
    });

    it('returns to sign-in after an expired or revoked session', () => {
      const fixture = TestBed.createComponent(VaultPageComponent);
      const http = TestBed.inject(HttpTestingController);
      http.expectOne(SEARCH).flush(null, { status: 401, statusText: 'Unauthorized' });
      fixture.detectChanges();
      expect(TestBed.inject(AuthService).signedIn()).toBe(false);
      expect(fixture.componentInstance.loadFailure()).toContain('Sign in');
      expect(refresh).not.toHaveBeenCalled();
      fixture.destroy();
    });
  });
});
