import { Component, DestroyRef, ElementRef, HostListener, Injector, afterNextRender, effect, inject, signal, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { AuthService } from '../../auth/auth.service';
import { AiKeyConfirmation, BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys, checkRefusal } from '../../auth/passkey';
import { InlineErrorComponent } from '../inline-error.component';

/** What the owner is about to do with a saved AI key: save one, which also takes the password, or use it. */
export type ConfirmAiKeyPurpose = 'save' | 'use';

/**
 * ADR-0041 §5: confirms this session for saved AI keys with a code from the authenticator app or a passkey, and with
 * the account password before saving. Recovery codes aren't taken. Closes with the confirmation, or with nothing when
 * the owner cancels.
 */
@Component({
  selector: 'kn-confirm-ai-key-dialog',
  imports: [MatButtonModule, MatDialogModule, InlineErrorComponent],
  template: `<h2 mat-dialog-title id="confirm-ai-key-title">Confirm it's you</h2><mat-dialog-content>
    @if (saving) {
      <p>Before Keynest saves a key, enter your Keynest password and a code from your authenticator app{{ passkeys ? ', or your password and a passkey' : '' }}.</p>
    } @else {
      <p>Before Keynest uses your saved key, enter a code from your authenticator app{{ passkeys ? ' or use a passkey' : '' }}. It asks once per sign-in, and again after 12 hours or 50 requests.</p>
    }
    <kn-inline-error [(message)]="error" />
    <form id="confirm-ai-key-form" autocomplete="off" (submit)="submit($event)" [attr.aria-busy]="busy()">
      @if (saving) {
        <label for="confirm-ai-key-password">Current Keynest password</label>
        <input #password id="confirm-ai-key-password" type="password" autocomplete="current-password" required maxlength="32768" [disabled]="busy()" />
      }
      <label for="confirm-ai-key-code">Code from your authenticator app</label>
      <input #code id="confirm-ai-key-code" inputmode="numeric" autocomplete="one-time-code" maxlength="8" [disabled]="busy()" />
      @if (passkeys) {
        <button mat-stroked-button type="button" id="confirm-ai-key-passkey" [disabled]="busy()" (click)="submitPasskey()">Use a passkey instead</button>
      }
      @if (busy()) { <p role="status">Checking…</p> }
    </form></mat-dialog-content><mat-dialog-actions align="end">
      <button mat-stroked-button type="button" mat-dialog-close>Cancel</button>
      <button mat-flat-button type="submit" form="confirm-ai-key-form" [disabled]="busy()">{{ busy() ? 'Checking…' : 'Continue' }}</button>
    </mat-dialog-actions>`,
  styleUrls: ['../page-shared.css', '../account/sign-out-devices-dialog.component.css'],
})
export class ConfirmAiKeyDialogComponent {
  readonly dialog = inject<MatDialogRef<ConfirmAiKeyDialogComponent, AiKeyConfirmation | false>>(MatDialogRef);
  readonly saving = inject<ConfirmAiKeyPurpose>(MAT_DIALOG_DATA) === 'save';
  private readonly auth = inject(AuthService);
  private readonly injector = inject(Injector);
  private readonly browser = inject(BrowserSessionService);
  private readonly passkeyPrompt = inject(Passkeys);
  private readonly destroyRef = inject(DestroyRef);
  readonly passkeys = this.passkeyPrompt.supported();
  private readonly session = this.auth.token();
  private readonly password = viewChild<ElementRef<HTMLInputElement>>('password');
  private readonly code = viewChild<ElementRef<HTMLInputElement>>('code');
  private attempt = 0;
  readonly busy = signal(false);
  readonly error = signal('');

  constructor() {
    this.dialog.beforeClosed().pipe(takeUntilDestroyed()).subscribe(() => this.cancel());
    this.destroyRef.onDestroy(() => this.cancel());
    effect(() => { if (this.auth.token() !== this.session) { this.cancel();this.dialog.close(false); } });
  }

  async submit(event: Event): Promise<void> {
    event.preventDefault();
    if (this.busy() || !this.current()) return;
    const password = this.password()?.nativeElement.value ?? '';
    const code = (this.code()?.nativeElement.value ?? '').replace(/\s+/g, '');
    this.error.set('');
    if (this.saving && !password) { this.error.set('Enter your current Keynest password.');return; }
    if (!/^[0-9]{6}$/.test(code)) { this.error.set('Enter the six-digit code from your authenticator app.');return; }
    this.clear();
    const attempt = ++this.attempt;
    this.busy.set(true);
    await this.confirm(attempt, this.saving ? { password, code } : { code });
  }

  /** ADR-0034 §5: a passkey from this session's check, made for saving or for using a saved key. */
  async submitPasskey(): Promise<void> {
    if (this.busy() || !this.current()) return;
    const password = this.password()?.nativeElement.value ?? '';
    this.error.set('');
    if (this.saving && !password) { this.error.set('Enter your current Keynest password, then choose Use a passkey instead.');return; }
    // Cleared at once, not kept through the browser's passkey prompt.
    this.clear();
    const attempt = ++this.attempt;
    this.busy.set(true);
    const check = await this.browser.passkeyCheck(this.saving ? 'ai-key-save' : 'ai-key-use');
    if (attempt !== this.attempt || !this.current()) return;
    if (check.outcome !== 'ready') {
      this.refuse(checkRefusal(check, this.browser, 'No passkey is set up for this account. Enter the code from your authenticator app.'));
      return;
    }
    const passkey = await this.passkeyPrompt.get(check.options, this.destroyRef);
    if (attempt !== this.attempt || !this.current()) return;
    if (passkey.outcome !== 'done') {
      this.refuse(passkey.outcome === 'cancelled' ? 'The passkey was not used. Try again, or enter a code.'
        : 'This browser could not use a passkey here. Enter a code instead.');
      return;
    }
    await this.confirm(attempt, this.saving ? { password, passkey: passkey.credential } : { passkey: passkey.credential });
  }

  private async confirm(attempt: number, proof: Parameters<BrowserSessionService['confirmAiKeys']>[0]): Promise<void> {
    const result = await this.browser.confirmAiKeys(proof);
    if (attempt !== this.attempt || !this.current()) return;
    if (result.outcome === 'done') {
      this.busy.set(false);
      // The server's own dates; without them the next request asks the server, which decides anyway.
      this.dialog.close(result.confirmation ?? { until: '', usesLeft: 0, saveUntil: null });
      return;
    }
    if (result.outcome === 'uncertain') { this.refuse('Keynest did not answer. Try again.');return; }
    if (result.status === 403 && result.error?.startsWith('browser_csrf')) void this.browser.refreshPresentation();
    this.refuse(confirmFailure(result.status, result.error));
  }

  @HostListener('document:visibilitychange') conceal(): void { this.clear(); }

  /** The fields come back enabled, and the focus goes to the first one that has to be typed again. */
  private refuse(message: string): void {
    this.busy.set(false);this.error.set(message);
    afterNextRender(() => (this.password() ?? this.code())?.nativeElement.focus(), { injector: this.injector });
  }
  private current(): boolean { return !!this.session && this.auth.token() === this.session; }
  private clear(): void {
    for (const field of [this.password(), this.code()]) if (field) field.nativeElement.value = '';
  }
  private cancel(): void { ++this.attempt;this.clear();this.busy.set(false); }
}

/** Why a confirmation was refused, by the server's fixed code. */
export function confirmFailure(status: number, code?: string): string {
  switch (code) {
    case 'AI_KEY_PASSWORD_INCORRECT': return 'The current password could not be verified.';
    case 'AI_KEY_CODE_INCORRECT': return 'That code is not right. Enter the current code from your authenticator app.';
    case 'AI_KEY_CODE_ALREADY_USED': return 'That code was already used. Wait for the next one in your authenticator app.';
    case 'AI_KEY_PASSKEY_INCORRECT': return 'That passkey was not accepted. Try again.';
    case 'AI_KEY_PASSKEY_REQUIRED': return 'Passkey required is on for this account, so use a passkey here.';
    case 'AI_KEY_CONFIRMATION_CLOSED':
      return 'Too many wrong answers, so saved keys are closed for now. Sign out, then sign in again with a code from your app or a passkey, not a recovery code. You can still use a key once.';
    case 'AI_KEY_SECOND_FACTOR_OFF': return 'Turn on two-step sign-in in Account settings first.';
    case 'AI_SAVED_KEY_MISSING': return 'This account has no saved key any more. Reload the page.';
    case 'AI_SAVED_KEYS_DISABLED': case 'AI_KEY_SESSION_REQUIRED': return 'Saved keys are turned off on this Keynest server.';
    case 'AI_KEY_PASSWORD_BUSY': return 'Keynest is busy. Wait a moment and try again.';
  }
  if (status === 401) return 'This session ended. Sign in again.';
  if (status === 429) return 'Too many attempts. Wait a minute and try again.';
  if (status === 403) return 'This request was refused because the page was out of date. Try again.';
  return 'Keynest could not check this. Try again.';
}
