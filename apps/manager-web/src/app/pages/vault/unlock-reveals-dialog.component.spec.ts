import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserOwnerOperation, BrowserSessionService } from '../../auth/browser-session.service';
import { API_BASE_URL } from '../../injectionTokens';
import { UnlockRevealsDialogComponent } from './unlock-reveals-dialog.component';

describe('Confirming the password to reveal more (ADR-0033)', () => {
  let closing: Subject<void>;
  let unlock: ReturnType<typeof vi.fn>;
  let close: ReturnType<typeof vi.fn>;
  beforeEach(() => {
    sessionStorage.clear();closing = new Subject<void>();close = vi.fn();
    unlock = vi.fn((): Promise<BrowserOwnerOperation> => Promise.resolve({ outcome: 'done' }));
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' },
      { provide: BrowserSessionService, useValue: { unlockReveals: unlock } },
      { provide: MatDialogRef, useValue: { beforeClosed: () => closing, close } },
    ] });
    TestBed.inject(AuthService).setSession('synthetic-session', 'owner@example.invalid');
  });
  afterEach(() => TestBed.inject(AuthService).clearSession());
  function open() {
    const fixture = TestBed.createComponent(UnlockRevealsDialogComponent);fixture.detectChanges();
    const [password, code] = Array.from(fixture.nativeElement.querySelectorAll('input')) as HTMLInputElement[];
    return { fixture, password, code, component: fixture.componentInstance };
  }

  it('sends the password, and the code only when one is typed, clears both and closes on success', async () => {
    const { password, code, component } = open();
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
});
