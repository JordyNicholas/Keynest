import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { MatDialog } from '@angular/material/dialog';
import { AuthDialogComponent } from './auth/auth-dialog.component';
import { firstValueFrom } from 'rxjs';
import { routes } from './app.routes';
import { AuthService } from './auth/auth.service';
import { API_BASE_URL } from './injectionTokens';
import { emptyOverview, sampleOverview } from './pages/overview/overview-test-data';

const emptyVaultPage = { asOf: '2026-11-21T12:00:00Z', items: [], totalMatches: 0, page: 0, size: 10, totalPages: 0,
  counts: { total: 0, expired: 0, soon: 0, upcoming: 0, later: 0, unset: 0 } };

describe('Manager entry routes', () => {
  beforeEach(() => {
    sessionStorage.removeItem('keynest.token');
    TestBed.configureTestingModule({
      providers: [
        provideRouter(routes),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: API_BASE_URL, useValue: '/api/v1' },
      ],
    });
  });

  afterEach(() => {
    TestBed.inject(HttpTestingController).match('/api/v1/account/second-factor');TestBed.inject(HttpTestingController).match('/api/v1/vault/site-rules');
    TestBed.inject(HttpTestingController).match('/api/v1/account/agents');TestBed.inject(HttpTestingController).verify();
    TestBed.inject(AuthService).clearSession();
  });

  it('opens public product information without making any API request', async () => {
    const harness = await RouterTestingHarness.create('/');
    expect(TestBed.inject(Router).url).toBe('/');
    expect(harness.routeNativeElement?.querySelector('h1')?.textContent).toContain('Your passwords.');
    expect(harness.routeNativeElement?.textContent).toContain('Design preview with synthetic data');
    expect(harness.routeNativeElement?.querySelector('form')).toBeNull();
    TestBed.inject(HttpTestingController).expectNone(() => true);
  });

  it('links to the local homepage generator without fetching rules or account data', async () => {
    const harness = await RouterTestingHarness.create('/');
    const generator = harness.routeNativeElement!.querySelector<HTMLAnchorElement>('a[href="/#generator"]')!;
    expect(generator.textContent).toContain('Try the generator');
    await harness.navigateByUrl(generator.getAttribute('href')!);
    expect(TestBed.inject(Router).url).toBe('/#generator');
    expect(harness.routeNativeElement!.querySelector('kn-public-generator')).not.toBeNull();
    TestBed.inject(HttpTestingController).expectNone(() => true);
  });

  for (const path of ['/overview', '/breach', '/vault', '/vault/new', '/vault/edit/sample', '/vault/rotate/sample',
    '/account', '/account?returnTo=%2Fvault', '/account?ai=policy-explanation#ai-settings',
    '/tools', '/tools?tool=check#check', '/tools/generate', '/tools/check', '/status', '/policy-explanation', '/unknown']) {
    it(`returns anonymous ${path} visits to the landing page without workspace content or requests`, async () => {
      const harness = await RouterTestingHarness.create(path);
      expect(TestBed.inject(Router).url).toBe('/');
      expect(harness.routeNativeElement!.querySelector('kn-shell, kn-account-page, kn-tools-page, kn-vault-page')).toBeNull();
      expect(TestBed.inject(MatDialog).openDialogs.length).toBe(0);
      TestBed.inject(HttpTestingController).expectNone(() => true);
    });
  }

  it('keeps public section destinations and account entry reachable without account data', async () => {
    const harness = await RouterTestingHarness.create('/#security');
    const host = harness.routeNativeElement!;
    for (const section of ['how', 'security', 'documentation']) {
      const link = host.querySelector<HTMLAnchorElement>(`nav a[href="/#${section}"]`)!;
      expect(link).not.toBeNull();
      expect(host.querySelector('#' + section)).not.toBeNull();
      await harness.navigateByUrl(link.getAttribute('href')!);
      expect(TestBed.inject(Router).url).toBe('/#' + section);
    }
    const entry = host.querySelector<HTMLAnchorElement>('a[href="/?auth=signin"]')!;
    expect(entry.textContent?.trim()).toBe('Sign in');
    expect(host.querySelector('a[href="/?auth=signup"]')?.textContent).toContain('Start your vault');
    const launch = vi.spyOn(TestBed.inject(MatDialog), 'open');
    await harness.navigateByUrl(entry.getAttribute('href')!);
    await harness.fixture.whenStable();
    expect(launch).toHaveBeenCalledTimes(1);
    const config = launch.mock.lastCall![1] as { autoFocus: string; ariaLabelledBy: string; restoreFocus: boolean };
    expect(config.autoFocus).toBe('first-heading');expect(config.ariaLabelledBy).toBe('auth-dialog-title');expect(config.restoreFocus).toBe(true);
    const dialog = TestBed.inject(MatDialog).openDialogs[0];
    expect(dialog.componentInstance.mode()).toBe('signin');
    const closed = firstValueFrom(dialog.afterClosed());dialog.close();await closed;await harness.fixture.whenStable();
    expect(TestBed.inject(Router).url).toBe('/');
    TestBed.inject(HttpTestingController).expectNone(() => true);
  });

  it('opens email-only signup and cancels a later sign-in before the closing animation', async () => {
    const harness = await RouterTestingHarness.create('/?auth=signup');
    await harness.fixture.whenStable();
    const dialog = TestBed.inject(MatDialog).openDialogs[0];
    const component = dialog.componentInstance as AuthDialogComponent;
    expect(component.mode()).toBe('signup');
    const form = component.form()!;
    form.email.set('sample@example.test');form.password.set('Sample master password');form.submit();
    TestBed.inject(HttpTestingController).expectNone('/api/v1/auth/register');
    TestBed.inject(HttpTestingController).expectOne('/api/v1/auth/registrations/request').flush({ message: 'accepted' });
    form.switchMode();harness.detectChanges();await harness.fixture.whenStable();
    form.email.set('sample@example.test');form.password.set('Existing account password');form.submit();
    const request = TestBed.inject(HttpTestingController).expectOne('/api/v1/auth/login');
    const closed = firstValueFrom(dialog.afterClosed());
    dialog.close();expect(request.cancelled).toBe(true);expect(form.password()).toBe('');
    await closed;await harness.fixture.whenStable();expect(TestBed.inject(AuthService).signedIn()).toBe(false);
    expect(TestBed.inject(Router).url).toBe('/');
  });

  it('takes an existing signed-in owner to an empty real overview', async () => {
    const harness = await RouterTestingHarness.create('/?auth=signin');await harness.fixture.whenStable();
    const dialog = TestBed.inject(MatDialog).openDialogs[0];
    const form = (dialog.componentInstance as AuthDialogComponent).form()!;
    form.email.set('new-account@example.test');form.password.set('Sample master password');form.submit();
    const http = TestBed.inject(HttpTestingController);const closed = firstValueFrom(dialog.afterClosed());
    http.expectOne('/api/v1/auth/login').flush({ token: 'new-session', email: 'new-account@example.test' });
    await closed;await harness.fixture.whenStable();harness.detectChanges();await harness.fixture.whenStable();
    expect(TestBed.inject(Router).url).toBe('/overview');
    http.expectOne('/api/v1/vault/overview').flush(emptyOverview());harness.detectChanges();
    expect(harness.routeNativeElement?.textContent).toContain('first password');http.expectNone('/api/v1/vault/items');
  });

  it('switches dialog modes without retaining the password and signs in without putting credentials in navigation', async () => {
    const harness = await RouterTestingHarness.create('/?auth=signup&returnTo=%2Fvault');
    await harness.fixture.whenStable();
    const dialog = TestBed.inject(MatDialog).openDialogs[0];
    const component = dialog.componentInstance as AuthDialogComponent;
    const form = component.form()!;
    form.password.set('temporary password');form.switchMode();harness.detectChanges();await harness.fixture.whenStable();
    expect(form.password()).toBe('');expect(component.mode()).toBe('signin');
    expect(TestBed.inject(Router).url).toBe('/?auth=signin&returnTo=%2Fvault');
    form.email.set('sample@example.test');form.password.set('Legacy password');form.submit();
    const http = TestBed.inject(HttpTestingController);
    const closed = firstValueFrom(dialog.afterClosed());
    http.expectOne('/api/v1/auth/login').flush({ token: 'test-session', email: 'sample@example.test' });
    await closed;await harness.fixture.whenStable();harness.detectChanges();await harness.fixture.whenStable();
    expect(TestBed.inject(Router).url).toBe('/vault');
    expect(TestBed.inject(MatDialog).openDialogs.length).toBe(0);
    expect(JSON.stringify(history.state)).not.toContain('test-session');expect(JSON.stringify(history.state)).not.toContain('Legacy password');
    http.expectOne('/api/v1/vault/items/search').flush(emptyVaultPage);
  });

  it('opens signed-in tools and resumes the explanation through Account settings', async () => {
    TestBed.inject(AuthService).setSession('test-session', 'demo@example.test');
    const harness = await RouterTestingHarness.create('/tools?tool=check#why-these-rules');
    const http = TestBed.inject(HttpTestingController);
    const router = TestBed.inject(Router);
    expect(router.url).toBe('/tools?tool=check#why-these-rules');
    const policy = { id: 'keynest.default.v1', rules: { minLength: 16, maxLength: 128, bannedSubstrings: [] } };
    http.expectOne('/api/v1/tools/policy').flush(policy);
    harness.detectChanges();

    const setup = harness.routeNativeElement!.querySelector<HTMLAnchorElement>('a[href^="/account?ai="]')!;
    await harness.navigateByUrl(setup.getAttribute('href')!);
    expect(router.url).toBe('/account?ai=policy-explanation#ai-settings');
    http.expectOne('/api/v1/auth/me').flush({ email: 'demo@example.test' });
    harness.detectChanges();
    expect(harness.routeNativeElement!.querySelector<HTMLDetailsElement>('#ai-settings details:has(kn-policy-explanation)')?.open).toBe(true);
    http.expectNone('/api/v1/ai/policy/explain');
    // The setup reads which AI providers the server offers (ADR-0040 §3).
    http.expectOne('/api/v1/account/password-policy')
      .flush({ id: 'keynest.default.v1', aiProviders: [{ id: 'openai', name: 'OpenAI' }] });
    harness.detectChanges();

    const input = harness.routeNativeElement!.querySelector<HTMLInputElement>('#provider-key')!;
    input.value = 'test-provider-key';
    input.form!.dispatchEvent(new Event('submit', { cancelable: true }));
    expect(input.value).toBe('');
    http.expectOne('/api/v1/ai/policy/explain').flush({ explanation: '<strong>Policy example</strong>' });
    await harness.fixture.whenStable();harness.detectChanges();
    expect(router.url).toBe('/tools?tool=check#why-these-rules');
    http.expectOne('/api/v1/tools/policy').flush(policy);
    harness.detectChanges();
    const inline = harness.routeNativeElement!.querySelector('[aria-labelledby=why-these-rules]')!;
    expect(inline.textContent).toContain('<strong>Policy example</strong>');
    expect(inline.querySelector('strong')).toBeNull();
    expect(JSON.stringify(history.state)).not.toContain('Policy example');
    expect(JSON.stringify(history.state)).not.toContain('test-provider-key');
  });

  it('opens the authenticated overview with active workspace navigation when a session is already present', async () => {
    TestBed.inject(AuthService).setSession('test-session', 'demo@example.test');
    const harness = await RouterTestingHarness.create('/');
    expect(TestBed.inject(Router).url).toBe('/overview');
    const request = TestBed.inject(HttpTestingController).expectOne('/api/v1/vault/overview');
    expect(request.request.headers.get('Authorization')).toBe('Bearer test-session');request.flush(emptyOverview());harness.detectChanges();
    expect(harness.routeNativeElement?.querySelector('nav[aria-label=Primary] a.active')?.textContent).toBe('Overview');
    expect(harness.routeNativeElement?.querySelector('main')?.classList.contains('wide')).toBe(true);
    TestBed.inject(HttpTestingController).expectNone('/api/v1/vault/items');
  });

  it('removes the workspace immediately when its session is cleared', async () => {
    const auth = TestBed.inject(AuthService);auth.setSession('test-session', 'sample@example.test');
    const harness = await RouterTestingHarness.create('/tools');
    expect(harness.routeNativeElement!.querySelector('nav[aria-label=Primary]')).not.toBeNull();
    auth.clearSession();harness.detectChanges();await harness.fixture.whenStable();harness.detectChanges();
    expect(TestBed.inject(Router).url).toBe('/');
    expect(harness.routeNativeElement!.querySelector('kn-tools-page')).toBeNull();
    TestBed.inject(HttpTestingController).expectNone(() => true);
  });

  it('navigates from a real overview card to an expanded bounded Vault result', async () => {
    TestBed.inject(AuthService).setSession('test-session', 'sample@example.test');
    const harness = await RouterTestingHarness.create('/overview');
    const http = TestBed.inject(HttpTestingController);const data = sampleOverview();http.expectOne('/api/v1/vault/overview').flush(data);harness.detectChanges();
    const next = harness.routeNativeElement!.querySelector<HTMLAnchorElement>('.metric:last-child')!;
    await harness.navigateByUrl(next.getAttribute('href')!);
    const request = http.expectOne('/api/v1/vault/items/search');expect(request.request.body.itemId).toBe(data.nextExpiry!.id);
    request.flush({ ...emptyVaultPage, items: [{ ...data.nextExpiry, policyId: 'keynest.default.v1' }], totalMatches: 1, totalPages: 1, counts: data.counts });harness.detectChanges();
    expect(harness.routeNativeElement?.querySelector('mat-expansion-panel-header')?.getAttribute('aria-expanded')).toBe('true');
    http.expectNone('/api/v1/vault/items');http.expectNone(request => request.url.endsWith('/reveal'));
  });

  it('updates workspace width through router completion when switching between views and forms', async () => {
    TestBed.inject(AuthService).setSession('test-session', 'sample@example.test');
    const harness = await RouterTestingHarness.create('/overview');const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/vault/overview').flush(emptyOverview());harness.detectChanges();
    expect(harness.routeNativeElement?.querySelector('main')?.classList.contains('wide')).toBe(true);
    await harness.navigateByUrl('/account');http.expectOne('/api/v1/auth/me').flush({ email: 'sample@example.test' });harness.detectChanges();
    expect(harness.routeNativeElement?.querySelector('main')?.classList.contains('wide')).toBe(false);
    await harness.navigateByUrl('/vault');http.expectOne('/api/v1/vault/items/search').flush(emptyVaultPage);harness.detectChanges();
    expect(harness.routeNativeElement?.querySelector('main')?.classList.contains('wide')).toBe(true);
  });

  it('opens an authorized selected item in the requested expiry scope without fetching the whole Vault', async () => {
    TestBed.inject(AuthService).setSession('test-session', 'sample@example.test');
    const id = '00000000-0000-0000-0000-000000000001';
    const harness = await RouterTestingHarness.create('/vault?expiry=upcoming&item=' + id);
    const http = TestBed.inject(HttpTestingController);
    const request = http.expectOne('/api/v1/vault/items/search');
    expect(request.request.body.expiry).toBe('upcoming');expect(request.request.body.itemId).toBe(id);
    request.flush({ ...emptyVaultPage, items: [{ id, label: 'Selected item', policyId: 'keynest.default.v1', expiresAt: '2026-12-11T12:00:00Z' }], totalMatches: 1, totalPages: 1, counts: { total: 1, expired: 0, soon: 0, upcoming: 1, later: 0, unset: 0 } });
    harness.detectChanges();
    expect(harness.routeNativeElement?.querySelector('mat-expansion-panel-header')?.getAttribute('aria-expanded')).toBe('true');
    expect(harness.routeNativeElement?.textContent).toContain('Showing a selected item');
    http.expectNone('/api/v1/vault/items');http.expectNone(request => request.url.endsWith('/reveal'));
  });

  it('signs out from the shared workspace control and returns to the public homepage', async () => {
    TestBed.inject(AuthService).setSession('test-session', 'sample@example.test');
    const harness = await RouterTestingHarness.create('/overview');const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/vault/overview').flush(sampleOverview());harness.detectChanges();
    harness.routeNativeElement!.querySelector<HTMLButtonElement>('.session-controls button')!.click();
    const request = http.expectOne('/api/v1/auth/logout');expect(request.request.headers.get('Authorization')).toBe('Bearer test-session');request.flush({});
    await harness.fixture.whenStable();harness.detectChanges();
    expect(TestBed.inject(Router).url).toBe('/');expect(TestBed.inject(AuthService).signedIn()).toBe(false);
    expect(harness.routeNativeElement?.querySelector('h1')?.textContent).toContain('Your passwords.');
  });
});
