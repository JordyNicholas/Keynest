import { Component, DestroyRef, effect, inject, input, output, signal } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { firstValueFrom, timeout } from 'rxjs';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { PASSKEY_UNSUPPORTED, PasskeyOutcome, Passkeys, checkRefusal } from '../../auth/passkey';
import { normalizedCode, normalizedRecoveryCode } from '../../auth/second-factor';
import { InlineErrorComponent } from '../inline-error.component';
import { RunTokens } from '../run-tokens/run-tokens';
import { RunTokensEndingComponent } from '../run-tokens/run-tokens-ending.component';

export interface PasskeySummary { id: string; name: string; createdAt: string; lastUsedAt: string | null; backedUp: boolean }
interface Listing { required: boolean; passkeys: PasskeySummary[] }

/** At most this many passkeys per account (ADR-0034 §4). */
export const MAX_PASSKEYS = 10;

type Stage = 'list' | 'add' | 'rename' | 'remove' | 'required-on' | 'required-off';

/**
 * Account → Two-step sign-in → Passkeys (ADR-0034 §7): add a passkey (the password and a current code, or a passkey
 * with Passkey required on, then the browser's own prompt), rename and remove, and the Passkey required switch. Browser
 * sessions only. Nothing typed is kept after a step; a passkey response is sent once and dropped.
 */
