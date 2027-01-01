import { Component, DestroyRef, effect, inject, signal } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { Observable, Subscription, timeout } from 'rxjs';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { groupedSecret, normalizedCode, normalizedRecoveryCode, SecondFactorProof } from '../../auth/second-factor';
import { PASSKEY_REQUIRED_UNSUPPORTED, Passkeys, checkRefusal } from '../../auth/passkey';
import { SavedAiKeys } from '../ai-keys/saved-ai-keys';
import { PasskeysComponent } from './passkeys.component';
import { qrPath } from './qr-path';
import { InlineErrorComponent } from '../inline-error.component';
import { RunTokens } from '../run-tokens/run-tokens';
import { RunTokensEndingComponent } from '../run-tokens/run-tokens-ending.component';

interface Status {
  enabled: boolean; enabledAt: string | null; recoveryCodesLeft: number; setupAvailable: boolean;
  passkeysAvailable?: boolean; passkeys?: number; passkeyRequired?: boolean;
}
interface Setup { otpauthUri: string; secret: string; expiresAt: string }

/** Codes left at or below which the section asks the owner to make new recovery codes (ADR-0029 §7). */
export const LOW_RECOVERY_CODES = 3;

type Stage = 'status' | 'password' | 'scan' | 'codes' | 'regenerate' | 'disable';

/**
 * Account → Two-step sign-in (ADR-0029 §7). The setup secret, its URI and the recovery codes live only in this
 * component's memory and are dropped when the step closes, the session changes or the page goes away.
 */
