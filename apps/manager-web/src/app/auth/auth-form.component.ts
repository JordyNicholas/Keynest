import { Component, DestroyRef, ElementRef, Injector, afterNextRender, effect, inject, input, model, output, signal, untracked, viewChild } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { Subscription, timeout } from 'rxjs';
import { API_BASE_URL } from '../injectionTokens';
import { InlineErrorComponent } from '../pages/inline-error.component';
import { anonymousRequest } from './anonymous-request';
import { API_READY_SIGN_IN_AGAIN, API_STARTING_WAIT, API_STILL_STARTING, ApiStarting, apiStarting, untilApiReady } from './api-wake';
import { AuthService } from './auth.service';
import { BROWSER_SESSION_UNSUPPORTED, BROWSER_SESSIONS_OFF, BrowserCodeStep, BrowserSessionService } from './browser-session.service';
import { SECOND_FACTOR_ATTEMPTS, SecondFactorProof, SecondFactorStep, isSecondFactorAnswer, normalizedCode, normalizedRecoveryCode, secondFactorStep } from './second-factor';
import { PASSKEY_REQUIRED_UNSUPPORTED, PASSKEY_UNSUPPORTED, Passkeys } from './passkey';

export type AuthMode = 'signin' | 'signup';
type SessionResponse = { userId: string; email: string; token: string; expiresAt: string };
type AuthResponse = SessionResponse | { secondFactorRequired: true; challenge: string; expiresAt: string };

/** Shown when a cookie build is served without HTTPS (ADR-0033 §1). */
export const INSECURE_PAGE = 'This page must be served over HTTPS. Ask whoever runs your Keynest to serve it at an https:// address.';

/** ADR-0033 §1: a cookie build served over plain HTTP (other than this machine) cannot keep a Secure cookie. */
export function insecurePage(browserCookie: boolean, page: Pick<Location, 'protocol' | 'hostname'>): boolean {
  return browserCookie && page.protocol !== 'https:' && !['localhost', '127.0.0.1', '[::1]'].includes(page.hostname);
}

@Component({
  selector: 'kn-auth-form',
  imports: [FormsModule, MatButtonModule, InlineErrorComponent],
  templateUrl: './auth-form.component.html',
  styleUrls: ['../pages/page-shared.css', './auth-form.component.css'],
})
export class AuthFormComponent {
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly auth = inject(AuthService);
  private readonly browserSessions = inject(BrowserSessionService);
  private readonly passkeys = inject(Passkeys);
  private readonly destroyRef = inject(DestroyRef);
  /** Browser-cookie builds (#413): sign-in uses the cookie session; signup sends no credentials at all. */
  readonly browserCookie = this.browserSessions.enabled;
  readonly insecureMessage = INSECURE_PAGE;
  readonly insecure = insecurePage(this.browserCookie, location);
  readonly browserUnsupported = this.browserCookie && !this.browserSessions.supported();
  readonly unsupportedMessage = BROWSER_SESSION_UNSUPPORTED;
  private request?: Subscription;
  private attempt = 0;
  private requestToken = '';
  readonly mode = model<AuthMode>('signin');
  /** Off where the page exists only to finish a sign-in, such as approving an agent. */
  readonly offerSignup = input(true);
  readonly authenticated = output<void>();
  readonly email = signal('');
  readonly password = signal('');
  readonly pending = signal(false);
  readonly error = signal('');
  readonly notice = signal('');
  /** The API answered with a host's "starting" page; the form waits for it before signing in (#467). */
  readonly waiting = signal(false);
  readonly startingWait = API_STARTING_WAIT;
  /** ADR-0029 §7: after a correct password, an owner with two-step sign-in on enters a code here. */
  readonly step = signal<'password' | 'code'>('password');
  readonly useRecoveryCode = signal(false);
  readonly code = signal('');
  /** ADR-0034 §7: a browser sign-in of an owner with a passkey offers it first; its options work once. */
  readonly passkeyOffered = signal(false);
  /** ADR-0034 §1: Passkey required is on, so the code field is not offered; a recovery code still is. */
  readonly passkeyRequired = signal(false);
  /** Bearer builds keep the challenge here; browser builds keep it in the session service. Memory only. */
  private bearerStep?: SecondFactorStep;
  private readonly injector = inject(Injector);
  private readonly codeInput = viewChild<ElementRef<HTMLInputElement>>('codeInput');
  private readonly passkeyButton = viewChild<ElementRef<HTMLButtonElement>>('passkeyButton');
  private codeExpiresAt = 0;
  private wrongCodes = 0;

