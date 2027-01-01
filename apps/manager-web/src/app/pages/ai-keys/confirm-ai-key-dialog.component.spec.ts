import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys } from '../../auth/passkey';
import { API_BASE_URL } from '../../injectionTokens';
import { ConfirmAiKeyDialogComponent, ConfirmAiKeyPurpose, confirmFailure } from './confirm-ai-key-dialog.component';

const PASSWORD = 'Synthetic current credential';
const confirmation = { until: '2999-01-01T00:00:00Z', usesLeft: 50, saveUntil: null };

describe('Confirming a session for saved AI keys (ADR-0041 §5)', () => {
  let confirm: ReturnType<typeof vi.fn>;
  let check: ReturnType<typeof vi.fn>;
  let close: ReturnType<typeof vi.fn>;
  let prompt: { supported: () => boolean; get: ReturnType<typeof vi.fn> };
  function open(purpose: ConfirmAiKeyPurpose, passkeys = true) {
    sessionStorage.clear();
    confirm = vi.fn(() => Promise.resolve({ outcome: 'done', confirmation }));
    check = vi.fn(() => Promise.resolve({ outcome: 'ready', options: { challenge: 'c3ludGhldGlj' } }));
    close = vi.fn();
    prompt = { supported: () => passkeys, get: vi.fn(() => Promise.resolve({ outcome: 'done', credential: '{"id":"synthetic"}' })) };
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: MAT_DIALOG_DATA, useValue: purpose },
      { provide: BrowserSessionService, useValue: { confirmAiKeys: confirm, passkeyCheck: check, refreshPresentation: vi.fn() } },
      { provide: Passkeys, useValue: prompt },
      { provide: MatDialogRef, useValue: { beforeClosed: () => new Subject<void>(), close } }] });
    TestBed.inject(AuthService).setSession('synthetic-session', 'owner@example.invalid');
    const fixture = TestBed.createComponent(ConfirmAiKeyDialogComponent);fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    return { fixture, host, component: fixture.componentInstance, code: host.querySelector<HTMLInputElement>('#confirm-ai-key-code')!,
      password: host.querySelector<HTMLInputElement>('#confirm-ai-key-password') };
  }
  afterEach(() => TestBed.inject(AuthService).clearSession());

  it('asks only for a code before a key is used, and keeps it out of the browser’s files', async () => {
    const { component, code, password } = open('use');
    expect(password).toBeNull();
    expect(code.getAttribute('autocomplete')).toBe('one-time-code');
    expect(code.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files
    code.value = '12ab';await component.submit(new Event('submit'));
    expect(component.error()).toContain('six-digit');expect(confirm).not.toHaveBeenCalled();
    code.value = '123 456';await component.submit(new Event('submit'));
    expect(confirm).toHaveBeenCalledExactlyOnceWith({ code: '123456' });
    expect(code.value).toBe('');expect(close).toHaveBeenCalledWith(confirmation);
  });

  it('asks for the password too before a key is saved', async () => {
    const { component, code, password } = open('save');
    expect(password!.getAttribute('autocomplete')).toBe('current-password');
    code.value = '123456';await component.submit(new Event('submit'));
    expect(component.error()).toContain('password');expect(confirm).not.toHaveBeenCalled();
    password!.value = PASSWORD;await component.submit(new Event('submit'));
    expect(confirm).toHaveBeenCalledWith({ password: PASSWORD, code: '123456' });
    expect(password!.value).toBe('');
  });

  it('uses a passkey made for the step, and says when it was not used', async () => {
    const saving = open('save');
    await saving.component.submitPasskey();
    expect(saving.component.error()).toContain('password');expect(check).not.toHaveBeenCalled();
    saving.password!.value = PASSWORD;await saving.component.submitPasskey();
    expect(check).toHaveBeenCalledWith('ai-key-save');
    expect(confirm).toHaveBeenCalledWith({ password: PASSWORD, passkey: '{"id":"synthetic"}' });
    TestBed.inject(AuthService).clearSession();TestBed.resetTestingModule();

    const using = open('use');
    prompt.get.mockResolvedValueOnce({ outcome: 'cancelled' });
    await using.component.submitPasskey();
    expect(check).toHaveBeenCalledWith('ai-key-use');
    expect(using.component.error()).toContain('not used');expect(using.component.busy()).toBe(false);
    expect(confirm).not.toHaveBeenCalled();
    await using.component.submitPasskey();
    expect(confirm).toHaveBeenCalledWith({ passkey: '{"id":"synthetic"}' });
  });

  it('offers no passkey where the browser has none', () => {
    const { host } = open('use', false);
    expect(host.querySelector('#confirm-ai-key-passkey')).toBeNull();
    expect(host.textContent).not.toContain('passkey');
  });

  it('stays open on a refusal and closes when the session changes', async () => {
    const { fixture, component, code } = open('use');
    confirm.mockResolvedValueOnce({ outcome: 'refused', status: 403, error: 'AI_KEY_CODE_ALREADY_USED' });
    code.value = '123456';await component.submit(new Event('submit'));
    expect(component.error()).toContain('Wait for the next one');expect(close).not.toHaveBeenCalled();
    TestBed.inject(AuthService).clearSession();fixture.detectChanges();
    expect(close).toHaveBeenCalledWith(false);
  });

  it('has words for every refusal', () => {
    for (const [status, code, words] of [
      [403, 'AI_KEY_PASSWORD_INCORRECT', 'password'], [403, 'AI_KEY_CODE_INCORRECT', 'not right'],
      [403, 'AI_KEY_PASSKEY_INCORRECT', 'not accepted'], [403, 'AI_KEY_PASSKEY_REQUIRED', 'use a passkey'],
      [403, 'AI_KEY_CONFIRMATION_CLOSED', 'sign in again'], [409, 'AI_KEY_SECOND_FACTOR_OFF', 'two-step'],
      [409, 'AI_SAVED_KEY_MISSING', 'no saved key'], [503, 'AI_SAVED_KEYS_DISABLED', 'turned off'],
      [503, 'AI_KEY_PASSWORD_BUSY', 'busy'], [401, 'AI_KEY_SESSION_ENDED', 'Sign in again'], [429, undefined, 'Wait a minute'],
      [403, 'browser_csrf_invalid', 'out of date'], [503, 'AI_KEY_FAILED', 'Try again'],
    ] as [number, string | undefined, string][]) expect(confirmFailure(status, code)).toContain(words);
  });
});
