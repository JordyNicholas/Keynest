import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { MatDialog } from '@angular/material/dialog';
import { ChangePasswordDialogComponent } from './change-password-dialog.component';
import { SignOutDevicesDialogComponent } from './sign-out-devices-dialog.component';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { AccountPageComponent } from './account.component';

describe('AccountPageComponent', () => {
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
    TestBed.inject(AuthService).clearSession();
  });

  afterEach(() => {
    TestBed.inject(HttpTestingController).match('/api/v1/account/second-factor');TestBed.inject(HttpTestingController).match('/api/v1/account/agents');TestBed.inject(HttpTestingController).verify();
    TestBed.inject(AuthService).clearSession();
  });

  it('informs an unverified existing owner without blocking account actions', () => {
    TestBed.inject(AuthService).setSession('test-session', 'test@example.com');
    const fixture = TestBed.createComponent(AccountPageComponent);
    TestBed.inject(HttpTestingController).expectOne('/api/v1/auth/me')
      .flush({ email: 'test@example.com', emailVerified: false });
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('#email-verification-pending')?.textContent).toContain('continue using');
    expect(fixture.nativeElement.querySelector('#open-change-password').disabled).toBe(false);
    expect(TestBed.inject(AuthService).signedIn()).toBe(true);
    TestBed.inject(AuthService).setSession('different-session', 'other@example.test');fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('#email-verification-pending')).toBeNull();
  });


  it('opens the shared confirmation dialog without sending revocation itself', () => {
    TestBed.inject(AuthService).setSession('test-session', 'test@example.com');
    const fixture = TestBed.createComponent(AccountPageComponent);const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/auth/me').flush({ email: 'test@example.com' });fixture.detectChanges();
    const open = vi.spyOn(fixture.debugElement.injector.get(MatDialog), 'open').mockImplementation(() => undefined as never);fixture.componentInstance.signOutDevices();
    expect(open).toHaveBeenCalledWith(SignOutDevicesDialogComponent, expect.objectContaining({
      id: 'sign-out-devices', ariaLabelledBy: 'sign-out-devices-title', restoreFocus: true,
    }));http.expectNone('/api/v1/auth/logout-all');
  });

  it('opens password change through the shared dialog without submitting proof', () => {
    TestBed.inject(AuthService).setSession('test-session', 'test@example.com');
    const fixture = TestBed.createComponent(AccountPageComponent);const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/auth/me').flush({ email: 'test@example.com' });fixture.detectChanges();
    const open = vi.spyOn(fixture.debugElement.injector.get(MatDialog), 'open').mockImplementation(() => undefined as never);fixture.componentInstance.changePassword();
    expect(open).toHaveBeenCalledWith(ChangePasswordDialogComponent, expect.objectContaining({
      id: 'change-password', ariaLabelledBy: 'change-password-title', restoreFocus: true,
    }));http.expectNone('/api/v1/auth/password');
  });

  it('keeps AI setup behind sign-in', () => {
    const fixture = TestBed.createComponent(AccountPageComponent);
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('#ai-settings-heading')).toBeNull();
  });

  it('loads the saved keys only when their section opens (ADR-0041 §9)', () => {
    TestBed.inject(AuthService).setSession('test-session', 'test@example.com');
    const fixture = TestBed.createComponent(AccountPageComponent);
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/auth/me').flush({ email: 'test@example.com' });
    fixture.detectChanges();
    http.expectNone('/api/v1/account/ai-keys');
    const section = (fixture.nativeElement as HTMLElement).querySelector<HTMLDetailsElement>('#ai-settings details')!;
    expect(section.querySelector('summary')?.textContent).toBe('Saved keys');
    section.open = true;
    section.dispatchEvent(new Event('toggle'));
    fixture.detectChanges();
    http.expectOne('/api/v1/account/ai-keys').flush({ available: false, secondFactor: false, providers: [], keys: [] });
    fixture.detectChanges();
    expect(section.textContent).toContain('needs Keynest’s browser sessions');
  });

  it('reuses the one-request explanation flow and discards the setup on close', () => {
    TestBed.inject(AuthService).setSession('test-session', 'test@example.com');
    const fixture = TestBed.createComponent(AccountPageComponent);
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/auth/me').flush({ email: 'test@example.com' });
    fixture.detectChanges();
    const host: HTMLElement = fixture.nativeElement;
    const setup = Array.from(host.querySelectorAll<HTMLDetailsElement>('#ai-settings details'))
      .find((details) => details.querySelector('summary')?.textContent === 'AI setup')!;

    const toggle = (open: boolean) => {
      setup.open = open;
      setup.dispatchEvent(new Event('toggle'));
      fixture.detectChanges();
    };
    expect(host.querySelector('#ai-settings-heading')?.textContent).toContain('AI settings');
    expect(setup.querySelector('input')).toBeNull();
    toggle(true);
    http.expectNone(endpoint);
    // The setup reads which providers the server offers, once per session (ADR-0040 §3).
    http.expectOne('/api/v1/account/password-policy')
      .flush({ id: 'keynest.default.v1', aiProviders: [{ id: 'openai', name: 'OpenAI' }] });
    fixture.detectChanges();

    setup.querySelector('input')!.value = 'test-provider-key';
    toggle(false);
    toggle(true);
    const input = setup.querySelector('input')!;
    expect(input.value).toBe('');
    input.value = 'test-provider-key';
    setup.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = http.expectOne(endpoint);
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('test-provider-key');
    expect(request.request.body).toEqual({ providerId: 'openai', policyId: 'keynest.default.v1' });
    expect(input.value).toBe('');
    toggle(false);
    expect(request.cancelled).toBe(true);
  });
});