  constructor() {
    effect(() => {
      this.mode();
      untracked(() => this.resetAttempt());
    });
    effect(() => {
      const token = this.auth.token();
      // A browser-cookie sign-in sets the session itself; its attempt counter drops late answers instead.
      if ((!this.browserCookie || this.mode() === 'signup') && this.pending() && token !== this.requestToken) untracked(() => this.cancel());
    });
    this.destroyRef.onDestroy(() => this.cancel());
  }

  submit(): void {
    if (this.pending()) return;
    if (this.insecure) { this.error.set(INSECURE_PAGE);return; }
    if (this.step() === 'code') { this.submitCode();return; }
    this.error.set('');this.notice.set('');
    const email = this.email().trim();
    if (!email || email.length > 320 || email.lastIndexOf('@') < 1 || email.endsWith('@') || /[\r\n\0]/.test(email)) {
      this.error.set('Enter a valid email address, such as name@example.com.');return;
    }
    if (this.mode() === 'signup') {
      if (this.browserUnsupported) { this.error.set(BROWSER_SESSION_UNSUPPORTED);return; }
      this.requestSignup(email);return;
    }
    if (!this.password()) { this.error.set('Enter your Keynest password.');return; }
    if (this.browserCookie) { this.browserSignIn(email);return; }
    const attempt = ++this.attempt;
    this.requestToken = this.auth.token();
    this.pending.set(true);
    this.bearerSignIn(email, this.password(), attempt, false);
  }

  /**
   * Bearer sign-in. When a host answered in the API's place (`not-reached`), it waits for the API and sends the request
   * once more; when a gateway gave up (`maybe-reached`), it waits but leaves the next attempt to the owner (#467).
   */
  private bearerSignIn(email: string, password: string, attempt: number, resent: boolean): void {
    this.request = this.http.post<AuthResponse>(`${this.api}/auth/login`, { email, password }).pipe(timeout(20000)).subscribe({
      next: (body) => {
        if (attempt !== this.attempt || this.auth.token() !== this.requestToken) return;
        this.pending.set(false);this.password.set('');this.error.set('');
        if (isSecondFactorAnswer(body)) {
          this.bearerStep = secondFactorStep(body);
          this.enterCodeStep(this.bearerStep.expiresAt);
          return;
        }
        this.auth.setSession(body.token, body.email);
        this.authenticated.emit();
      },
      error: (failure: unknown) => {
        if (attempt !== this.attempt || this.auth.token() !== this.requestToken) return;
        const starting = apiStarting(failure);
        if (starting) {
          this.afterApiStarts(attempt, starting, resent,
            () => this.bearerSignIn(email, password, attempt, true),
            () => this.auth.token() === this.requestToken);
          return;
        }
        this.pending.set(false);
        this.error.set(signInError(failure instanceof HttpErrorResponse ? failure.status : 0));
      },
    });
  }

