import type { Mock } from 'vitest';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { API_BASE_URL, SESSION_TRANSPORT } from '../injectionTokens';
import { AccountPageComponent } from '../pages/account/account.component';
import { SetupComponent } from '../pages/setup/setup.component';
import { VaultPageComponent } from '../pages/vault/vault.component';
import { VaultItem } from '../pages/vault/vault-item';
import { VaultCreatePageComponent } from '../pages/vault/vault-create.component';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from '../app.routes';
import { AuthFormComponent } from './auth-form.component';
import { AuthService, BROWSER_CSRF_HEADER } from './auth.service';
import { Passkeys } from './passkey';
import { BROWSER_SESSION_UNSUPPORTED, BROWSER_SIGN_OUT_UNCERTAIN, BrowserSessionService } from './browser-session.service';
import { ShellComponent } from '../layout/shell/shell.component';
import { GeneratePasswordPageComponent } from '../pages/tools/generate-password.component';
import { HomePageComponent } from '../pages/home/home.component';
import { OverviewPageComponent } from '../pages/overview/overview.component';
import { emptyOverview } from '../pages/overview/overview-test-data';
import { PasswordHealthComponent } from '../pages/overview/password-health.component';

const sample: VaultItem = { id: '00000000-0000-0000-0000-000000000001', label: 'Example account', username: 'demo-user', url: 'https://example.test/login', policyId: 'keynest.default.v1' };

