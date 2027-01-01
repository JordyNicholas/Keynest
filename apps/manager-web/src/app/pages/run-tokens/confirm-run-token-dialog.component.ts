import { Component, DestroyRef, ElementRef, HostListener, Injector, afterNextRender, effect, inject, signal, viewChild } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { Subscription } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys, checkRefusal } from '../../auth/passkey';
import { InlineErrorComponent } from '../inline-error.component';
import { NewRunToken, RunTokenProof, RunTokenRequest, RunTokens, runTokenFailure } from './run-tokens';

type Refused = { refused: string; items: string[] };

/**
 * What the dialog closes with: the new token, a message for the form when the request itself was refused, or a lasting
 * one when a token may exist that nobody saw.
 */
export type RunTokenOutcome = { made: NewRunToken } | Refused | { unsure: string };

/**
 * ADR-0043 §5: proves that it's the owner before a run token is made, with the account password and, with two-step
 * sign-in on, a code from the authenticator app or a passkey. The proof is for this one token.
 */
@Component({
  selector: 'kn-confirm-run-token-dialog',
  imports: [MatButtonModule, MatDialogModule, InlineErrorComponent],
  template: `<h2 mat-dialog-title id="confirm-run-token-title">Confirm it's you</h2><mat-dialog-content>
    <p>To make this token, enter your Keynest password{{ twoStep ? ' and a code from your authenticator app' : '' }}{{ passkeys ? ', or your password and a passkey' : '' }}.</p>
    <kn-inline-error [(message)]="error" />
    <form id="confirm-run-token-form" autocomplete="off" (submit)="submit($event)" [attr.aria-busy]="busy()">
      <label for="confirm-run-token-password">Current Keynest password</label>
      <input #password id="confirm-run-token-password" type="password" autocomplete="current-password" required maxlength="32768" [disabled]="busy()" />
      @if (twoStep) {
        <label for="confirm-run-token-code">Code from your authenticator app</label>
        <input #code id="confirm-run-token-code" inputmode="numeric" autocomplete="one-time-code" maxlength="8" [disabled]="busy()" />
        @if (passkeys) {
          <button mat-stroked-button type="button" id="confirm-run-token-passkey" [disabled]="busy()" (click)="submitPasskey()">Use a passkey instead</button>
        }
      }
      @if (busy()) { <p role="status">Checking…</p> }
    </form></mat-dialog-content><mat-dialog-actions align="end">
      <button mat-stroked-button type="button" [disabled]="sending()" mat-dialog-close>Cancel</button>
      <button mat-flat-button type="submit" form="confirm-run-token-form" [disabled]="busy()">{{ busy() ? 'Checking…' : 'Make the token' }}</button>
    </mat-dialog-actions>`,
  styleUrls: ['../page-shared.css', '../account/sign-out-devices-dialog.component.css'],
})
export class ConfirmRunTokenDialogComponent {
  readonly dialog = inject<MatDialogRef<ConfirmRunTokenDialogComponent, RunTokenOutcome>>(MatDialogRef);
  private readonly request = inject<RunTokenRequest>(MAT_DIALOG_DATA);
  private readonly tokens = inject(RunTokens);
  private readonly auth = inject(AuthService);
  private readonly injector = inject(Injector);
  private readonly browser = inject(BrowserSessionService);
  private readonly passkeyPrompt = inject(Passkeys);
  private readonly destroyRef = inject(DestroyRef);
  readonly twoStep = this.tokens.secondFactor();
  readonly passkeys = this.twoStep && this.passkeyPrompt.supported();
  private readonly session = this.auth.token();
  private readonly password = viewChild<ElementRef<HTMLInputElement>>('password');
  private readonly code = viewChild<ElementRef<HTMLInputElement>>('code');
  private attempt = 0;
  private sent?: Subscription;
  readonly busy = signal(false);
  /** The request is on its way: closing now would lose the only answer that holds the token. */
  readonly sending = signal(false);
  readonly error = signal('');

  constructor() {
    this.dialog.beforeClosed().pipe(takeUntilDestroyed()).subscribe(() => this.cancel());
    this.destroyRef.onDestroy(() => this.cancel());
    effect(() => { if (this.auth.token() !== this.session) { this.cancel();this.dialog.close(); } });
  }

  submit(event: Event): void {
    event.preventDefault();
    if (this.busy() || !this.current()) return;
    const password = this.password()?.nativeElement.value ?? '';
    const code = (this.code()?.nativeElement.value ?? '').replace(/\s+/g, '');
    this.error.set('');
    if (!password) { this.error.set('Enter your current Keynest password.');return; }
    if (this.twoStep && !/^[0-9]{6}$/.test(code)) { this.error.set('Enter the six-digit code from your authenticator app.');return; }
    this.clear();
    this.send(++this.attempt, this.twoStep ? { password, code } : { password });
  }

  /** ADR-0034 §5: a passkey from a check made for a run token and nothing else. */
  async submitPasskey(): Promise<void> {
    if (this.busy() || !this.current()) return;
    const password = this.password()?.nativeElement.value ?? '';
    this.error.set('');
    if (!password) { this.error.set('Enter your current Keynest password, then choose Use a passkey instead.');return; }
    this.clear();
    const attempt = ++this.attempt;
    this.busy.set(true);
    const check = await this.browser.passkeyCheck('run-token');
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
    this.send(attempt, { password, passkey: passkey.credential });
  }