  /**
   * Waits for the API to answer its health check, then either sends the sign-in once more (only when the first one
   * never reached the API and has not been sent again yet) or asks the owner to sign in again. Bounded by
   * {@link untilApiReady}; cancel, mode change and destruction unsubscribe it.
   */
  private afterApiStarts(attempt: number, starting: ApiStarting, resent: boolean, resend: () => void, current: () => boolean): void {
    if (resent) { this.finishWaiting(API_STILL_STARTING);return; }
    this.waiting.set(true);
    this.request = untilApiReady(this.http, this.api).subscribe(ready => {
      if (attempt !== this.attempt || !current()) return;
      if (!ready) { this.finishWaiting(API_STILL_STARTING);return; }
      if (starting === 'not-reached') { this.waiting.set(false);resend();return; }
      this.finishWaiting(API_READY_SIGN_IN_AGAIN);
    });
  }

  private finishWaiting(message: string): void {
    this.waiting.set(false);this.pending.set(false);this.error.set(message);
  }

  private browserSignIn(email: string): void {
    if (this.browserUnsupported) { this.password.set('');this.error.set(BROWSER_SESSION_UNSUPPORTED);return; }
    const attempt = ++this.attempt;
    const password = this.password();
    this.password.set('');
    this.pending.set(true);
    this.browserAttempt(email, password, attempt, false);
  }

  private browserAttempt(email: string, password: string, attempt: number, resent: boolean): void {
    void this.browserSessions.signIn(email, password).then(result => {
      if (attempt !== this.attempt) return;
      if (result.outcome === 'starting') {
        this.afterApiStarts(attempt, result.starting, resent, () => this.browserAttempt(email, password, attempt, true), () => true);
        return;
      }
      this.pending.set(false);
      if (result.outcome === 'signed-in') { this.error.set('');this.authenticated.emit();return; }
      if (result.outcome === 'code-needed') {
        this.error.set('');this.enterCodeStep(result.expiresAt, result.passkey, result.passkeyRequired);return;
      }
      this.error.set(result.outcome === 'unsupported' ? BROWSER_SESSION_UNSUPPORTED
        : result.outcome === 'off' ? BROWSER_SESSIONS_OFF
        : result.outcome === 'unknown'
          ? 'Manager did not answer, so the sign-in result is unknown. It will not be retried automatically. Reload this page to check whether you are signed in.'
          : result.status === 403 ? 'Manager refused this browser request. Reload this page and sign in again from the configured Keynest address.'
          : result.status === 409 ? 'This browser is already signed in from another tab. Reload this page.'
          : signInError(result.status));
    });
  }

  private enterCodeStep(expiresAt: number, passkey = false, passkeyRequired = false): void {
    this.code.set('');this.wrongCodes = 0;
    this.passkeyOffered.set(passkey);this.passkeyRequired.set(passkeyRequired);
    // With Passkey required on and no passkey to offer (none usable here), only a recovery code is left.
    this.useRecoveryCode.set(passkeyRequired && !passkey);
    this.codeExpiresAt = expiresAt;
    this.step.set('code');
    afterNextRender(() => (this.passkeyOffered() ? this.passkeyButton() : this.codeInput())?.nativeElement.focus(),
      { injector: this.injector });
  }

  /** Whether the code (or recovery code) field shows: always, unless Passkey required leaves only the passkey. */
  codeFieldShown(): boolean {
    return !this.passkeyRequired() || this.useRecoveryCode();
  }

