import { Injectable, computed, inject, signal } from '@angular/core';
import { HttpHeaders } from '@angular/common/http';
import { SESSION_TRANSPORT } from '../injectionTokens';

/** Request header carrying the in-memory CSRF presentation of a browser cookie session (#413). */
export const BROWSER_CSRF_HEADER = 'X-Keynest-CSRF';

@Injectable({ providedIn: 'root' })
export class AuthService {
  private readonly storageKey = 'keynest.token';
  readonly transport = inject(SESSION_TRANSPORT);
  readonly browserCookie = this.transport === 'browser-cookie';
  /**
   * Session identity used to drop stale responses. In bearer mode this is the bearer token. In browser-cookie mode it is
   * a random in-memory marker for the current tab's view of the session: never sent, stored or derived from a credential.
   */
  readonly token = signal(this.restoreToken());
  /** Signed-in display email (not the login form field). */
  readonly email = signal(this.token() ? 'session' : '');
  readonly signedIn = computed(() => this.token().length > 0);
  /** Browser-cookie mode: whether the server reports the signed-in owner's mailbox as verified (null = unknown). */
  readonly emailVerified = signal<boolean | null>(null);
  /** Masked CSRF presentation for the cookie session; memory only, cleared with the session. */
  private csrf = '';

  setSession(token: string, email: string): void {
    if (this.browserCookie) throw new Error('Bearer sessions are not used in browser-cookie mode');
    this.token.set(token);
    this.email.set(email);
    sessionStorage.setItem(this.storageKey, token);
    localStorage.removeItem(this.storageKey);
  }

  /** Browser-cookie mode only: the HttpOnly cookie is the credential; the tab keeps identity and CSRF in memory. */
  setBrowserSession(email: string, csrf: string, emailVerified?: boolean): void {
    if (!this.browserCookie) throw new Error('Browser sessions are not enabled in this build');
    this.csrf = csrf;
    this.email.set(email);
    this.emailVerified.set(typeof emailVerified === 'boolean' ? emailVerified : null);
    this.token.set(`browser-session:${crypto.randomUUID()}`);
  }

  /**
   * Browser-cookie mode: the server presented the session this tab already shows (same email), so only the CSRF value
   * is replaced and the marker is kept; pages do not treat a re-check as a session change.
   */
  refreshBrowserSession(email: string, csrf: string, emailVerified?: boolean): void {
    if (this.signedIn() && this.email() === email && this.csrf) {
      this.csrf = csrf;
      if (typeof emailVerified === 'boolean') this.emailVerified.set(emailVerified);
    } else this.setBrowserSession(email, csrf, emailVerified);
  }

  clearSession(): void {
    this.csrf = '';
    this.emailVerified.set(null);
    this.token.set('');
    this.email.set('');
    sessionStorage.removeItem(this.storageKey);
    localStorage.removeItem(this.storageKey);
  }

  authHeaders(): HttpHeaders {
    if (this.browserCookie) return this.csrf ? new HttpHeaders({ [BROWSER_CSRF_HEADER]: this.csrf }) : new HttpHeaders();
    return new HttpHeaders({ Authorization: `Bearer ${this.token()}` });
  }

  private restoreToken(): string {
    if (this.browserCookie) {
      // Switching to browser-cookie mode discards any bearer kept by an earlier build of this Web origin.
      sessionStorage.removeItem(this.storageKey);
      localStorage.removeItem(this.storageKey);
      return '';
    }
    const token = sessionStorage.getItem(this.storageKey) ?? '';
    // Raw-token database sessions from earlier versions are invalid after #71.
    localStorage.removeItem(this.storageKey);
    return token;
  }
}