@Component({
  selector: 'kn-two-step-sign-in',
  imports: [FormsModule, MatButtonModule, InlineErrorComponent, PasskeysComponent, RunTokensEndingComponent],
  styleUrls: ['../page-shared.css', './two-step-sign-in.component.css'],
  templateUrl: './two-step-sign-in.component.html',
})
export class TwoStepSignInComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly browserSessions = inject(BrowserSessionService);
  private readonly url = `${inject(API_BASE_URL)}/account/second-factor`;
  private readonly session = this.auth.token();
  private request?: Subscription;
  private downloadUrl = '';
  /** Turning two-step sign-in off deletes these, so that step says so first (ADR-0041 §4). */
  readonly savedAiKeys = inject(SavedAiKeys);
  /** Turning it on ends these, and either way making one then asks for something else (ADR-0043 §5). */
  private readonly runTokens = inject(RunTokens);
  readonly lowCodes = LOW_RECOVERY_CODES;
  private readonly passkeys = inject(Passkeys);
  private readonly destroyRef = inject(DestroyRef);
  readonly passkeysSupported = this.passkeys.supported();
  private attempt = 0;
  readonly status = signal<Status | null>(null);
  readonly stage = signal<Stage>('status');
  readonly busy = signal(false);
  readonly error = signal('');
  readonly notice = signal('');
  readonly password = signal('');
  readonly code = signal('');
  readonly useRecoveryCode = signal(false);
  readonly qr = signal<{ size: number; path: string } | null>(null);
  readonly secret = signal('');
  readonly recoveryCodes = signal<string[]>([]);
  readonly saved = signal(false);
  /** After new codes, the old ones stop working, so the owner must confirm they kept the new list. */
  private codesAfter: 'enabled' | 'regenerated' = 'enabled';

  constructor() {
    effect(() => {
      if (this.auth.token() === this.session) return;
      ++this.attempt;this.clearSecrets();this.request?.unsubscribe();this.status.set(null);this.stage.set('status');this.busy.set(false);
      this.error.set('Your session changed. Close this section and open it again.');
    });
    this.destroyRef.onDestroy(() => { this.request?.unsubscribe();this.clearSecrets(); });
    this.load();
  }

  load(): void {
    if (!this.current()) return;
    this.request?.unsubscribe();
    this.request = this.http.get<Status>(this.url, { headers: this.auth.authHeaders() }).pipe(timeout(15000)).subscribe({
      next: status => { if (this.current()) this.status.set(status); },
      error: failure => { if (this.current()) this.error.set(this.message(failure, 'Could not load two-step sign-in. Close this section and try again.')); },
    });
  }

  begin(stage: 'password' | 'regenerate' | 'disable'): void {
    if (this.busy()) return;
    this.clearSecrets();this.error.set('');this.notice.set('');this.stage.set(stage);
    if (stage === 'disable') this.savedAiKeys.load();
  }

  cancel(): void {
    if (this.busy()) return;
    ++this.attempt;this.clearSecrets();this.error.set('');this.stage.set('status');
  }

  toggleRecoveryCode(): void {
    if (this.busy()) return;
    this.useRecoveryCode.set(!this.useRecoveryCode());this.code.set('');
  }

  /** Step 1 of turning it on: the account password starts a setup and returns the secret to scan. */
  startSetup(): void {
    const password = this.takePassword();
    if (password === null) return;
    this.send(this.post<Setup>('/setup', { password }), setup => {
      this.secret.set(setup.secret);
      try { this.qr.set(qrPath(setup.otpauthUri)); } catch { this.qr.set(null); }
      this.stage.set('scan');
    }, 'Account password verification failed. Try again.');
  }

  /** Step 2: a code from the app proves it was added; the answer is the ten recovery codes. */
  confirmSetup(): void {
    const code = normalizedCode(this.code());this.code.set('');
    if (!code) { this.error.set('Enter the 6-digit code from your authenticator app.');return; }
    this.send(this.post<{ recoveryCodes: string[] }>('/confirm', { code }), issued => {
      this.secret.set('');this.qr.set(null);
      this.showCodes(issued.recoveryCodes, 'enabled');
      this.runTokens.load();
    }, 'That code was not accepted. Check the time on your phone and enter the current code.');
  }

  /** New recovery codes: the password and a current code, or a passkey when Passkey required is on (ADR-0034 §5). */
  async regenerate(): Promise<void> {
    const password = this.takePassword();
    const code = normalizedCode(this.code());this.code.set('');
    if (password === null) return;
    const required = this.passkeyRequired();
    if (required && !this.passkeysSupported) { this.error.set(PASSKEY_REQUIRED_UNSUPPORTED);return; }
    if (!required && !code) { this.error.set('Enter the 6-digit code from your authenticator app.');return; }
    const proof = required ? await this.passkeyProof('recovery-codes') : { code: code as string };
    if (!proof) return;
    this.send(this.post<{ recoveryCodes: string[] }>('/recovery-codes', { password, ...proof }),
      issued => this.showCodes(issued.recoveryCodes, 'regenerated'),
      required ? 'The password or passkey was not accepted. Try again.' : 'The password or code was not accepted. Try again.');
  }

  /** Turning it off: the password and a code or recovery code, or a passkey or recovery code with Passkey required on. */
  async disable(): Promise<void> {
    const password = this.takePassword();
    const typed = this.code();this.code.set('');
    if (password === null) return;
    const required = this.passkeyRequired();
    const recovery = this.useRecoveryCode() || (required && !this.passkeysSupported);
    if (recovery ? !normalizedRecoveryCode(typed) : !required && !normalizedCode(typed)) {
      this.error.set(recovery ? 'Enter one of your recovery codes.' : 'Enter the 6-digit code from your authenticator app.');return;
    }
    const proof: SecondFactorProof | null = recovery ? { recoveryCode: typed.trim() }
      : required ? await this.passkeyProof('disable') : { code: normalizedCode(typed) as string };
    if (!proof) return;
    this.send(this.post<{ enabled: false }>('/disable', { password, ...proof }), () => {
      this.clearSecrets();this.stage.set('status');
      this.notice.set('Two-step sign-in is off. Your password alone signs in again.');
      this.load();
      if (this.savedAiKeys.loaded()) this.savedAiKeys.deleted();
      if (this.runTokens.loaded()) this.runTokens.load();
    }, 'The password or code was not accepted. Try again.');
  }

  copyCodes(): void {
    const text = this.recoveryCodes().join('\n');
    if (!text) return;
    navigator.clipboard?.writeText(text).then(
      () => this.notice.set('Recovery codes copied. Paste them somewhere safe, then clear your clipboard.'),
      () => this.error.set('Your browser did not allow copying. Use Download instead.'));
  }

  downloadCodes(): void {
    const codes = this.recoveryCodes();
    if (!codes.length) return;
    this.revokeDownload();
    try {
      const file = new Blob([`Keynest recovery codes\nEach code works once. Keep them somewhere safe and offline.\n\n${codes.join('\n')}\n`],
        { type: 'text/plain' });
      this.downloadUrl = URL.createObjectURL(file);
      const link = document.createElement('a');link.href = this.downloadUrl;link.download = 'keynest-recovery-codes.txt';
      link.click();
      this.notice.set('Download started. Keep the file somewhere safe and offline.');
    } catch {
      this.revokeDownload();this.error.set('Your browser could not start the download. Copy the codes instead.');
    }
  }

  /** The owner confirmed the codes are saved; they leave memory and the status reloads. */
  finishCodes(): void {
    if (!this.saved()) return;
    const after = this.codesAfter;
    this.clearSecrets();this.stage.set('status');
    this.notice.set(after === 'enabled' ? 'Two-step sign-in is on. Next time you sign in, Keynest will ask for a code.'
      : 'New recovery codes are ready. The old ones no longer work.');
    this.load();
    if (after === 'enabled' && this.savedAiKeys.loaded()) this.savedAiKeys.load();
  }

  /** Passkey required is on, so codes from the app are refused for these steps. */
  passkeyRequired(): boolean { return this.status()?.passkeyRequired === true; }

  /** The passkey section shows once two-step sign-in is on and this server offers passkeys. */
  passkeysShown(status: Status): boolean { return status.enabled && status.passkeysAvailable === true; }

  enabledSince(status: Status): string {
    if (!status.enabledAt) return '';
    const date = new Date(status.enabledAt);
    return Number.isNaN(date.getTime()) ? '' : date.toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' });
  }

  readonly grouped = groupedSecret;

  private showCodes(codes: string[], after: 'enabled' | 'regenerated'): void {
    this.recoveryCodes.set(Array.isArray(codes) ? codes.filter(code => typeof code === 'string') : []);
    this.saved.set(false);this.codesAfter = after;this.stage.set('codes');
  }

  /** A passkey for one step, from this session's check, or null after saying why not. Nothing is sent if cancelled. */
  private async passkeyProof(purpose: 'recovery-codes' | 'disable'): Promise<{ passkey: string } | null> {
    const attempt = ++this.attempt;
    this.busy.set(true);
    try {
      const check = await this.browserSessions.passkeyCheck(purpose);
      if (attempt !== this.attempt || !this.current()) return null;
      if (check.outcome !== 'ready') {
        this.error.set(checkRefusal(check, this.browserSessions, 'This account has no passkeys. Use a recovery code.'));
        return null;
      }
      const passkey = await this.passkeys.get(check.options, this.destroyRef);
      if (attempt !== this.attempt || !this.current()) return null;
      if (passkey.outcome === 'done') return { passkey: passkey.credential };
      this.error.set(passkey.outcome === 'cancelled' ? "Nothing was changed. The browser's passkey prompt was closed."
        : passkey.outcome === 'unsupported' ? PASSKEY_REQUIRED_UNSUPPORTED : 'Nothing was changed. The browser could not use a passkey here.');
      return null;
    } finally {
      if (attempt === this.attempt) this.busy.set(false);
    }
  }

  private takePassword(): string | null {
    const password = this.password();this.password.set('');this.error.set('');this.notice.set('');
    if (this.busy() || !this.current()) return null;
    if (!password || password.length > 32768) { this.error.set('Enter your current account password.');return null; }
    return password;
  }

  private post<T>(path: string, body: object): Observable<T> {
    return this.http.post<T>(`${this.url}${path}`, body, { headers: this.auth.authHeaders() }).pipe(timeout(20000));
  }

  private send<T>(request: Observable<T>, done: (value: T) => void, refused: string): void {
    this.busy.set(true);this.error.set('');
    this.request?.unsubscribe();
    this.request = request.subscribe({
      next: value => { if (!this.current()) return;this.busy.set(false);done(value); },
      error: failure => {
        if (!this.current()) return;
        this.busy.set(false);
        const code = failure instanceof HttpErrorResponse ? failure.error?.code : undefined;
        if (code === 'SECOND_FACTOR_SETUP_REQUIRED') { this.clearSecrets();this.stage.set('status'); }
        if (code === 'SECOND_FACTOR_ALREADY_ON' || code === 'SECOND_FACTOR_NOT_ON') { this.clearSecrets();this.stage.set('status');this.load(); }
        this.error.set(this.message(failure, refused));
      },
    });
  }

  private message(failure: unknown, refused: string): string {
    const response = failure instanceof HttpErrorResponse ? failure : null;
    const status = response?.status ?? 0;
    const code = response?.error?.code;
    const browserError = response?.error?.error;
    if (status === 401) return 'Your session expired. Sign in again.';
    if (status === 403 && typeof browserError === 'string' && browserError.startsWith('browser_csrf')) {
      void this.browserSessions.refreshPresentation();
      return 'This request was refused because the page was out of date. Try again.';
    }
    switch (code) {
      case 'SECOND_FACTOR_REAUTH_FAILED': return 'Account password verification failed. Try again.';
      case 'SECOND_FACTOR_CODE_INVALID': return refused;
      case 'SECOND_FACTOR_CODES_CLOSED': return 'Too many wrong codes, so codes are not taken here for now. Sign out and sign in again with a new code, then try again.';
      case 'SECOND_FACTOR_UNAVAILABLE': return 'Turning on two-step sign-in is switched off on this Keynest server.';
      case 'SECOND_FACTOR_ALREADY_ON': return 'Two-step sign-in is already on.';
      case 'SECOND_FACTOR_NOT_ON': return 'Two-step sign-in is already off.';
      case 'SECOND_FACTOR_SETUP_REQUIRED': return 'The setup step expired. Choose Turn on two-step sign-in to start again.';
      case 'SECOND_FACTOR_INVALID_REQUEST': return 'Check what you entered and try again.';
      case 'SECOND_FACTOR_PASSKEY_REQUIRED': return 'Passkey required is on, so use a passkey or a recovery code for this step.';
      case 'PASSKEY_INVALID': return 'The passkey was not accepted. Try again.';
    }
    if (status === 429) return 'Too many attempts. Wait a minute and try again.';
    if (status === 503) return 'Password operations are busy. Wait a moment and try again.';
    if (status === 403) return refused;
    return status === 0 ? 'Could not connect to Manager. Check API health and try again.' : 'The request did not complete. Try again.';
  }

  private current(): boolean { return !!this.session && this.auth.token() === this.session; }

  private clearSecrets(): void {
    this.password.set('');this.code.set('');this.useRecoveryCode.set(false);
    this.secret.set('');this.qr.set(null);this.recoveryCodes.set([]);this.saved.set(false);
    this.revokeDownload();
  }

  private revokeDownload(): void {
    if (this.downloadUrl) { URL.revokeObjectURL(this.downloadUrl);this.downloadUrl = ''; }
  }
}