  /**
   * ADR-0034 §7: finish the browser sign-in with a passkey. Closing the browser's prompt sends nothing; a passkey the
   * server refuses spent this step's passkey options, so the code or a recovery code finishes it.
   */
  async usePasskey(): Promise<void> {
    if (this.pending() || !this.browserCookie) return;
    const options = this.browserSessions.codeStepPasskey();
    if (!options) { this.passkeyOffered.set(false);return; }
    if (Date.now() >= this.codeExpiresAt) { this.startOver('This sign-in step expired. Sign in again.');return; }
    this.error.set('');
    const attempt = ++this.attempt;
    this.pending.set(true);
    const passkey = await this.passkeys.get(options, this.destroyRef);
    if (attempt !== this.attempt) return;
    if (passkey.outcome !== 'done') {
      this.pending.set(false);
      if (passkey.outcome === 'cancelled') { this.error.set('The passkey was not used. Try again, or use another way to sign in.');return; }
      // The server spent nothing, so a passing failure keeps the option; a browser without passkeys drops it.
      if (passkey.outcome === 'unsupported') { this.browserSessions.spendCodeStepPasskey();this.passkeyOffered.set(false); }
      this.error.set(passkey.outcome === 'unsupported' ? (this.passkeyRequired() ? PASSKEY_REQUIRED_UNSUPPORTED : PASSKEY_UNSUPPORTED)
        : 'The browser could not use a passkey here. Try again, or use another way to sign in.');
      return;
    }
    const result = await this.browserSessions.completeSignIn({ passkey: passkey.credential });
    if (attempt !== this.attempt) return;
    if (result.outcome === 'retry' && result.status === 401) {
      this.browserSessions.spendCodeStepPasskey();this.passkeyOffered.set(false);
      this.afterCodeRefused(401, true, true);
      return;
    }
    this.afterBrowserCode(result);
  }

  /** Switch between the authenticator code and a recovery code; the typed value is dropped. */
  toggleRecoveryCode(): void {
    if (this.pending()) return;
    this.useRecoveryCode.set(!this.useRecoveryCode());this.code.set('');this.error.set('');
    afterNextRender(() => this.codeInput()?.nativeElement.focus(), { injector: this.injector });
  }

  /** Leave the code step and sign in again from the password; nothing is sent. */
  startOver(message = ''): void {
    this.resetAttempt();
    if (message) this.error.set(message);
  }

  private submitCode(): void {
    this.error.set('');
    if (Date.now() >= this.codeExpiresAt) { this.startOver('This sign-in step expired. Sign in again.');return; }
    const typed = this.code();
    const proof: SecondFactorProof | null = this.useRecoveryCode()
      ? (normalizedRecoveryCode(typed) ? { recoveryCode: typed.trim() } : null)
      : (normalizedCode(typed) ? { code: normalizedCode(typed) as string } : null);
    if (!proof) {
      this.error.set(this.useRecoveryCode() ? 'Enter one of your recovery codes, such as ABCD-EFGH-JKMN-PQRS.'
        : 'Enter the 6-digit code from your authenticator app.');
      return;
    }
    const attempt = ++this.attempt;
    this.pending.set(true);
    if (this.browserCookie) {
      void this.browserSessions.completeSignIn(proof).then(result => {
        if (attempt === this.attempt) this.afterBrowserCode(result);
      });
      return;
    }
    const step = this.bearerStep;
    if (!step) { this.startOver('This sign-in step expired. Sign in again.');return; }
    this.requestToken = this.auth.token();
    this.request = this.http.post<SessionResponse>(`${this.api}/auth/login/second-factor`, { challenge: step.challenge, ...proof })
      .pipe(timeout(20000)).subscribe({
        next: (body) => {
          if (attempt !== this.attempt || this.auth.token() !== this.requestToken) return;
          this.bearerStep = undefined;
          this.resetAttempt();
          this.auth.setSession(body.token, body.email);
          this.authenticated.emit();
        },
        error: (failure: unknown) => {
          if (attempt !== this.attempt || this.auth.token() !== this.requestToken) return;
          const status = failure instanceof HttpErrorResponse ? failure.status : 0;
          // No answer: the code may have been accepted and the challenge used up, so a retry could only fail.
          if (status === 0) { this.startOver('Manager did not answer, so this sign-in step ended. Sign in again with your password.');return; }
          this.afterCodeRefused(status, status === 401 || status === 429 || status === 503);
        },
      });
  }