/** #413 slice 4: pages built with KEYNEST_SESSION_TRANSPORT=browser-cookie. */
describe('Browser-cookie builds', () => {
  let signIn: Mock;
  let supported = true;
  let signOut: Mock;
  let completeSignIn: Mock;
  let cancelCodeStep: Mock;
  let refreshPresentation: Mock;
  let codeStepPasskey: Mock;
  let spendCodeStepPasskey: Mock;
  let getPasskey: Mock;

  beforeEach(() => {
    sessionStorage.clear();localStorage.clear();supported = true;
    signIn = vi.fn();
    signOut = vi.fn().mockResolvedValue('signed-out');
    completeSignIn = vi.fn();cancelCodeStep = vi.fn();refreshPresentation = vi.fn().mockResolvedValue(undefined);
    codeStepPasskey = vi.fn(() => ({ challenge: 'c3ludGhldGlj' }));spendCodeStepPasskey = vi.fn();getPasskey = vi.fn();
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: BrowserSessionService, useValue: { enabled: true, supported: () => supported, signIn, signOut, completeSignIn, cancelCodeStep, refreshPresentation,
        codeStepPasskey, spendCodeStepPasskey } },
      { provide: Passkeys, useValue: { supported: () => true, get: getPasskey, create: vi.fn() } }] });
  });
  afterEach(() => { TestBed.inject(HttpTestingController).match('/api/v1/account/second-factor');TestBed.inject(HttpTestingController).match('/api/v1/vault/site-rules');TestBed.inject(HttpTestingController).match('/api/v1/account/agents');TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  describe('sign-in form', () => {
    function form(mode: 'signin' | 'signup' = 'signin') {
      const fixture = TestBed.createComponent(AuthFormComponent);
      fixture.componentRef.setInput('mode', mode);fixture.detectChanges();
      return { fixture, form: fixture.componentInstance, host: fixture.nativeElement as HTMLElement };
    }

    it('asks for the code after the password and handles each code-step outcome (ADR-0029)', async () => {
      const settle = async () => { for (let i = 0; i < 3; i++) await Promise.resolve(); };
      const { form: entry, fixture } = form();
      const done = vi.fn();entry.authenticated.subscribe(done);
      const password = async () => {
        signIn.mockResolvedValueOnce({ outcome: 'code-needed', expiresAt: Date.now() + 5 * 60_000, passkey: false, passkeyRequired: false });
        entry.email.set('owner@example.invalid');entry.password.set('Synthetic browser passphrase!42');
        entry.submit();await settle();fixture.detectChanges();
        expect(entry.step()).toBe('code');expect(entry.password()).toBe('');
      };
      await password();
      expect((fixture.nativeElement as HTMLElement).querySelector('#auth-code')).not.toBeNull();
      completeSignIn.mockResolvedValueOnce({ outcome: 'retry', status: 401 });
      entry.code.set('123 456');entry.submit();await settle();
      expect(completeSignIn).toHaveBeenLastCalledWith({ code: '123456' });
      expect(entry.step()).toBe('code');expect(entry.error()).toContain('not accepted');expect(entry.code()).toBe('');
      completeSignIn.mockResolvedValueOnce({ outcome: 'unknown' });
      entry.code.set('123456');entry.submit();await settle();
      expect(entry.step()).toBe('password');expect(entry.error()).toContain('unknown');
      expect(cancelCodeStep).toHaveBeenCalled();
      await password();
      completeSignIn.mockResolvedValueOnce({ outcome: 'restart', status: 403 });
      entry.toggleRecoveryCode();entry.code.set('abcd-efgh-jkmn-pqrs');entry.submit();await settle();
      expect(completeSignIn).toHaveBeenLastCalledWith({ recoveryCode: 'abcd-efgh-jkmn-pqrs' });
      expect(entry.step()).toBe('password');expect(entry.error()).toContain('step ended');
      await password();
      completeSignIn.mockResolvedValueOnce({ outcome: 'signed-in' });
      entry.code.set('654321');entry.submit();await settle();
      expect(done).toHaveBeenCalledTimes(1);expect(entry.step()).toBe('password');
      TestBed.inject(HttpTestingController).expectNone('/api/v1/auth/login/second-factor');
    });

    it('offers the passkey on the code step, hides the code when Passkey required is on, and sends the response (ADR-0034)', async () => {
      const settle = async () => { for (let i = 0; i < 3; i++) await Promise.resolve(); };
      const { form: entry, fixture, host } = form();
      const done = vi.fn();entry.authenticated.subscribe(done);
      const password = async (passkeyRequired: boolean) => {
        signIn.mockResolvedValueOnce({ outcome: 'code-needed', expiresAt: Date.now() + 5 * 60_000, passkey: true, passkeyRequired });
        entry.email.set('owner@example.invalid');entry.password.set('Synthetic browser passphrase!42');
        entry.submit();await settle();fixture.detectChanges();
      };
      await password(true);
      expect(host.querySelector('#auth-passkey')).not.toBeNull();expect(host.querySelector('#auth-code')).toBeNull();
      getPasskey.mockResolvedValueOnce({ outcome: 'cancelled' });
      await entry.usePasskey();
      expect(entry.error()).toContain('not used');expect(completeSignIn).not.toHaveBeenCalled();expect(spendCodeStepPasskey).not.toHaveBeenCalled();
      getPasskey.mockResolvedValueOnce({ outcome: 'done', credential: '{"id":"synthetic"}' });
      completeSignIn.mockResolvedValueOnce({ outcome: 'retry', status: 401 });
      await entry.usePasskey();fixture.detectChanges();
      expect(completeSignIn).toHaveBeenLastCalledWith({ passkey: '{"id":"synthetic"}' });
      expect(spendCodeStepPasskey).toHaveBeenCalled();expect(entry.step()).toBe('code');
      expect(host.querySelector('#auth-passkey')).toBeNull();
      entry.startOver();
      await password(false);
      expect(host.querySelector('#auth-passkey')).not.toBeNull();expect(host.querySelector('#auth-code')).not.toBeNull();
      getPasskey.mockResolvedValueOnce({ outcome: 'done', credential: '{"id":"synthetic"}' });
      completeSignIn.mockResolvedValueOnce({ outcome: 'signed-in' });
      await entry.usePasskey();
      expect(done).toHaveBeenCalled();
    });

    it('signs in through the browser session, never the bearer route, and clears the password field', async () => {
      signIn.mockResolvedValue({ outcome: 'signed-in' });
      const { form: entry } = form();
      const done = vi.fn();entry.authenticated.subscribe(done);
      entry.email.set(' owner@example.invalid ');entry.password.set('Synthetic browser passphrase!42');
      entry.submit();
      expect(entry.password()).toBe('');
      expect(signIn).toHaveBeenCalledExactlyOnceWith('owner@example.invalid', 'Synthetic browser passphrase!42');
      await signIn.mock.results.at(-1)!.value;await Promise.resolve();
      expect(done).toHaveBeenCalled();
      TestBed.inject(HttpTestingController).expectNone('/api/v1/auth/login');
    });

    it('explains refusals and an unknown result without retrying', async () => {
      const { form: entry } = form();
      for (const [result, text] of [[{ outcome: 'refused', status: 401 }, 'incorrect'], [{ outcome: 'refused', status: 403 }, 'refused this browser request'],
        [{ outcome: 'refused', status: 409 }, 'already signed in'], [{ outcome: 'off' }, 'KEYNEST_BROWSER_ORIGIN'],
        [{ outcome: 'unknown' }, 'will not be retried']] as const) {
        signIn.mockResolvedValue(result);
        entry.email.set('owner@example.invalid');entry.password.set('Synthetic browser passphrase!42');entry.submit();
        await signIn.mock.results.at(-1)!.value;await Promise.resolve();
        expect(entry.error()).toContain(text);
      }
      expect(signIn).toHaveBeenCalledTimes(5);
    });

    it('waits for a starting API, then signs in again only when the first attempt never reached it (#467)', async () => {
      vi.useFakeTimers();
      const http = TestBed.inject(HttpTestingController);
      const healthy = { status: 'ok', product: 'keynest-manager-api', policyId: 'default' };
      const { form: entry } = form();
      const done = vi.fn();entry.authenticated.subscribe(done);
      signIn.mockReturnValueOnce(Promise.resolve({ outcome: 'starting', starting: 'not-reached' })).mockReturnValueOnce(Promise.resolve({ outcome: 'signed-in' }));
      entry.email.set('owner@example.invalid');entry.password.set('Synthetic browser passphrase!42');entry.submit();
      await vi.advanceTimersByTimeAsync(0);
      expect(entry.password()).toBe('');expect(entry.waiting()).toBe(true);expect(signIn).toHaveBeenCalledTimes(1);
      await vi.advanceTimersByTimeAsync(1000);http.expectOne('/api/v1/tools/health').flush(healthy);await vi.advanceTimersByTimeAsync(0);
      expect(signIn).toHaveBeenCalledTimes(2);
      expect(signIn.mock.lastCall!).toEqual(['owner@example.invalid', 'Synthetic browser passphrase!42']);
      expect(done).toHaveBeenCalledTimes(1);expect(entry.waiting()).toBe(false);

      signIn.mockClear();signIn.mockResolvedValue({ outcome: 'starting', starting: 'maybe-reached' });
      entry.email.set('owner@example.invalid');entry.password.set('Synthetic browser passphrase!42');entry.submit();
      await vi.advanceTimersByTimeAsync(0);await vi.advanceTimersByTimeAsync(1000);http.expectOne('/api/v1/tools/health').flush(healthy);await vi.advanceTimersByTimeAsync(0);
      expect(signIn).toHaveBeenCalledTimes(1);expect(entry.pending()).toBe(false);expect(entry.error()).toContain('Sign in again');
      http.expectNone('/api/v1/auth/login');
    });

    it('requests a signup link without any credential, and starts no session', () => {
      const { form: entry, fixture, host } = form();
      const switcher = [...host.querySelectorAll('button')].find(button => button.textContent?.trim() === 'Create an account');
      switcher?.click();fixture.detectChanges();
      expect(entry.mode()).toBe('signup');expect(host.querySelector('input[type=password]')).toBeNull();
      const submit = host.querySelector<HTMLButtonElement>('button[type=submit]');
      expect(submit?.textContent).toContain('Email verification link');expect(submit?.disabled).toBe(false);
      entry.email.set('new@example.invalid');entry.submit();entry.submit();
      const request = TestBed.inject(HttpTestingController).expectOne('/api/v1/auth/registrations/request');
      // The API refuses these routes when a Keynest browser cookie comes along (400 ambiguous_credentials).
      expect(request.request.credentials).toBe('omit');expect(request.request.withCredentials).toBe(false);
      expect(request.request.headers.has('Authorization')).toBe(false);expect(request.request.headers.has(BROWSER_CSRF_HEADER)).toBe(false);
      expect(Object.keys(request.request.body)).toEqual(['email']);
      request.flush({ message: 'accepted' }, { status: 202, statusText: 'Accepted' });
      expect(entry.notice()).toContain('If this address can be used');expect(entry.pending()).toBe(false);
      expect(signIn).not.toHaveBeenCalled();expect(TestBed.inject(AuthService).signedIn()).toBe(false);
    });

    it('explains a signup the instance cannot mail, or that was refused, without retrying', () => {
      const { form: entry } = form('signup');const http = TestBed.inject(HttpTestingController);
      for (const [status, text] of [[503, 'unavailable on this instance'], [429, 'Too many requests'], [0, 'may have been accepted']] as const) {
        entry.email.set('new@example.invalid');entry.submit();
        const request = http.expectOne('/api/v1/auth/registrations/request');
        if (status) request.flush({}, { status, statusText: 'Refused' });
        else request.error(new ProgressEvent('error'));
        expect(entry.error()).toContain(text);expect(entry.pending()).toBe(false);
      }
      http.expectNone('/api/v1/auth/registrations/request');
    });

    it('drops a pending signup when this tab takes up a session from another one', () => {
      const { form: entry, fixture } = form('signup');
      entry.email.set('new@example.invalid');entry.submit();
      const request = TestBed.inject(HttpTestingController).expectOne('/api/v1/auth/registrations/request');
      TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');fixture.detectChanges();
      expect(request.cancelled).toBe(true);expect(entry.pending()).toBe(false);expect(entry.notice()).toBe('');
    });

    it('refuses signup too when this browser could not sign in afterwards', () => {
      supported = false;
      const { form: entry, host } = form('signup');
      expect(host.querySelector<HTMLButtonElement>('button[type=submit]')?.disabled).toBe(true);
      entry.email.set('new@example.invalid');entry.submit();
      expect(entry.error()).toBe(BROWSER_SESSION_UNSUPPORTED);
      TestBed.inject(HttpTestingController).expectNone('/api/v1/auth/registrations/request');
    });

    it('refuses sign-in with guidance when Web Locks are unavailable', () => {
      supported = false;
      const { form: entry, host } = form();
      expect(host.querySelector('#browser-session-unsupported')?.textContent).toContain('Web Locks');
      entry.email.set('owner@example.invalid');entry.password.set('Synthetic browser passphrase!42');entry.submit();
      expect(entry.error()).toBe(BROWSER_SESSION_UNSUPPORTED);
      expect(entry.password()).toBe('');
      expect(signIn).not.toHaveBeenCalled();
    });
  });

  it('account settings offer every owner operation, and never call the bearer identity route', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const fixture = TestBed.createComponent(AccountPageComponent);fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    TestBed.inject(HttpTestingController).expectNone('/api/v1/auth/me');
    for (const id of ['#open-change-password', '#open-sign-out-devices']) expect(host.querySelector(id), id).not.toBeNull();
    expect(host.querySelector('#request-email-verification'), 'verified or unknown mailbox').toBeNull();
    expect(host.querySelector('#browser-session-account-notice')).toBeNull();
    for (const id of ['#password-policy-heading', '#ai-settings']) expect(host.querySelector(id), id).not.toBeNull();
    expect(host.querySelector('#browser-session-settings-notice')).toBeNull();
    expect([...host.querySelectorAll('button')].map(button => button.textContent?.trim())).toContain('Sign out');
    // ADR-0029: the two-step section loads its status with the CSRF header and no bearer.
    const twoStep = TestBed.inject(HttpTestingController).expectOne('/api/v1/account/second-factor');
    expect(twoStep.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(twoStep.request.headers.has('Authorization')).toBe(false);
    twoStep.flush({ enabled: false, enabledAt: null, recoveryCodesLeft: 0, setupAvailable: true });fixture.detectChanges();
    expect(host.querySelector('#two-step-enable')).not.toBeNull();
    // #413 slice 8a: the policy settings load with the CSRF header and no bearer.
    fixture.componentInstance.policyOpen.set(true);fixture.detectChanges();
    const policy = TestBed.inject(HttpTestingController).expectOne('/api/v1/account/password-policy');
    expect(policy.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(policy.request.headers.has('Authorization')).toBe(false);
    policy.flush({ id: 'keynest.default.v1', name: 'Default', mode: 'default', rules: {
      minLength: 15, maxLength: 128, requiredGroups: [], minCategories: 0, excludeAmbiguous: false, bannedSubstrings: [], bannedRegexes: [] } });
    fixture.destroy();
  });

  it('account settings offer email verification when the session reports an unverified mailbox', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf', false);
    const fixture = TestBed.createComponent(AccountPageComponent);fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    TestBed.inject(HttpTestingController).expectNone('/api/v1/auth/me');
    expect(host.querySelector('#request-email-verification')).not.toBeNull();
    expect(host.querySelector('#email-verification-pending')?.textContent).toContain('in this browser');
    TestBed.inject(AuthService).emailVerified.set(true);fixture.detectChanges();
    expect(host.querySelector('#request-email-verification')).toBeNull();
    fixture.destroy();
  });

  it('the Vault reads, reveals and deletes with the CSRF header and offers export and restore', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const fixture = TestBed.createComponent(VaultPageComponent);
    const http = TestBed.inject(HttpTestingController);
    const search = http.expectOne('/api/v1/vault/items/search');
    expect(search.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(search.request.headers.has('Authorization')).toBe(false);
    search.flush({ asOf: '2026-12-03T12:00:00Z', items: [sample], totalMatches: 1, page: 0, size: 10, totalPages: 1,
      counts: { total: 1, expired: 0, soon: 0, upcoming: 0, later: 0, unset: 1 } });
    fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    const labels = () => [...host.querySelectorAll('button, a')].map(control => control.textContent?.trim() ?? '');
    for (const present of ['Restore', 'Export', 'Add Vault item']) expect(labels()).toContain(present);
    expect(host.querySelector('input[type=checkbox]')).not.toBeNull();
    expect(host.querySelector('#browser-session-vault-notice')).toBeNull();
    fixture.componentInstance.openItem(sample.id);fixture.detectChanges();
    // ADR-0030 §4: the opened item's change-password link comes over the cookie with the CSRF header.
    const siteRules = http.expectOne('/api/v1/vault/site-rules');
    expect(siteRules.request.body).toEqual({ url: sample.url });
    expect(siteRules.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(siteRules.request.headers.has('Authorization')).toBe(false);
    siteRules.flush({ host: 'example.test', site: null, status: 'NOT_LISTED', policy: null, accountPolicy: null, notKept: [],
      changePasswordUrl: 'https://example.test/.well-known/change-password' });fixture.detectChanges();
    expect(host.querySelector<HTMLAnchorElement>('.change-password-link')?.href).toBe('https://example.test/.well-known/change-password');
    expect(labels().some(label => label.includes('Reveal'))).toBe(true);
    for (const present of ['Edit details', 'Rotate', 'Delete']) expect(labels().some(label => label.includes(present)), present).toBe(true);
    fixture.componentInstance.reveal(sample.id);
    const reveal = http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`);
    expect(reveal.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    reveal.flush({ password: 'synthetic secret' });
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    fixture.componentInstance.remove(sample.id);
    const removal = http.expectOne(request => request.method === 'DELETE' && request.url === `/api/v1/vault/items/${sample.id}`);
    expect(removal.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(removal.request.headers.has('Authorization')).toBe(false);
    removal.flush({ status: 'deleted' });
    http.expectOne('/api/v1/vault/items/search').flush({ asOf: '2026-12-03T12:00:00Z', items: [], totalMatches: 0, page: 0, size: 10,
      totalPages: 0, counts: { total: 0, expired: 0, soon: 0, upcoming: 0, later: 0, unset: 0 } });
    fixture.destroy();
  });

  it('checks password health with the CSRF header and never a bearer (ADR-0028)', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const fixture = TestBed.createComponent(PasswordHealthComponent);fixture.detectChanges();
    fixture.componentInstance.check();
    const health = TestBed.inject(HttpTestingController).expectOne(request => request.method === 'POST' && request.url === '/api/v1/vault/health');
    expect(health.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(health.request.headers.has('Authorization')).toBe(false);
    health.flush({ asOf: '2026-12-16T08:00:00Z', policyId: 'keynest.default.v1', checkedCount: 0, attentionCount: 0, failsCurrentRules: [],
      reused: [], expired: [], expiresSoon: [], notChangedInOverAYear: [], unchecked: [] });
    expect(fixture.componentInstance.report()?.checkedCount).toBe(0);
    fixture.destroy();
  });

  it('adds a Vault item with the CSRF header and never a bearer', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const fixture = TestBed.createComponent(VaultCreatePageComponent);fixture.detectChanges();
    const router = TestBed.inject(Router);vi.spyOn(router, 'navigateByUrl').mockResolvedValue(true);
    fixture.componentInstance.label.set('Cookie example');
    const password = document.createElement('input');password.value = 'Synthetic password!42';
    fixture.componentInstance.save(new Event('submit'), password);
    expect(password.value).toBe('');
    const create = TestBed.inject(HttpTestingController).expectOne(request => request.method === 'POST' && request.url === '/api/v1/vault/items');
    expect(create.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(create.request.headers.has('Authorization')).toBe(false);
    create.flush({ id: sample.id });
    expect(router.navigateByUrl).toHaveBeenCalledWith('/vault');
  });

  it('first-owner setup signs in through the browser session after creating the owner', async () => {
    signIn.mockResolvedValue({ outcome: 'signed-in' });
    const fixture = TestBed.createComponent(SetupComponent);
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/auth/bootstrap').flush({ open: true });fixture.detectChanges();
    const router = TestBed.inject(Router);vi.spyOn(router, 'navigateByUrl').mockResolvedValue(true);
    const host = fixture.nativeElement as HTMLElement;
    host.querySelector<HTMLInputElement>('#setup-token')!.value = 'A'.repeat(21) + '_' + 'b'.repeat(21);
    host.querySelector<HTMLInputElement>('#setup-email')!.value = 'owner@example.invalid';
    host.querySelector<HTMLInputElement>('#setup-password')!.value = 'Synthetic owner password!42';
    host.querySelector<HTMLInputElement>('#setup-confirmation')!.value = 'Synthetic owner password!42';
    fixture.componentInstance.submit(new Event('submit'));
    http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap').flush({ code: 'BOOTSTRAP_OWNER_CREATED' }, { status: 201, statusText: 'Created' });
    await signIn.mock.results.at(-1)!.value;await new Promise(resolve => setTimeout(resolve));
    expect(signIn).toHaveBeenCalledExactlyOnceWith('owner@example.invalid', 'Synthetic owner password!42');
    http.expectNone('/api/v1/auth/login');
    expect(router.navigateByUrl).toHaveBeenCalledWith('/overview');
  });

  it('asks every few minutes whether the session still lives, never while the page is hidden (ADR-0033 §2)', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    const shell = TestBed.createComponent(ShellComponent);shell.detectChanges();
    const start = Date.now();
    shell.componentInstance.checkIdle(start + 60_000);expect(refreshPresentation).not.toHaveBeenCalled();
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden');
    shell.componentInstance.checkIdle(start + ShellComponent.RECHECK_MS + 1);expect(refreshPresentation).not.toHaveBeenCalled();
    visibility.mockReturnValue('visible');
    shell.componentInstance.checkIdle(start + ShellComponent.RECHECK_MS + 1);expect(refreshPresentation).toHaveBeenCalledTimes(1);
    shell.componentInstance.checkIdle(start + ShellComponent.RECHECK_MS + 60_000);expect(refreshPresentation).toHaveBeenCalledTimes(1);
    shell.componentInstance.checkIdle(start + 2 * ShellComponent.RECHECK_MS + 2);expect(refreshPresentation).toHaveBeenCalledTimes(2);
    visibility.mockRestore();shell.destroy();
  });

  it('says so and stays in the workspace when sign-out is not confirmed', async () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    signOut.mockResolvedValue('uncertain');
    const router = TestBed.inject(Router);vi.spyOn(router, 'navigateByUrl').mockResolvedValue(true);
    const shell = TestBed.createComponent(ShellComponent);shell.detectChanges();
    shell.componentInstance.logout();
    await signOut.mock.results.at(-1)!.value;await new Promise(resolve => setTimeout(resolve));
    shell.detectChanges();
    expect(TestBed.inject(AuthService).signedIn()).toBe(true);
    expect((shell.nativeElement as HTMLElement).querySelector('#sign-out-uncertain')?.textContent).toContain(BROWSER_SIGN_OUT_UNCERTAIN);
    expect(router.navigateByUrl).not.toHaveBeenCalledWith('/');
    const account = TestBed.createComponent(AccountPageComponent);account.detectChanges();
    account.componentInstance.logout();
    await signOut.mock.results.at(-1)!.value;await new Promise(resolve => setTimeout(resolve));
    expect(account.componentInstance.error()).toBe(BROWSER_SIGN_OUT_UNCERTAIN);
  });

  it('first-owner setup explains a refused browser cookie instead of reporting Manager unreachable', () => {
    const fixture = TestBed.createComponent(SetupComponent);
    TestBed.inject(HttpTestingController).expectOne('/api/v1/auth/bootstrap')
      .flush({ error: 'ambiguous_credentials' }, { status: 400, statusText: 'Bad Request' });
    fixture.detectChanges();
    expect(fixture.componentInstance.state()).toBe('browser-cookie');
    expect((fixture.nativeElement as HTMLElement).querySelector('#setup-browser-cookie')?.textContent).toContain('Clear it');
  });

  it('first-owner setup clears the refused cookies on request and checks again', async () => {
    const sessions = TestBed.inject(BrowserSessionService) as unknown as { clearCookies: Mock };
    sessions.clearCookies = vi.fn().mockResolvedValue(204);
    const fixture = TestBed.createComponent(SetupComponent);
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/auth/bootstrap').flush({ error: 'ambiguous_credentials' }, { status: 400, statusText: 'Bad Request' });
    fixture.detectChanges();
    (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('#setup-clear-cookies')!.click();
    await sessions.clearCookies.mock.results.at(-1)!.value;await Promise.resolve();
    http.expectOne('/api/v1/auth/bootstrap').flush({ open: true });
    expect(fixture.componentInstance.state()).toBe('open');
    // A signed-in browser is told to sign out instead; nothing is cleared.
    sessions.clearCookies.mockResolvedValue(409);
    fixture.componentInstance.state.set('browser-cookie');
    fixture.componentInstance.clearCookies();
    await sessions.clearCookies.mock.results.at(-1)!.value;await Promise.resolve();
    expect(fixture.componentInstance.error()).toContain('Sign out instead');
    http.expectNone('/api/v1/auth/bootstrap');
  });

  it('the generator loads the account policy with the CSRF header and links to the account settings', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const fixture = TestBed.createComponent(GeneratePasswordPageComponent);
    const policy = TestBed.inject(HttpTestingController).expectOne('/api/v1/tools/policy');
    expect(policy.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(policy.request.headers.has('Authorization')).toBe(false);
    policy.flush({ id: 'keynest.default.v1', name: 'Default', rules: {
      minLength: 15, maxLength: 128, requiredGroups: [], minCategories: 0, excludeAmbiguous: false, bannedSubstrings: [], bannedRegexes: [] } });
    fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    expect(host.querySelector('#browser-session-policy-notice')).toBeNull();
    expect(host.textContent).toContain('Using your account policy');
    expect(host.querySelector('a[href="/account"]')).not.toBeNull();
  });

  it('the overview offers adding a first item and reviewing the password rules', () => {
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const fixture = TestBed.createComponent(OverviewPageComponent);
    const overview = TestBed.inject(HttpTestingController).expectOne('/api/v1/vault/overview');
    expect(overview.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    overview.flush(emptyOverview());fixture.detectChanges();
    const labels = [...(fixture.nativeElement as HTMLElement).querySelectorAll('a')].map(link => link.textContent?.trim());
    expect(labels).toContain('Add Vault item');expect(labels).toContain('Add your first item');
    expect(labels).toContain('Review your password rules');
    fixture.destroy();
  });

  it('the home page offers account creation beside sign-in', () => {
    const fixture = TestBed.createComponent(HomePageComponent);fixture.detectChanges();
    const labels = [...(fixture.nativeElement as HTMLElement).querySelectorAll('a')].map(link => link.textContent?.trim());
    expect(labels).toContain('Start your vault');expect(labels).toContain('Sign in');
  });
});

/** #413 slice 6: editing and rotation routes open in browser-cookie builds and save with the CSRF header. */
describe('Browser-cookie Vault editing', () => {
  const item = { id: 'item-1', policyId: 'keynest.default.v1', label: 'Example login', username: 'demo', notifyBeforeDays: 14 };

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter(routes), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: BrowserSessionService, useValue: { enabled: true, supported: () => true, discover: () => Promise.resolve(false) } }] });
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).match('/api/v1/account/second-factor');TestBed.inject(HttpTestingController).match('/api/v1/vault/site-rules');TestBed.inject(HttpTestingController).match('/api/v1/account/agents');TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  it('edits an item with the CSRF header and never a bearer', async () => {
    const harness = await RouterTestingHarness.create('/vault/edit/item-1');
    const http = TestBed.inject(HttpTestingController);
    const load = http.expectOne('/api/v1/vault/items/item-1');
    expect(load.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    load.flush(item);harness.detectChanges();await harness.fixture.whenStable();
    const content = harness.routeNativeElement!;
    expect(content.querySelector('h1')?.textContent).toContain('Edit vault item');
    const label = content.querySelector<HTMLInputElement>('input[name=label]')!;
    label.value = 'Renamed in the browser';label.dispatchEvent(new Event('input'));
    vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    content.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const save = http.expectOne(request => request.method === 'PUT' && request.url === '/api/v1/vault/items/item-1');
    expect(save.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(save.request.headers.has('Authorization')).toBe(false);
    expect(save.request.body.label).toBe('Renamed in the browser');
    save.flush({});
  });

  it('opens rotation rather than returning to the Vault', async () => {
    const harness = await RouterTestingHarness.create('/vault/rotate/item-1');
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/vault/items/item-1').flush(item);harness.detectChanges();
    expect(TestBed.inject(Router).url).toBe('/vault/rotate/item-1');
    for (const pending of http.match(() => true)) pending.flush({ id: 'keynest.default.v1', name: 'Default', rules: {
      minLength: 15, maxLength: 128, requiredGroups: [], minCategories: 0, excludeAmbiguous: false, bannedSubstrings: [], bannedRegexes: [] } });
  });
});
