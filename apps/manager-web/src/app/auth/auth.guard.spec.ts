import { TestBed } from '@angular/core/testing';
import { ActivatedRouteSnapshot, provideRouter, Router, RouterStateSnapshot, UrlTree } from '@angular/router';
import { authGuard, bearerOnlyGuard } from './auth.guard';
import { BrowserSessionService } from './browser-session.service';
import { SESSION_TRANSPORT } from '../injectionTokens';
import { AuthService } from './auth.service';

describe('authGuard', () => {
  beforeEach(() => {
    sessionStorage.clear();
    localStorage.clear();
    TestBed.configureTestingModule({ providers: [provideRouter([])] });
  });

  afterEach(() => {
    sessionStorage.clear();
    localStorage.clear();
  });

  function activateVault() {
    return TestBed.runInInjectionContext(() => authGuard(
      {} as ActivatedRouteSnapshot,
      { url: '/vault' } as RouterStateSnapshot
    ));
  }

  function expectHomeRedirect(): void {
    const result = activateVault();
    expect(result instanceof UrlTree).toBeTrue();
    expect(TestBed.inject(Router).serializeUrl(result as UrlTree)).toBe('/');
  }

  it('redirects a signed-out visitor to the landing page', () => {
    expectHomeRedirect();
  });

  it('allows a restored tab session to enter the vault', () => {
    sessionStorage.setItem('keynest.token', 'tab-session-token');
    expect(activateVault()).toBeTrue();
  });

  it('rejects a legacy localStorage bearer and removes it', () => {
    localStorage.setItem('keynest.token', 'legacy-token');
    expectHomeRedirect();
    expect(localStorage.getItem('keynest.token')).toBeNull();
  });

  it('redirects again after the tab session is cleared', () => {
    const auth = TestBed.inject(AuthService);
    auth.setSession('tab-session-token', 'user@example.com');
    expect(activateVault()).toBeTrue();

    auth.clearSession();

    expectHomeRedirect();
  });
});

describe('authGuard in browser-cookie mode (#413)', () => {
  function configure(found: boolean) {
    const discover = jasmine.createSpy('discover').and.resolveTo(found);
    TestBed.configureTestingModule({ providers: [provideRouter([]),
      { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: BrowserSessionService, useValue: { enabled: true, discover } }] });
    return discover;
  }
  function activate() {
    return TestBed.runInInjectionContext(() => authGuard({} as ActivatedRouteSnapshot, { url: '/vault' } as RouterStateSnapshot));
  }

  it('reconciles with the server before admitting a reloaded tab', async () => {
    const discover = configure(true);
    expect(await activate()).toBeTrue();
    expect(discover).toHaveBeenCalledTimes(1);
  });

  it('returns to the landing page when no browser session exists', async () => {
    configure(false);
    const result = await activate();
    expect(result instanceof UrlTree).toBeTrue();
    expect(TestBed.inject(Router).serializeUrl(result as UrlTree)).toBe('/');
  });

  it('does not ask the server again while the tab already holds the session', () => {
    const discover = configure(true);
    TestBed.inject(AuthService).setBrowserSession('user@example.com', 'synthetic-csrf');
    expect(activate()).toBeTrue();
    expect(discover).not.toHaveBeenCalled();
  });

  it('sends editing pages back to the Vault, which bearer builds keep', () => {
    configure(true);
    const result = TestBed.runInInjectionContext(() => bearerOnlyGuard({} as ActivatedRouteSnapshot, { url: '/vault/new' } as RouterStateSnapshot));
    expect(TestBed.inject(Router).serializeUrl(result as UrlTree)).toBe('/vault');
  });
});

describe('bearerOnlyGuard in bearer builds', () => {
  it('admits editing pages', () => {
    TestBed.configureTestingModule({ providers: [provideRouter([])] });
    expect(TestBed.runInInjectionContext(() => bearerOnlyGuard({} as ActivatedRouteSnapshot, { url: '/vault/new' } as RouterStateSnapshot))).toBeTrue();
  });
});
