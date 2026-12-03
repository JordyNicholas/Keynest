import { Injectable, OnDestroy, inject } from '@angular/core';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { firstValueFrom, timeout } from 'rxjs';
import { API_BASE_URL } from '../injectionTokens';
import { AuthService, BROWSER_CSRF_HEADER } from './auth.service';

/** Fixed cross-tab notices; they carry no identity, CSRF value or credential. */
export const BROWSER_SESSION_CHANNEL = 'keynest.browser-session';
export const BROWSER_SESSION_LOCK = 'keynest.browser-session';
type Notice = 'signed-in' | 'signed-out';

/** Message for a feature whose API route does not accept browser-session authority yet (#413). */
export const BROWSER_SESSION_UNAVAILABLE = 'Not available in browser-session mode yet.';

/** Shown when this browser cannot serialize session changes across tabs. Sign-in is refused rather than risked. */
export const BROWSER_SESSION_UNSUPPORTED =
  'This browser cannot coordinate Keynest sign-in across tabs (Web Locks are unavailable). Use a current version of '
  + 'Chrome, Edge, Firefox or Safari, or ask your administrator for the standard sign-in build.';

/** Result of a sign-in attempt. `unknown`: no answer arrived; the result is never retried automatically. */
export type BrowserSignIn = { outcome: 'signed-in' } | { outcome: 'refused'; status: number }
  | { outcome: 'unknown' } | { outcome: 'unsupported' };

interface Presentation { authenticated: boolean; email?: string; csrf: string }

/**
 * Browser-cookie session lifecycle for builds made with KEYNEST_SESSION_TRANSPORT=browser-cookie (#413 slice 4).
 *
 * - The HttpOnly cookie is the credential. The tab keeps only identity and the masked CSRF value in memory.
 * - Discovery, sign-in and sign-out hold one exclusive Web Lock, so tabs never interleave lifecycle requests.
 * - Changes are announced on a BroadcastChannel with fixed notices. Other tabs drop their state and rediscover.
 * - Uncertain results (timeouts, lost connections) clear local state and are never repeated automatically.
 */
@Injectable({ providedIn: 'root' })
export class BrowserSessionService implements OnDestroy {
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly auth = inject(AuthService);
  readonly enabled = this.auth.browserCookie;
  private discovery?: Promise<boolean>;
  private readonly channel = this.enabled && typeof BroadcastChannel === 'function'
    ? new BroadcastChannel(BROWSER_SESSION_CHANNEL) : undefined;

  constructor() {
    if (this.channel) this.channel.onmessage = ({ data }) => this.notice(data);
  }

  ngOnDestroy(): void { this.channel?.close(); }

  /** Web Locks are required; BroadcastChannel only speeds up invalidation, discovery remains authoritative. */
  supported(): boolean {
    return typeof navigator !== 'undefined' && typeof navigator.locks?.request === 'function';
  }

  /** Reconcile this tab with the server through the admitted bootstrap POST. Concurrent callers share one attempt. */
  discover(): Promise<boolean> {
    if (!this.enabled || !this.supported()) return Promise.resolve(false);
    if (this.auth.signedIn()) return Promise.resolve(true);
    this.discovery ??= this.locked(async () => {
      if (this.auth.signedIn()) return true;
      try {
        const presentation = await this.bootstrap();
        if (!presentation.authenticated) return false;
        this.auth.setBrowserSession(presentation.email ?? '', presentation.csrf);
        return true;
      } catch {
        return false;
      }
    }).finally(() => { this.discovery = undefined; });
    return this.discovery;
  }

  signIn(email: string, password: string): Promise<BrowserSignIn> {
    if (!this.enabled || !this.supported()) return Promise.resolve({ outcome: 'unsupported' });
    return this.locked(async (): Promise<BrowserSignIn> => {
      let csrf: string;
      try {
        const presentation = await this.bootstrap();
        if (presentation.authenticated) {
          // Another tab already signed in; adopt that session rather than requesting a second one (409).
          this.auth.setBrowserSession(presentation.email ?? '', presentation.csrf);
          return { outcome: 'signed-in' };
        }
        csrf = presentation.csrf;
      } catch (failure) {
        return this.failed(failure);
      }
      try {
        const body = await firstValueFrom(this.http.post<Presentation>(`${this.api}/browser/login`, { email, password },
          { headers: this.control(csrf) }).pipe(timeout(20000)));
        this.auth.setBrowserSession(body.email ?? email, body.csrf);
        this.announce('signed-in');
        return { outcome: 'signed-in' };
      } catch (failure) {
        return this.failed(failure);
      }
    });
  }

  /** Revoke this browser's session. Local state is cleared whatever the answer; nothing is retried. */
  async signOut(): Promise<void> {
    if (!this.enabled) return;
    const session = this.auth.token();
    if (!session) return;
    const headers = this.control(undefined).set(BROWSER_CSRF_HEADER, this.auth.authHeaders().get(BROWSER_CSRF_HEADER) ?? '');
    const revoke = async () => {
      try {
        await firstValueFrom(this.http.post(`${this.api}/browser/logout`, {}, { headers }).pipe(timeout(5000)));
      } catch {
        // 401 (already gone), 403 or no answer: the tab still drops its view of the session.
      }
      if (this.auth.token() === session) this.auth.clearSession();
      this.announce('signed-out');
    };
    if (this.supported()) await this.locked(revoke);
    else await revoke();
  }

  private bootstrap(): Promise<Presentation> {
    return firstValueFrom(this.http.post<Presentation>(`${this.api}/browser/bootstrap`, {},
      { headers: this.control(undefined) }).pipe(timeout(20000)));
  }

  private control(csrf: string | undefined): HttpHeaders {
    const headers = new HttpHeaders({ 'X-Keynest-Browser': '1' });
    return csrf ? headers.set(BROWSER_CSRF_HEADER, csrf) : headers;
  }

  private failed(failure: unknown): BrowserSignIn {
    const status = (failure as { status?: unknown } | null)?.status;
    if (typeof status === 'number' && status > 0) return { outcome: 'refused', status };
    // No answer: the server may have signed in. Drop local state and let explicit discovery reconcile.
    this.auth.clearSession();
    return { outcome: 'unknown' };
  }

  private locked<T>(work: () => Promise<T>): Promise<T> {
    return navigator.locks.request(BROWSER_SESSION_LOCK, { mode: 'exclusive' }, work) as Promise<T>;
  }

  private announce(notice: Notice): void {
    try { this.channel?.postMessage(notice); } catch { /* Discovery remains authoritative. */ }
  }

  private notice(data: unknown): void {
    if (data !== 'signed-in' && data !== 'signed-out') return;
    // Another tab changed the session: this tab's CSRF value is no longer trustworthy.
    this.auth.clearSession();
  }
}
