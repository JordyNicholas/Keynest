import { Component, DestroyRef, ElementRef, HostListener, effect, inject, signal, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { HttpClient } from '@angular/common/http';
import { timeout } from 'rxjs';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { InlineErrorComponent } from '../inline-error.component';
import { PASSKEY_UNSUPPORTED, Passkeys, checkRefusal } from '../../auth/passkey';

/**
 * ADR-0033 §2: after 10 reveals in five minutes, this session asks for the account password again (and the code from the
 * authenticator app, a recovery code or a passkey when two-step sign-in is on, ADR-0034). Closes with `true` once the
 * server confirmed it.
 */
@Component({
  selector: 'kn-unlock-reveals-dialog',
  imports: [MatButtonModule, MatDialogModule, InlineErrorComponent],
  template: `<h2 mat-dialog-title id="unlock-reveals-title">Confirm it's you</h2><mat-dialog-content>
    @if (impact) {
      <p>Each impact check counts like revealing a password, because its counts can tell something about your passwords.
        You've used several in a few minutes. To check again, enter your Keynest password.</p>
    } @else {
      <p>You revealed several passwords in a few minutes. To reveal more, enter your Keynest password again.</p>
    }
    <kn-inline-error [(message)]="error" />
    <form id="unlock-reveals-form" autocomplete="off" (submit)="submit($event)" [attr.aria-busy]="busy()">
      <label for="unlock-reveals-password">Current Keynest password</label>
      <input #password id="unlock-reveals-password" [type]="visible() ? 'text' : 'password'" autocomplete="current-password"
        required maxlength="32768" [disabled]="busy()" />
      <button mat-stroked-button type="button" [disabled]="busy()" [attr.aria-pressed]="visible()" aria-controls="unlock-reveals-password"
        (click)="visible.set(!visible())">{{ visible() ? 'Hide password' : 'Show password' }}</button>
      @if (recovery()) {
        <label for="unlock-reveals-code">Recovery code (only if two-step sign-in is on; each code works once)</label>
        <input #code id="unlock-reveals-code" autocomplete="one-time-code" data-1p-ignore data-lpignore="true" data-bwignore autocapitalize="characters" spellcheck="false" maxlength="64" [disabled]="busy()" />
      } @else {
        <label for="unlock-reveals-code">Code from your authenticator app (only if two-step sign-in is on)</label>
        <input #code id="unlock-reveals-code" inputmode="numeric" autocomplete="one-time-code" maxlength="8" [disabled]="busy()" />
      }
      <button mat-stroked-button type="button" [disabled]="busy()" (click)="recovery.set(!recovery())">{{ recovery() ? 'Use the app code instead' : 'Use a recovery code instead' }}</button>
      @if (offersPasskey()) {
        <button mat-stroked-button type="button" id="unlock-reveals-passkey" [disabled]="busy()" (click)="submitPasskey()">Continue with a passkey</button>
      }
      @if (busy()) { <p role="status">Checking your password…</p> }
    </form></mat-dialog-content><mat-dialog-actions align="end">
      <button mat-stroked-button type="button" mat-dialog-close>Cancel</button>
      <button mat-flat-button type="submit" form="unlock-reveals-form" [disabled]="busy()">{{ busy() ? 'Checking…' : 'Continue' }}</button>
    </mat-dialog-actions>`,
  styleUrls: ['../page-shared.css', '../account/sign-out-devices-dialog.component.css'],
})
export class UnlockRevealsDialogComponent {
  readonly dialog = inject<MatDialogRef<UnlockRevealsDialogComponent, boolean>>(MatDialogRef);
  /** ADR-0039 §1: opened by the impact check, which counts as a reveal; the reveal wording otherwise. */
  readonly impact = inject<{ reason?: string } | null>(MAT_DIALOG_DATA, { optional: true })?.reason === 'impact';
  private readonly auth = inject(AuthService);
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly browser = inject(BrowserSessionService);
  private readonly session = this.auth.token();
  private readonly password = viewChild<ElementRef<HTMLInputElement>>('password');
  private readonly code = viewChild<ElementRef<HTMLInputElement>>('code');
  private attempt = 0;
  readonly visible = signal(false);readonly busy = signal(false);readonly error = signal('');readonly recovery = signal(false);
  private readonly destroyRef = inject(DestroyRef);
  /** ADR-0034: the passkey way in, offered where the browser has WebAuthn and the account has a passkey. */
  private readonly passkeyPrompt = inject(Passkeys);
  readonly passkeys = this.passkeyPrompt.supported();
  readonly offersPasskey = signal(false);
  constructor() {
    if (this.passkeys) this.findPasskeys();
    this.dialog.beforeClosed().pipe(takeUntilDestroyed()).subscribe(() => this.cancel());
    this.destroyRef.onDestroy(() => this.cancel());
    effect(() => { if (this.auth.token() !== this.session) { this.cancel();this.dialog.close(false); } });
  }
  /** Without an answer the button shows, as the server refuses a passkey step the account can't take. */
  private findPasskeys(): void {
    this.http.get<{ passkeysAvailable?: unknown; passkeys?: unknown }>(`${this.api}/account/second-factor`, { headers: this.auth.authHeaders() })
      .pipe(timeout(10000), takeUntilDestroyed(this.destroyRef)).subscribe({
        next: status => this.offersPasskey.set(status?.passkeysAvailable === true && typeof status.passkeys === 'number' && status.passkeys > 0),
        error: () => this.offersPasskey.set(true),
      });
  }
  async submit(event: Event): Promise<void> {
    event.preventDefault();if (this.busy()) return;
    const currentPassword = this.password()?.nativeElement.value ?? '';
    const entered = this.code()?.nativeElement.value ?? '';
    const recovery = this.recovery();
    const code = recovery ? entered.trim() : entered.replace(/\s+/g, '');
    this.clear();this.error.set('');
    if (!this.session || this.auth.token() !== this.session) return;
    if (!currentPassword || currentPassword.length > 32768) { this.error.set('Enter your current Keynest password.');return; }
    if (code && !recovery && !/^[0-9]{6}$/.test(code)) { this.error.set('The code has six digits.');return; }
    const attempt = ++this.attempt;this.busy.set(true);
    const result = await this.browser.unlockReveals(currentPassword, !code ? {} : recovery ? { recoveryCode: code } : { code });
    if (attempt !== this.attempt || this.auth.token() !== this.session) return;
    this.busy.set(false);
    if (result.outcome === 'done') { this.dialog.close(true);return; }
    if (result.outcome === 'uncertain') { this.error.set('Keynest did not answer. Try again.');return; }
    // The account has a passkey, whatever the check on opening said.
    if (result.error === 'browser_passkey_required' && this.passkeys) this.offersPasskey.set(true);
    this.error.set(result.error === 'browser_password_incorrect' ? 'The current password could not be verified.'
      : result.error === 'browser_code_incorrect' ? (recovery ? 'That recovery code is not valid or was already used.' : 'Enter the current code from your authenticator app.')
      : result.error === 'browser_codes_closed' ? `Too many wrong codes, so codes from your app are not taken here for now. ${this.offersPasskey() ? 'Use a passkey or a recovery code' : 'Use a recovery code'}, or sign out and sign in again with a new code.`
      : result.error === 'browser_passkey_required' ? (this.passkeys ? 'This account needs a passkey or a recovery code. Choose Continue with a passkey, or use a recovery code.'
        : 'This account needs a passkey or a recovery code, and this browser cannot use passkeys. Use a recovery code.')
      : result.status === 429 ? 'Too many attempts. Wait a minute and try again.'
      : result.error === 'browser_password_busy' ? 'Keynest is busy. Wait a moment and try again.'
      : result.status === 400 ? 'Leave the code empty if two-step sign-in is off.'
      : result.status === 401 ? 'This session ended. Sign in again.'
      : 'This request was refused. Reload the page and try again.');
  }
  /** ADR-0034 §5: the password with a passkey from this session's check for the unlock step. */
  async submitPasskey(): Promise<void> {
    if (this.busy()) return;
    const currentPassword = this.password()?.nativeElement.value ?? '';
    this.error.set('');
    if (!this.session || this.auth.token() !== this.session) return;
    if (!currentPassword || currentPassword.length > 32768) { this.error.set('Enter your current Keynest password, then choose Continue with a passkey.');return; }
    // Like submit(): the field is cleared at once, not kept through the browser's passkey prompt.
    this.clear();
    const attempt = ++this.attempt;this.busy.set(true);
    const check = await this.browser.passkeyCheck('unlock');
    if (attempt !== this.attempt || this.auth.token() !== this.session) return;
    if (check.outcome !== 'ready') {
      this.busy.set(false);
      this.error.set(checkRefusal(check, this.browser, 'No passkey is set up for this account. Use the code from your authenticator app or a recovery code.'));
      return;
    }
    const passkey = await this.passkeyPrompt.get(check.options, this.destroyRef);
    if (attempt !== this.attempt || this.auth.token() !== this.session) return;
    if (passkey.outcome !== 'done') {
      this.busy.set(false);
      this.error.set(passkey.outcome === 'cancelled' ? 'The passkey was not used. Try again, or use a code.'
        : passkey.outcome === 'unsupported' ? PASSKEY_UNSUPPORTED : 'The browser could not use a passkey here. Use a code instead.');
      return;
    }
    const result = await this.browser.unlockReveals(currentPassword, { passkey: passkey.credential });
    if (attempt !== this.attempt || this.auth.token() !== this.session) return;
    this.clear();this.busy.set(false);
    if (result.outcome === 'done') { this.dialog.close(true);return; }
    if (result.outcome === 'uncertain') { this.error.set('Keynest did not answer. Try again.');return; }
    this.error.set(result.error === 'browser_password_incorrect' ? 'The current password could not be verified.'
      : result.error === 'browser_passkey_incorrect' ? 'That passkey was not accepted. Try again.'
      : result.status === 429 ? 'Too many attempts. Wait a minute and try again.'
      : result.status === 401 ? 'This session ended. Sign in again.'
      : 'This request was refused. Reload the page and try again.');
  }
  @HostListener('document:visibilitychange') conceal(): void { this.clear(); }
  private clear(): void {
    if (this.password()) this.password()!.nativeElement.value = '';
    if (this.code()) this.code()!.nativeElement.value = '';
    this.visible.set(false);
  }
  private cancel(): void { ++this.attempt;this.clear();this.busy.set(false); }
}