  private afterBrowserCode(result: BrowserCodeStep): void {
    this.pending.set(false);
    if (result.outcome === 'signed-in') { this.resetAttempt();this.authenticated.emit();return; }
    if (result.outcome === 'unknown') {
      this.startOver('Manager did not answer, so the sign-in result is unknown. It will not be retried automatically. Reload this page to check whether you are signed in.');
      return;
    }
    if (result.outcome === 'unsupported') { this.startOver(BROWSER_SESSION_UNSUPPORTED);return; }
    this.afterCodeRefused(result.status, result.outcome === 'retry');
  }

  private afterCodeRefused(status: number, sameStep: boolean, passkey = false): void {
    this.pending.set(false);this.code.set('');
    if (status === 401) this.wrongCodes++;
    if (!sameStep || this.wrongCodes >= SECOND_FACTOR_ATTEMPTS) {
      this.startOver(this.wrongCodes >= SECOND_FACTOR_ATTEMPTS ? 'Too many wrong codes. Sign in again with your password.'
        : 'This sign-in step ended. Sign in again with your password.');
      return;
    }
    this.error.set(status === 401 && passkey
      ? (this.passkeyRequired() ? 'That passkey was not accepted. Use a recovery code, or start over to try the passkey again.'
        : 'That passkey was not accepted. Use your authenticator app or a recovery code, or start over to try the passkey again.')
      : status === 401 && this.passkeyRequired() && !this.useRecoveryCode()
      ? 'This account accepts a passkey or a recovery code, not an authenticator code.'
      : status === 401
      ? (this.useRecoveryCode() ? 'That recovery code was not accepted. Check it and try again, or use your authenticator app.'
        : 'That code was not accepted. Enter the current code from your authenticator app.')
      : signInError(status));
  }

  private requestSignup(email: string): void {
    this.password.set('');this.pending.set(true);
    const attempt = ++this.attempt;this.requestToken = this.auth.token();
    this.request = this.http.post(`${this.api}/auth/registrations/request`, { email }, anonymousRequest(this.browserCookie)).pipe(timeout(20000)).subscribe({
      next: () => {
        if (attempt !== this.attempt || this.auth.token() !== this.requestToken) return;
        this.pending.set(false);this.email.set('');
        this.notice.set('If this address can be used, a verification link will arrive. Check your inbox or try again later. You will choose a password after opening the link.');
      },
      error: ({ status }) => {
        if (attempt !== this.attempt || this.auth.token() !== this.requestToken) return;
        this.pending.set(false);this.email.set('');
        this.error.set(status === 400 ? 'Use one supported email address, without a display name or address list.'
          : status === 429 ? 'Too many requests. Wait and explicitly request another link later.'
          : status === 503 ? 'Email verification is unavailable on this instance. Existing owners can still sign in.'
          : 'The request may have been accepted. Check your inbox before explicitly requesting another link. It will not be retried automatically.');
      },
    });
  }

  switchMode(): void {
    this.resetAttempt();
    this.mode.set(this.mode() === 'signin' ? 'signup' : 'signin');
  }

  cancel(): void {
    this.resetAttempt();this.email.set('');
  }

  private resetAttempt(): void {
    ++this.attempt;this.request?.unsubscribe();this.request = undefined;
    this.waiting.set(false);this.pending.set(false);this.password.set('');this.error.set('');this.notice.set('');
    this.bearerStep = undefined;this.codeExpiresAt = 0;this.wrongCodes = 0;
    this.code.set('');this.useRecoveryCode.set(false);this.step.set('password');
    this.passkeyOffered.set(false);this.passkeyRequired.set(false);
    if (this.browserCookie) this.browserSessions.cancelCodeStep();
  }
}

function signInError(status: number): string {
  return status === 401 ? 'The email address or Keynest password is incorrect.'
    : status === 400 ? 'Check the email address and Keynest password requirements.'
    : status === 429 ? 'Too many attempts. Wait a minute and try again.'
    : status === 503 ? 'Password operations are busy. Wait a moment and try again.'
    : 'Could not connect to Manager. Check API health and try again.';
}
