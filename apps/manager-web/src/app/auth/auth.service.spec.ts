import { TestBed } from '@angular/core/testing';
import { SESSION_TRANSPORT } from '../injectionTokens';
import { AuthService, BROWSER_CSRF_HEADER } from './auth.service';

function service(transport: 'bearer' | 'browser-cookie' = 'bearer'): AuthService {
  TestBed.configureTestingModule({ providers: [{ provide: SESSION_TRANSPORT, useValue: transport }] });
  return TestBed.inject(AuthService);
}

describe('AuthService', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
  });

  it('stores the bearer only for the browser tab session', () => {
    const auth = service();

    auth.setSession('opaque-token', 'user@example.com');

    expect(sessionStorage.getItem('keynest.token')).toBe('opaque-token');
    expect(localStorage.getItem('keynest.token')).toBeNull();
  });

  it('deletes a legacy localStorage token instead of restoring it', () => {
    localStorage.setItem('keynest.token', 'legacy-token');

    const auth = service();

    expect(auth.token()).toBe('');
    expect(localStorage.getItem('keynest.token')).toBeNull();
  });

  it('clears session and legacy storage on logout', () => {
    const auth = service();
    auth.setSession('opaque-token', 'user@example.com');
    localStorage.setItem('keynest.token', 'legacy-token');

    auth.clearSession();

    expect(auth.token()).toBe('');
    expect(sessionStorage.getItem('keynest.token')).toBeNull();
    expect(localStorage.getItem('keynest.token')).toBeNull();
  });

  it('keeps the bearer transport by default and never sends a CSRF header there', () => {
    const auth = TestBed.inject(AuthService);
    expect(auth.browserCookie).toBeFalse();
    auth.setSession('opaque-token', 'user@example.com');
    expect(auth.authHeaders().get('Authorization')).toBe('Bearer opaque-token');
    expect(auth.authHeaders().has(BROWSER_CSRF_HEADER)).toBeFalse();
    expect(() => auth.setBrowserSession('user@example.com', 'synthetic-csrf')).toThrowError(/not enabled/);
  });

  describe('in browser-cookie mode (#413)', () => {
    it('discards both bearer storages at switch and never restores a bearer', () => {
      sessionStorage.setItem('keynest.token', 'old-bearer');
      localStorage.setItem('keynest.token', 'legacy-bearer');

      const auth = service('browser-cookie');

      expect(auth.signedIn()).toBeFalse();
      expect(sessionStorage.getItem('keynest.token')).toBeNull();
      expect(localStorage.getItem('keynest.token')).toBeNull();
      expect(() => auth.setSession('bearer', 'user@example.com')).toThrowError(/not used/);
    });

    it('keeps identity and CSRF in memory only and sends CSRF instead of Authorization', () => {
      const auth = service('browser-cookie');
      expect(auth.authHeaders().keys()).toEqual([]);

      auth.setBrowserSession('user@example.com', 'synthetic-csrf');

      expect(auth.signedIn()).toBeTrue();
      expect(auth.email()).toBe('user@example.com');
      expect(auth.token()).toMatch(/^browser-session:[0-9a-f-]{36}$/);
      expect(auth.token()).not.toContain('synthetic-csrf');
      expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('synthetic-csrf');
      expect(auth.authHeaders().has('Authorization')).toBeFalse();
      expect(sessionStorage.length).toBe(0);
      expect(localStorage.length).toBe(0);

      auth.clearSession();
      expect(auth.signedIn()).toBeFalse();
      expect(auth.authHeaders().keys()).toEqual([]);
    });

    it('keeps the marker when the server re-presents the same session and only replaces CSRF', () => {
      const auth = service('browser-cookie');
      auth.setBrowserSession('user@example.com', 'first');
      const marker = auth.token();
      auth.refreshBrowserSession('user@example.com', 'second');
      expect(auth.token()).toBe(marker);
      expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('second');
      auth.refreshBrowserSession('other@example.com', 'third');
      expect(auth.token()).not.toBe(marker);
      expect(auth.email()).toBe('other@example.com');
      auth.clearSession();
      auth.refreshBrowserSession('user@example.com', 'fourth');
      expect(auth.signedIn()).toBeTrue();
    });

    it('gives every new view of the session a new marker, so stale answers are dropped', () => {
      const auth = service('browser-cookie');
      auth.setBrowserSession('user@example.com', 'first');
      const first = auth.token();
      auth.setBrowserSession('user@example.com', 'second');
      expect(auth.token()).not.toBe(first);
    });
  });
});

/** #438 review follow-up: the browser session's emailVerified lifecycle. */
describe('AuthService emailVerified in browser-cookie builds', () => {
  beforeEach(() => TestBed.configureTestingModule({ providers: [{ provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }] }));
  it('is set by the presentation, kept or updated on a same-account refresh, replaced on another account and cleared', () => {
    const auth = TestBed.inject(AuthService);
    expect(auth.emailVerified()).toBeNull();
    auth.setBrowserSession('owner@example.invalid', 'csrf-a', false);
    const marker = auth.token();
    expect(auth.emailVerified()).toBeFalse();
    auth.refreshBrowserSession('owner@example.invalid', 'csrf-b');
    expect(auth.emailVerified()).withContext('absent value keeps the known one').toBeFalse();
    expect(auth.token()).toBe(marker);
    auth.refreshBrowserSession('owner@example.invalid', 'csrf-c', true);
    expect(auth.emailVerified()).toBeTrue();expect(auth.token()).toBe(marker);
    auth.refreshBrowserSession('other@example.invalid', 'csrf-d');
    expect(auth.token()).not.toBe(marker);
    expect(auth.emailVerified()).withContext('another account starts unknown').toBeNull();
    auth.clearSession();
    expect(auth.emailVerified()).toBeNull();
  });
});