  private send(attempt: number, proof: RunTokenProof): void {
    this.busy.set(true);this.sending.set(true);this.dialog.disableClose = true;
    this.sent = this.tokens.make(this.request, proof).subscribe({
      next: (made) => { if (attempt === this.attempt && this.current()) this.dialog.close({ made }); },
      error: (failure) => {
        if (attempt !== this.attempt || !this.current()) return;
        this.sending.set(false);this.dialog.disableClose = false;
        const about = requestRefusal(failure);
        // The list also says whether run tokens are on and whether a code is needed, so the next try asks for the right thing.
        if (about) { this.tokens.load();this.dialog.close(about);return; }
        const status = (failure as { status?: unknown } | null)?.status;
        const code = runTokenFailure(failure);
        if (typeof status !== 'number' || status === 0 || (status >= 500 && !code?.startsWith('RUN_TOKEN_'))) {
          // It may have been made, and its only answer is lost.
          this.tokens.load();
          this.dialog.close({ unsure: 'Keynest did not answer. If a new token shows in the list, revoke it, because Keynest can’t show it again. Then try again.' });
          return;
        }
        if (status === 403 && code?.startsWith('browser_csrf')) void this.browser.refreshPresentation();
        this.refuse(proofRefusal(status, code));
      },
    });
  }

  @HostListener('document:visibilitychange') conceal(): void { this.clear(); }

  private refuse(message: string): void {
    this.busy.set(false);this.error.set(message);
    afterNextRender(() => this.password()?.nativeElement.focus(), { injector: this.injector });
  }
  private current(): boolean { return !!this.session && this.auth.token() === this.session; }
  private clear(): void {
    for (const field of [this.password(), this.code()]) if (field) field.nativeElement.value = '';
  }
  private cancel(): void {
    ++this.attempt;this.clear();this.sent?.unsubscribe();this.busy.set(false);this.sending.set(false);
  }
}

/** A refusal about the token asked for, which the form behind the dialog has to change, or null. */
function requestRefusal(failure: unknown): Refused | null {
  const refused = (message: string, items: string[] = []) => ({ refused: message, items });
  switch (runTokenFailure(failure)) {
    case 'RUN_TOKEN_ITEMS_REFUSED': {
      const items = (failure as { error?: { items?: unknown } }).error?.items;
      return refused('A token can’t cover the marked items. They may be deleted, or be of a kind it never covers. Remove them and try again.',
        Array.isArray(items) ? items.filter((id) => typeof id === 'string') : []);
    }
    case 'RUN_TOKEN_LIMIT': return refused('You have as many run tokens as Keynest allows. Revoke one first.');
    case 'RUN_TOKEN_VARIABLE_REFUSED': return refused('Keynest doesn’t allow one of these variable names. Choose another.');
    case 'RUN_TOKEN_INVALID_REQUEST': case 'RUN_TOKEN_REQUEST_TOO_LARGE':
      return refused('Keynest couldn’t read this request. If you just changed two-step sign-in, try again. Otherwise check the name and the items first.');
    case 'RUN_TOKEN_CODE_REQUIRED': return refused('Two-step sign-in was just turned on, so making a token now needs a code too. Choose Continue again.');
    case 'RUN_TOKENS_DISABLED': case 'RUN_TOKEN_SESSION_REQUIRED': return refused('Run tokens are turned off on this Keynest server.');
    case 'RUN_TOKEN_DEMO_KEY': case 'RUN_TOKEN_CUSTODY_NOT_READY':
      return refused('This Keynest server isn’t set up to protect run tokens yet. A Keynest administrator can change that.');
  }
  return null;
}

/** Why the password, code or passkey was refused, by the server's fixed code. */
export function proofRefusal(status: number, code?: string): string {
  switch (code) {
    case 'RUN_TOKEN_PASSWORD_INCORRECT': return 'The current password could not be verified.';
    case 'RUN_TOKEN_CODE_INCORRECT': return 'That code is not right. Enter the current code from your authenticator app.';
    case 'RUN_TOKEN_CODE_ALREADY_USED': return 'That code was already used. Wait for the next one in your authenticator app.';
    case 'RUN_TOKEN_PASSKEY_INCORRECT': return 'That passkey was not accepted. Try again.';
    case 'RUN_TOKEN_PASSKEY_REQUIRED': return 'Passkey required is on for this account, so use a passkey here.';
    case 'RUN_TOKEN_CONFIRMATION_CLOSED':
      return 'Too many wrong answers, so new run tokens are closed for now. Sign out, then sign in again with a code from your app or a passkey, not a recovery code.';
    case 'RUN_TOKEN_PASSWORD_BUSY': return 'Keynest is busy. Wait a moment and try again.';
    case 'RUN_TOKEN_SESSION_ENDED': return 'This session ended. Sign in again.';
  }
  if (status === 401) return 'This session ended. Sign in again.';
  if (status === 429) return 'Too many attempts. Wait a minute and try again.';
  if (status === 403) return 'This request was refused because the page was out of date. Try again.';
  return 'Keynest could not make this token. Try again.';
}
