import { Component, DestroyRef, effect, inject, model, output, signal, untracked } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { Subscription, timeout } from 'rxjs';
import { API_BASE_URL } from '../injectionTokens';
import { InlineErrorComponent } from '../pages/inline-error.component';
import { API_READY_SIGN_IN_AGAIN, API_STARTING_WAIT, API_STILL_STARTING, ApiStarting, apiStarting, untilApiReady } from './api-wake';
import { AuthService } from './auth.service';
import { BROWSER_SESSION_UNAVAILABLE, BROWSER_SESSION_UNSUPPORTED, BROWSER_SESSIONS_OFF, BrowserSessionService } from './browser-session.service';

export type AuthMode = 'signin' | 'signup';
type AuthResponse = { userId: string; email: string; token: string; expiresAt: string };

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
  /** Browser-cookie builds (#413): sign-in uses the cookie session; signup is not available there yet. */
  readonly browserCookie = this.browserSessions.enabled;
  readonly browserUnsupported = this.browserCookie && !this.browserSessions.supported();
  readonly unsupportedMessage = BROWSER_SESSION_UNSUPPORTED;
  readonly unavailableMessage = BROWSER_SESSION_UNAVAILABLE;
  private request?: Subscription;
  private attempt = 0;
  private requestToken = '';
  readonly mode = model<AuthMode>('signin');
  readonly authenticated = output<void>();
  readonly email = signal('');
  readonly password = signal('');
  readonly pending = signal(false);
  readonly error = signal('');
  readonly notice = signal('');
  /** The API answered with a host's "starting" page; the form waits for it before signing in (#467). */
  readonly waiting = signal(false);
  readonly startingWait = API_STARTING_WAIT;

  constructor() {
    effect(() => {
      this.mode();
      untracked(() => this.resetAttempt());
    });
    effect(() => {
      const token = this.auth.token();
      // A browser-cookie sign-in sets the session itself; its attempt counter drops late answers instead.
      if (!this.browserCookie && this.pending() && token !== this.requestToken) untracked(() => this.cancel());
    });
    inject(DestroyRef).onDestroy(() => this.cancel());
  }

  submit(): void {
    if (this.pending()) return;
    this.error.set('');this.notice.set('');
    const email = this.email().trim();
    if (!email || email.length > 320 || email.lastIndexOf('@') < 1 || email.endsWith('@') || /[\r\n\0]/.test(email)) {
      this.error.set('Enter a valid email address, such as name@example.com.');return;
    }
    if (this.mode() === 'signup') {
      if (this.browserCookie) { this.error.set(BROWSER_SESSION_UNAVAILABLE);return; }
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
      this.error.set(result.outcome === 'unsupported' ? BROWSER_SESSION_UNSUPPORTED
        : result.outcome === 'off' ? BROWSER_SESSIONS_OFF
        : result.outcome === 'unknown'
          ? 'Manager did not answer, so the sign-in result is unknown. It will not be retried automatically. Reload this page to check whether you are signed in.'
          : result.status === 403 ? 'Manager refused this browser request. Reload this page and sign in again from the configured Keynest address.'
          : result.status === 409 ? 'This browser is already signed in from another tab. Reload this page.'
          : signInError(result.status));
    });
  }

  private requestSignup(email: string): void {
    this.password.set('');this.pending.set(true);
    const attempt = ++this.attempt;this.requestToken = this.auth.token();
    this.request = this.http.post(`${this.api}/auth/registrations/request`, { email }).pipe(timeout(20000)).subscribe({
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
  }
}

function signInError(status: number): string {
  return status === 401 ? 'The email address or Keynest password is incorrect.'
    : status === 400 ? 'Check the email address and Keynest password requirements.'
    : status === 429 ? 'Too many attempts. Wait a minute and try again.'
    : status === 503 ? 'Password operations are busy. Wait a moment and try again.'
    : 'Could not connect to Manager. Check API health and try again.';
}
