import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserOwnerOperation, BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys } from '../../auth/passkey';
import { API_BASE_URL } from '../../injectionTokens';
import { UnlockRevealsDialogComponent } from './unlock-reveals-dialog.component';

describe('Confirming the password to reveal more (ADR-0033)', () => {
  let closing: Subject<void>;
  let unlock: ReturnType<typeof vi.fn>;
  let close: ReturnType<typeof vi.fn>;
  let check: ReturnType<typeof vi.fn>;
  let prompt: { supported: () => boolean; get: ReturnType<typeof vi.fn>; create: ReturnType<typeof vi.fn> };
  beforeEach(() => {
    sessionStorage.clear();closing = new Subject<void>();close = vi.fn();
    unlock = vi.fn((): Promise<BrowserOwnerOperation> => Promise.resolve({ outcome: 'done' }));
    check = vi.fn(() => Promise.resolve({ outcome: 'ready', options: { challenge: 'c3ludGhldGlj' } }));
    prompt = { supported: () => true, get: vi.fn(() => Promise.resolve({ outcome: 'done', credential: '{"id":"synthetic"}' })), create: vi.fn() };
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' },
      { provide: BrowserSessionService, useValue: { unlockReveals: unlock, passkeyCheck: check } },
      { provide: Passkeys, useValue: prompt },
      { provide: MatDialogRef, useValue: { beforeClosed: () => closing, close } },
    ] });
    TestBed.inject(AuthService).setSession('synthetic-session', 'owner@example.invalid');
  });
  afterEach(() => TestBed.inject(AuthService).clearSession());
  function open(status: object | null = { enabled: true, passkeysAvailable: true, passkeys: 1 }) {
    const fixture = TestBed.createComponent(UnlockRevealsDialogComponent);fixture.detectChanges();
    if (prompt.supported() && status) { TestBed.inject(HttpTestingController).expectOne('/api/v1/account/second-factor').flush(status);fixture.detectChanges(); }
    const [password, code] = Array.from(fixture.nativeElement.querySelectorAll('input')) as HTMLInputElement[];
    return { fixture, password, code, component: fixture.componentInstance };
  }

  it('sends the password, and the code only when one is typed, clears both and closes on success', async () => {
    const { password, code, component } = open();
    expect(password.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write a revealed password to their session files
    password.value = 'Synthetic current credential';await component.submit(new Event('submit'));
    expect(unlock).toHaveBeenCalledWith('Synthetic current credential', {});
    expect(close).toHaveBeenCalledWith(true);
    password.value = 'Synthetic current credential';code.value = '123 456';await component.submit(new Event('submit'));
    expect(unlock).toHaveBeenLastCalledWith('Synthetic current credential', { code: '123456' });
    expect(password.value).toBe('');expect(code.value).toBe('');
  });

  it('sends a recovery code instead of the app code when chosen', async () => {
    const { fixture, component } = open();
    component.recovery.set(true);fixture.detectChanges();
    const [password, code] = Array.from(fixture.nativeElement.querySelectorAll('input')) as HTMLInputElement[];
    expect(code.getAttribute('autocomplete')).toBe('one-time-code'); // or Edge keeps the code in its form data
    password.value = 'Synthetic current credential';code.value = ' ABCD-EFGH ';await component.submit(new Event('submit'));
    expect(unlock).toHaveBeenCalledWith('Synthetic current credential', { recoveryCode: 'ABCD-EFGH' });
  });

  it('asks for the password and a six-digit code before sending anything', async () => {
    const { password, code, component } = open();
    await component.submit(new Event('submit'));expect(component.error()).toContain('password');
    password.value = 'Synthetic current credential';code.value = '12ab';await component.submit(new Event('submit'));
    expect(component.error()).toContain('six digits');expect(unlock).not.toHaveBeenCalled();
  });

  for (const [refusal, message] of [
    [{ outcome: 'refused', status: 403, error: 'browser_password_incorrect' }, 'could not be verified'],
    [{ outcome: 'refused', status: 403, error: 'browser_code_incorrect' }, 'authenticator app'],
    [{ outcome: 'refused', status: 403, error: 'browser_codes_closed' }, 'Use a passkey or a recovery code, or sign out'],
    [{ outcome: 'refused', status: 401 }, 'Sign in again'],
    [{ outcome: 'uncertain' }, 'did not answer'],
  ] as [BrowserOwnerOperation, string][]) {
    it(`keeps the dialog open after ${JSON.stringify(refusal)}`, async () => {
      unlock.mockResolvedValueOnce(refusal);
      const { password, component } = open();
      password.value = 'Synthetic current credential';await component.submit(new Event('submit'));
      expect(component.error()).toContain(message);expect(component.busy()).toBe(false);expect(close).not.toHaveBeenCalled();
    });
  }

  it('offers a passkey only to an account that has one, or when Keynest did not say', () => {
    const button = (fixture: { nativeElement: HTMLElement }) => fixture.nativeElement.querySelector('#unlock-reveals-passkey');
    expect(button(open().fixture)).not.toBeNull();
    expect(button(open({ enabled: true, passkeysAvailable: true, passkeys: 0 }).fixture)).toBeNull();
    expect(button(open({ enabled: false, passkeysAvailable: false, passkeys: 0 }).fixture)).toBeNull();
    const { fixture } = open(null);
    expect(button(fixture)).toBeNull();
    TestBed.inject(HttpTestingController).expectOne('/api/v1/account/second-factor').flush(null, { status: 503, statusText: 'Unavailable' });
    fixture.detectChanges();expect(button(fixture)).not.toBeNull();
  });

  it('offers the passkey once Keynest says the account needs one', async () => {
    unlock.mockResolvedValueOnce({ outcome: 'refused', status: 403, error: 'browser_passkey_required' });
    const { fixture, password, component } = open({ enabled: true, passkeysAvailable: true, passkeys: 0 });
    expect(fixture.nativeElement.querySelector('#unlock-reveals-passkey')).toBeNull();
    password.value = 'Synthetic current credential';await component.submit(new Event('submit'));fixture.detectChanges();
    expect(component.error()).toContain('Choose Continue with a passkey');
    expect(fixture.nativeElement.querySelector('#unlock-reveals-passkey')).not.toBeNull();
  });

  it('continues with a passkey from the unlock check and sends no code (ADR-0034)', async () => {
    const { fixture, password, component } = open();
    const button = fixture.nativeElement.querySelector('#unlock-reveals-passkey') as HTMLButtonElement;
    expect(button.textContent).toContain('Continue with a passkey');
    await component.submitPasskey();expect(component.error()).toContain('password');expect(check).not.toHaveBeenCalled();
    password.value = 'Synthetic current credential';await component.submitPasskey();
    expect(check).toHaveBeenCalledWith('unlock');expect(prompt.get).toHaveBeenCalledWith({ challenge: 'c3ludGhldGlj' }, expect.anything());
    expect(unlock).toHaveBeenCalledWith('Synthetic current credential', { passkey: '{"id":"synthetic"}' });
    expect(password.value).toBe('');expect(close).toHaveBeenCalledWith(true);
  });

  it('keeps the dialog open when the passkey prompt is closed or the passkey is refused', async () => {
    prompt.get.mockResolvedValueOnce({ outcome: 'cancelled' });
    const { password, component } = open();
    password.value = 'Synthetic current credential';await component.submitPasskey();
    expect(component.error()).toContain('not used');expect(unlock).not.toHaveBeenCalled();expect(component.busy()).toBe(false);
    unlock.mockResolvedValueOnce({ outcome: 'refused', status: 403, error: 'browser_passkey_incorrect' });
    password.value = 'Synthetic current credential';await component.submitPasskey();
    expect(component.error()).toContain('passkey was not accepted');expect(close).not.toHaveBeenCalled();
  });
});