@Component({
  selector: 'kn-passkeys',
  imports: [FormsModule, MatButtonModule, InlineErrorComponent, RunTokensEndingComponent],
  styleUrls: ['../page-shared.css', './two-step-sign-in.component.css'],
  templateUrl: './passkeys.component.html',
})
export class PasskeysComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly browserSessions = inject(BrowserSessionService);
  private readonly url = `${inject(API_BASE_URL)}/account/passkeys`;
  private readonly session = this.auth.token();
  private attempt = 0;
  private loadAttempt = 0;
  /** Recovery codes left, from the two-step status, for the hint beside turning the switch off. */
  readonly recoveryCodesLeft = input(0);
  /** Something that changes the two-step status happened (the switch, adding the first passkey). */
  readonly changed = output<void>();
  private readonly passkeys = inject(Passkeys);
  private readonly runTokens = inject(RunTokens);
  private readonly destroyRef = inject(DestroyRef);
  readonly supported = this.passkeys.supported();
  readonly max = MAX_PASSKEYS;
  readonly listing = signal<Listing | null>(null);
  readonly stage = signal<Stage>('list');
  readonly selected = signal<PasskeySummary | null>(null);
  readonly busy = signal(false);
  readonly error = signal('');
  readonly notice = signal('');
  readonly name = signal('');
  readonly password = signal('');
  readonly code = signal('');
  readonly useRecoveryCode = signal(false);

  constructor() {
    effect(() => {
      if (this.auth.token() === this.session) return;
      ++this.attempt;++this.loadAttempt;this.clearTyped();this.listing.set(null);this.stage.set('list');this.busy.set(false);
      this.error.set('Your session changed. Close this section and open it again.');
    });
    this.destroyRef.onDestroy(() => { ++this.attempt;++this.loadAttempt;this.clearTyped(); });
    void this.load();
  }

  async load(): Promise<void> {
    if (!this.current()) return;
    // Its own counter: a reload after a change must not look like a newer change to that change's clean-up.
    const attempt = ++this.loadAttempt;
    try {
      const listing = await firstValueFrom(this.http.get<Listing>(this.url, { headers: this.auth.authHeaders() }).pipe(timeout(15000)));
      if (attempt === this.loadAttempt && this.current()) this.listing.set(listing);
    } catch (failure) {
      if (attempt === this.loadAttempt && this.current()) this.error.set(this.message(failure, 'Could not load your passkeys. Close this section and try again.'));
    }
  }

  begin(stage: Exclude<Stage, 'list'>, passkey: PasskeySummary | null = null): void {
    if (this.busy()) return;
    this.clearTyped();this.error.set('');this.notice.set('');
    this.selected.set(passkey);
    if (stage === 'rename' && passkey) this.name.set(passkey.name);
    if (stage === 'add') this.name.set(this.suggestedName());
    this.stage.set(stage);
  }

  cancel(): void {
    if (this.busy()) return;
    ++this.attempt;this.clearTyped();this.error.set('');this.selected.set(null);this.stage.set('list');
  }

  toggleRecoveryCode(): void {
    if (this.busy()) return;
    this.useRecoveryCode.set(!this.useRecoveryCode());this.code.set('');
  }

  /**
   * Add a passkey: the password and a current code (or, with Passkey required on, a passkey) get creation options;
   * the browser makes the passkey; the API verifies and stores it under the given name.
   */
  async add(): Promise<void> {
    const name = this.name().trim();
    if (!name || name.length > 64) { this.error.set('Give the passkey a name of up to 64 characters, such as Work laptop.');return; }
    const password = this.takePassword();
    if (password === null) return;
    const required = this.listing()?.required === true;
    const typed = this.code();this.code.set('');
    const code = required ? null : normalizedCode(typed);
    if (!required && !code) { this.error.set('Enter the 6-digit code from your authenticator app.');return; }
    await this.run(async attempt => {
      const proof = required ? await this.stepUp('add', attempt) : { code: code as string };
      if (!proof) return;
      const answer = await this.post<{ options: unknown }>('/options', { password, ...proof });
      if (attempt !== this.attempt) return;
      const created = await this.passkeys.create(answer.options, this.destroyRef);
      if (attempt !== this.attempt) return;
      if (created.outcome !== 'done') { this.ceremonyFailed(created, 'The passkey was not added.');return; }
      await this.post('', { name, credential: created.credential });
      if (attempt !== this.attempt) return;
      this.finish(`Passkey “${name}” added. Next time you sign in, you can use it instead of a code.`);
    }, 'Account password verification failed, or the code was not accepted. Try again.');
  }

  async rename(): Promise<void> {
    const passkey = this.selected();
    const name = this.name().trim();
    if (!passkey || this.busy()) return;
    if (!name || name.length > 64) { this.error.set('Give the passkey a name of up to 64 characters.');return; }
    await this.run(async attempt => {
      await this.post(`/${encodeURIComponent(passkey.id)}/rename`, { name });
      if (attempt === this.attempt) this.finish('Passkey renamed.', false);
    }, 'The passkey could not be renamed. Try again.');
  }

  async remove(): Promise<void> {
    const passkey = this.selected();
    const password = this.takePassword();
    if (!passkey || password === null) return;
    await this.run(async attempt => {
      await this.post(`/${encodeURIComponent(passkey.id)}/remove`, { password });
      if (attempt === this.attempt) this.finish(`Passkey “${passkey.name}” removed. Also remove it from your device or password manager if you no longer use it.`);
    }, 'Account password verification failed. Try again.');
  }

  /** Passkey required on: the password and a passkey. Every other session signs out (ADR-0034 §5). */
  async requireOn(): Promise<void> {
    const password = this.takePassword();
    if (password === null) return;
    await this.run(async attempt => {
      const proof = await this.stepUp('required', attempt);
      if (!proof) return;
      await this.post('/required', { required: true, password, ...proof });
      this.runTokens.load();
      if (attempt === this.attempt) this.finish('Passkey required is on. Authenticator codes no longer sign in, and your other sessions were signed out.');
    }, 'Account password verification failed, or the passkey was not accepted. Try again.');
  }

  /** Passkey required off: the password and a passkey, or a recovery code when every passkey is lost. */
  async requireOff(): Promise<void> {
    const password = this.takePassword();
    if (password === null) return;
    const recovery = this.useRecoveryCode() || !this.supported;
    const typed = this.code();this.code.set('');
    if (recovery && !normalizedRecoveryCode(typed)) { this.error.set('Enter one of your recovery codes.');return; }
    await this.run(async attempt => {
      const proof = recovery ? { recoveryCode: typed.trim() } : await this.stepUp('required', attempt);
      if (!proof) return;
      await this.post('/required', { required: false, password, ...proof });
      if (attempt === this.attempt) this.finish('Passkey required is off. Codes from your authenticator app work again.');
    }, recovery ? 'The password or recovery code was not accepted. Try again.' : 'Account password verification failed, or the passkey was not accepted. Try again.');
  }

  lastUsed(passkey: PasskeySummary): string {
    if (!passkey.lastUsedAt) return 'Not used yet';
    return `Last used ${this.date(passkey.lastUsedAt)}`;
  }

  date(value: string): string {
    const parsed = new Date(value);
    return Number.isNaN(parsed.getTime()) ? '' : parsed.toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' });
  }

  /** A passkey from this session's check for one step, or null after telling the owner why not. */
  private async stepUp(purpose: 'add' | 'required', attempt: number): Promise<{ passkey: string } | null> {
    const check = await this.browserSessions.passkeyCheck(purpose);
    if (attempt !== this.attempt) return null;
    if (check.outcome !== 'ready') {
      this.error.set(checkRefusal(check, this.browserSessions, 'Add a passkey first.'));
      return null;
    }
    const passkey = await this.passkeys.get(check.options, this.destroyRef);
    if (attempt !== this.attempt) return null;
    if (passkey.outcome !== 'done') { this.ceremonyFailed(passkey, 'Nothing was changed.');return null; }
    return { passkey: passkey.credential };
  }

  private ceremonyFailed(outcome: PasskeyOutcome, nothingDone: string): void {
    this.error.set(outcome.outcome === 'cancelled' ? `${nothingDone} The browser's passkey prompt was closed.`
      : outcome.outcome === 'unsupported' ? PASSKEY_UNSUPPORTED
      : `${nothingDone} The browser could not use a passkey here.`);
  }

  private async run(work: (attempt: number) => Promise<void>, refused: string): Promise<void> {
    if (this.busy() || !this.current()) return;
    const attempt = ++this.attempt;
    this.busy.set(true);this.error.set('');this.notice.set('');
    try {
      await work(attempt);
    } catch (failure) {
      if (attempt === this.attempt && this.current()) this.error.set(this.message(failure, refused));
    } finally {
      if (attempt === this.attempt) this.busy.set(false);
    }
  }

  private finish(notice: string, statusChanged = true): void {
    this.clearTyped();this.selected.set(null);this.stage.set('list');this.notice.set(notice);
    void this.load();
    if (statusChanged) this.changed.emit();
  }

  private post<T = unknown>(path: string, body: object): Promise<T> {
    return firstValueFrom(this.http.post<T>(`${this.url}${path}`, body, { headers: this.auth.authHeaders() }).pipe(timeout(20000)));
  }

  private takePassword(): string | null {
    const password = this.password();this.password.set('');this.error.set('');this.notice.set('');
    if (this.busy() || !this.current()) return null;
    if (!password || password.length > 32768) { this.error.set('Enter your current account password.');return null; }
    return password;
  }

  private suggestedName(): string {
    const count = this.listing()?.passkeys.length ?? 0;
    return count === 0 ? 'My passkey' : `Passkey ${count + 1}`;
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
      case 'SECOND_FACTOR_PASSKEY_REQUIRED': return 'Passkey required is on, so use a passkey for this step.';
      case 'PASSKEY_INVALID': return 'The passkey was not accepted. Try again.';
      case 'PASSKEY_LIMIT': return `You already have ${MAX_PASSKEYS} passkeys. Remove one before adding another.`;
      case 'PASSKEY_ALREADY_ADDED': return 'That passkey is already added to this account.';
      case 'PASSKEY_LAST_REQUIRED': return 'Turn off Passkey required before removing your last passkey.';
      case 'PASSKEY_NOT_FOUND': this.selected.set(null);this.stage.set('list');void this.load();return 'That passkey is no longer on this account.';
      case 'PASSKEY_UNAVAILABLE': return 'Passkeys are not available on this Keynest server.';
      case 'SECOND_FACTOR_NOT_ON': return 'Turn on two-step sign-in first.';
      case 'SECOND_FACTOR_INVALID_REQUEST': return 'Check what you entered and try again.';
      case 'SECOND_FACTOR_CODE_INVALID': return refused;
      case 'SECOND_FACTOR_CODES_CLOSED': return 'Too many wrong codes, so codes are not taken here for now. Sign out and sign in again with a new code, then try again.';
    }
    if (status === 429) return 'Too many attempts. Wait a minute and try again.';
    if (status === 503) return 'Password operations are busy. Wait a moment and try again.';
    if (status === 403) return refused;
    return status === 0 ? 'Could not connect to Manager. Check API health and try again.' : 'The request did not complete. Try again.';
  }

  private current(): boolean { return !!this.session && this.auth.token() === this.session; }

  private clearTyped(): void {
    this.password.set('');this.code.set('');this.useRecoveryCode.set(false);this.name.set('');
  }
}
