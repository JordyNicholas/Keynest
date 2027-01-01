import { Injectable, OnDestroy, inject } from '@angular/core';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { firstValueFrom, timeout } from 'rxjs';
import { API_BASE_URL } from '../injectionTokens';
import { ApiStarting, apiStarting } from './api-wake';
import { AuthService, BROWSER_CSRF_HEADER } from './auth.service';
import { SecondFactorProof, SecondFactorStep, isSecondFactorAnswer, secondFactorStep } from './second-factor';

/** Fixed cross-tab notices; they carry no identity, CSRF value or credential. */
export const BROWSER_SESSION_CHANNEL = 'keynest.browser-session';
export const BROWSER_SESSION_LOCK = 'keynest.browser-session';
type Notice = 'signed-in' | 'signed-out';

/** Message for a feature whose API route does not accept browser-session authority yet (#413). */
export const BROWSER_SESSION_UNAVAILABLE = 'Not available in browser-session mode yet.';
/**
 * Shown when the bootstrap is refused without a browser lifecycle code (`off`). The API answers a disabled browser route
 * like any unknown route (`401 authentication_required`, or a plain CORS `403` behind a TLS-terminating proxy), and an
 * enabled one opened from another address can get the same plain CORS `403`, so the message covers both. This
 * same-origin build defaults to browser sessions (D20); nothing falls back to bearer.
 */
export const BROWSER_SESSIONS_OFF = 'Keynest could not start a browser sign-in here. Open Keynest at its usual address. '
  + 'If you already are, browser sessions are turned off on this server: its operator can set KEYNEST_BROWSER_ORIGIN on '
  + 'the API, or rebuild this page with KEYNEST_SESSION_TRANSPORT=bearer.';

/** Shown when this browser cannot serialize session changes across tabs. Sign-in is refused rather than risked. */
export const BROWSER_SESSION_UNSUPPORTED =
  'This browser cannot coordinate Keynest sign-in across tabs (Web Locks are unavailable). Use a current version of '
  + 'Chrome, Edge, Firefox or Safari, or ask your administrator for the standard sign-in build.';

/**
 * Result of a sign-in attempt. `unknown`: no answer arrived; the result is never retried automatically.
 * `starting`: a host answered in the API's place (#467). A failed bootstrap never sent the password, so it is
 * `not-reached`; a host page in answer to the login itself is always `maybe-reached`, since the bootstrap had just
 * reached the API, and is never resent automatically.
 */
export type BrowserSignIn = { outcome: 'signed-in' } | { outcome: 'refused'; status: number }
  | { outcome: 'unknown' } | { outcome: 'unsupported' } | { outcome: 'starting'; starting: ApiStarting }
  | { outcome: 'off' } | { outcome: 'code-needed'; expiresAt: number; passkey: boolean; passkeyRequired: boolean };

/**
 * Result of the code step (ADR-0029 §3). `retry`: the code was refused and the same step can take another one.
 * `restart`: the step is over (expired, used up, or this browser's sign-in was replaced) and the owner signs in again.
 */
export type BrowserCodeStep = { outcome: 'signed-in' } | { outcome: 'retry'; status: number }
  | { outcome: 'restart'; status: number } | { outcome: 'unknown' } | { outcome: 'unsupported' };

/**
 * The bootstrap was refused without a `browser_*` code. Every refusal from the browser lifecycle routes carries one, so
 * this answer came from outside them: the routes are not registered (browser sessions off, D20) or a CORS check refused
 * the request first. The password was never sent.
 */
function browserRoutesAbsent(failure: unknown): boolean {
  const status = (failure as { status?: unknown } | null)?.status;
  if (status !== 401 && status !== 403 && status !== 404) return false;
  const body = (failure as { error?: unknown }).error;
  const code = typeof body === 'object' && body !== null ? (body as { error?: unknown }).error : undefined;
  return !(typeof code === 'string' && code.startsWith('browser_'));
}

/** `uncertain`: the server did not confirm revocation, so this browser may still be signed in. */
export type BrowserSignOut = 'signed-out' | 'uncertain';
/** Owner operations on the browser session (#413 slice 8c). `refused` carries the HTTP status; no answer is `uncertain`. */
export type BrowserOwnerOperation = { outcome: 'done' } | { outcome: 'refused'; status: number; error?: string }
  | { outcome: 'uncertain' };

/** ADR-0034: passkey request options for one later step, or why there are none (404 off, 409 no passkey). */
export type PasskeyCheck = { outcome: 'ready'; options: unknown } | { outcome: 'refused'; status: number; error?: string }
  | { outcome: 'uncertain' };

/** The later steps a passkey can prove, by the server's names. */
export type PasskeyPurpose = 'unlock' | 'add' | 'required' | 'recovery-codes' | 'disable' | 'ai-key-save' | 'ai-key-use'
  | 'run-token' | 'agent-approve';

/** ADR-0041 §5: until when this session may use a saved AI key, how many uses are left and until when it may save one. */
export type AiKeyConfirmation = { until: string; usesLeft: number; saveUntil: string | null };

/** Shown when sign-out was not confirmed. */
export const BROWSER_SIGN_OUT_UNCERTAIN =
  'Sign-out could not be confirmed, so this browser may still be signed in. Choose Sign out again. It is not retried automatically.';

interface Presentation { authenticated: boolean; email?: string; emailVerified?: boolean; csrf: string }

/**
 * Browser-cookie session lifecycle for builds made with KEYNEST_SESSION_TRANSPORT=browser-cookie (#413 slice 4).
 *
 * - The HttpOnly cookie is the credential. The tab keeps only identity and the masked CSRF value in memory.
 * - Discovery, sign-in and sign-out hold one exclusive Web Lock, so tabs never interleave lifecycle requests.
 * - Changes are announced on a BroadcastChannel with fixed notices. Signed-in tabs then ask the server again.
 * - Sign-out clears the tab only when the server confirms it; otherwise the tab stays signed in and says so.
 * - Uncertain results (timeouts, lost connections) clear local state and are never repeated automatically.
 */
@Injectable({ providedIn: 'root' })
export class BrowserSessionService implements OnDestroy {
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly auth = inject(AuthService);
  readonly enabled = this.auth.browserCookie;
  private discovery?: Promise<boolean>;
  private refresh?: Promise<void>;
  private check?: Promise<boolean>;
  /** The open code step: its challenge and the bootstrap CSRF value it must be sent with. Memory only. */
  private codeStep?: SecondFactorStep & { csrf: string };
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
        this.auth.setBrowserSession(presentation.email ?? '', presentation.csrf, presentation.emailVerified);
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
        const presentation = await this.bootstrapOrRenew();
        if (presentation.authenticated) {
          // Another tab already signed in; adopt that session rather than requesting a second one (409).
          this.auth.setBrowserSession(presentation.email ?? '', presentation.csrf, presentation.emailVerified);
          return { outcome: 'signed-in' };
        }
        csrf = presentation.csrf;
      } catch (failure) {
        // The bootstrap carries no credential, so an API that is starting gets the whole sign-in again later.
        if (apiStarting(failure)) return { outcome: 'starting', starting: 'not-reached' };
        if (browserRoutesAbsent(failure)) return { outcome: 'off' };
        return this.failed(failure);
      }
      try {
        const body = await firstValueFrom(this.http.post<Presentation>(`${this.api}/browser/login`, { email, password },
          { headers: this.control(csrf) }).pipe(timeout(20000)));
        if (isSecondFactorAnswer(body)) {
          // The password was right; the bootstrap stays and the session waits for the code step.
          this.codeStep = { ...secondFactorStep(body), csrf };
          return { outcome: 'code-needed', expiresAt: this.codeStep.expiresAt, passkey: this.codeStep.passkey !== undefined,
            passkeyRequired: this.codeStep.passkeyRequired === true };
        }
        this.codeStep = undefined;
        this.auth.setBrowserSession(body.email ?? email, body.csrf, body.emailVerified);
        this.announce('signed-in');
        return { outcome: 'signed-in' };
      } catch (failure) {
        // The bootstrap just answered, so a host page now may come after the login was passed on: never resend it.
        if (apiStarting(failure)) { this.auth.clearSession();return { outcome: 'starting', starting: 'maybe-reached' }; }
        return this.failed(failure);
      }
    });
  }

  /** Whether a code step is open in this tab. */
  hasCodeStep(): boolean {
    return this.codeStep !== undefined && this.codeStep.expiresAt > Date.now();
  }

  /** Drop the open code step; nothing is sent. The bootstrap expires on its own or with the next sign-in. */
  cancelCodeStep(): void {
    this.codeStep = undefined;
  }

  /**
   * ADR-0034: the passkey request options of the open code step. They work once: a passkey refused by the server spent
   * them, so the caller drops them with {@link spendCodeStepPasskey} and the code or a recovery code finishes the step.
   */
  codeStepPasskey(): unknown {
    return this.hasCodeStep() ? this.codeStep?.passkey : undefined;
  }

  spendCodeStepPasskey(): void {
    if (this.codeStep) this.codeStep = { ...this.codeStep, passkey: undefined };
  }

  /**
   * ADR-0034 §5: passkey request options for one later step of this session (`POST /browser/passkey-check`): `unlock`,
   * `add`, `required`, `recovery-codes`, `disable`, `ai-key-save` and `ai-key-use` (ADR-0041 §5), `run-token` (ADR-0043 §5)
   * or `agent-approve` (ADR-0044 §4). The challenge works once, for that step, this session and the current password.
   */
  passkeyCheck(purpose: PasskeyPurpose): Promise<PasskeyCheck> {
    let options: unknown;
    return this.ownerOperation(async headers => {
      const body = await firstValueFrom(this.http.post<{ passkey?: unknown }>(`${this.api}/browser/passkey-check`,
        { purpose }, { headers }).pipe(timeout(15000)));
      if (typeof body?.passkey !== 'object' || body.passkey === null) throw { status: 0 };
      options = body.passkey;
    }).then(result => result.outcome === 'done' ? { outcome: 'ready', options } : result);
  }

  /**
   * The code step (`POST /browser/login/second-factor`), sent with the bootstrap CSRF value of the password step. A 401
   * keeps the step for another code; anything else that the server answered ends it. No answer is never repeated.
   */
  completeSignIn(proof: SecondFactorProof): Promise<BrowserCodeStep> {
    if (!this.enabled || !this.supported()) return Promise.resolve({ outcome: 'unsupported' });
    return this.locked(async (): Promise<BrowserCodeStep> => {
      const step = this.codeStep;
      if (!step || step.expiresAt <= Date.now()) { this.codeStep = undefined;return { outcome: 'restart', status: 410 }; }
      try {
        const body = await firstValueFrom(this.http.post<Presentation>(`${this.api}/browser/login/second-factor`,
          { challenge: step.challenge, ...proof }, { headers: this.control(step.csrf) }).pipe(timeout(20000)));
        // The server set the session cookie, so this tab adopts it even if the step was cancelled meanwhile.
        this.codeStep = undefined;
        this.auth.setBrowserSession(body.email ?? '', body.csrf, body.emailVerified);
        this.announce('signed-in');
        return { outcome: 'signed-in' };
      } catch (failure) {
        const status = (failure as { status?: unknown } | null)?.status;
        if (typeof status !== 'number' || status <= 0 || apiStarting(failure)) {
          // The server may have signed this browser in; discovery reconciles explicitly.
          this.codeStep = undefined;this.auth.clearSession();
          return { outcome: 'unknown' };
        }
        if (status === 401 || status === 429 || status === 503) return { outcome: 'retry', status };
        this.codeStep = undefined;
        return { outcome: 'restart', status };
      }
    });
  }

  /**
   * Revoke this browser's session. Only a 204 or 401 confirms it: the tab is then cleared and other tabs are told.
   * Otherwise the HttpOnly cookie may still be live, so the tab stays signed in and the caller must say so; nothing is
   * retried automatically. A 403 (stale CSRF) refreshes the tab's presentation so an explicit retry can succeed.
   */
  async signOut(): Promise<BrowserSignOut> {
    if (!this.enabled) return 'signed-out';
    const session = this.auth.token();
    if (!session) return 'signed-out';
    const revoke = async (): Promise<BrowserSignOut> => {
      // Another lifecycle change while this one waited for the lock: its CSRF value no longer applies.
      if (this.auth.token() !== session) return this.auth.signedIn() ? 'uncertain' : 'signed-out';
      const headers = this.control(this.auth.authHeaders().get(BROWSER_CSRF_HEADER) ?? undefined);
      let status: number;
      try {
        await firstValueFrom(this.http.post(`${this.api}/browser/logout`, {}, { headers }).pipe(timeout(5000)));
        status = 204;
      } catch (failure) {
        const code = (failure as { status?: unknown } | null)?.status;
        status = typeof code === 'number' ? code : 0;
      }
      if (status === 204 || status === 401) {
        if (this.auth.token() === session) this.auth.clearSession();
        this.announce('signed-out');
        return 'signed-out';
      }
      if (status === 403) await this.reconcile();
      return this.auth.signedIn() ? 'uncertain' : 'signed-out';
    };
    return this.supported() ? this.locked(revoke) : revoke();
  }

  /**
   * Sign out every session of this owner (`POST /browser/logout-all`, current password). Only a 204 confirms it; the tab
   * is then cleared and other tabs are told. A 401 also clears the tab. Nothing is retried automatically.
   */
  signOutEverywhere(currentPassword: string): Promise<BrowserOwnerOperation> {
    return this.ownerOperation(async headers => {
      await firstValueFrom(this.http.post(`${this.api}/browser/logout-all`, { currentPassword }, { headers }).pipe(timeout(15000)));
      this.auth.clearSession();
      this.announce('signed-out');
    });
  }

  /**
   * Prove the password again (and a code with two-step sign-in on) to reveal more passwords in this session
   * (`POST /browser/unlock`, ADR-0033 §2). Only a 204 confirms it; nothing else about the session changes.
   */
  unlockReveals(currentPassword: string, proof: { code?: string; recoveryCode?: string; passkey?: string } = {}):
    Promise<BrowserOwnerOperation> {
    const body = proof.code ? { currentPassword, code: proof.code }
      : proof.recoveryCode ? { currentPassword, recoveryCode: proof.recoveryCode }
      : proof.passkey ? { currentPassword, passkey: proof.passkey } : { currentPassword };
    return this.ownerOperation(async headers => {
      await firstValueFrom(this.http.post(`${this.api}/browser/unlock`, body, { headers }).pipe(timeout(15000)));
    });
  }

  /**
   * Replace the password (`POST /browser/password`). The server revokes every prior session and sets a fresh session
   * cookie; this tab adopts the returned identity and CSRF value as a new session, and other tabs reconcile.
   */
  changePassword(currentPassword: string, newPassword: string): Promise<BrowserOwnerOperation> {
    return this.ownerOperation(async headers => {
      const body = await firstValueFrom(this.http.post<Presentation>(`${this.api}/browser/password`,
        { currentPassword, newPassword }, { headers }).pipe(timeout(20000)));
      if (!body?.authenticated || typeof body.csrf !== 'string' || !body.csrf) throw { status: 0 };
      this.auth.setBrowserSession(body.email ?? '', body.csrf, body.emailVerified);
      this.announce('signed-in');
    });
  }

  /**
   * ADR-0041 §5: confirm this session for saved AI keys (`POST /account/ai-keys/confirm`) with a code or a passkey, and
   * the password when the owner is about to save one. A right answer replaces the session cookie and CSRF value; the tab
   * keeps its session marker, so forms keep what was typed, and other tabs ask the server again. When the answer is
   * lost or says the server failed, the cookie may already have been replaced, so the tab checks its session once.
   */
  async confirmAiKeys(proof: { password?: string } & ({ code: string } | { passkey: string })):
    Promise<{ outcome: 'done'; confirmation: AiKeyConfirmation | null } | Exclude<BrowserOwnerOperation, { outcome: 'done' }>> {
    let confirmation: AiKeyConfirmation | null = null;
    const result = await this.ownerOperation(async headers => {
      try {
        const body = await firstValueFrom(this.http.post<{ csrf?: unknown; confirmation?: AiKeyConfirmation | null }>(
          `${this.api}/account/ai-keys/confirm`, proof, { headers }).pipe(timeout(20000)));
        if (typeof body?.csrf !== 'string' || !body.csrf) throw { status: 0 };
        this.auth.refreshBrowserSession(this.auth.email(), body.csrf);
        confirmation = body.confirmation ?? null;
        this.announce('signed-in');
      } catch (failure) {
        const response = failure as { status?: unknown; error?: { error?: unknown } } | null;
        const status = typeof response?.status === 'number' ? response.status : 0;
        if (status <= 0 || response?.error?.error === 'AI_KEY_FAILED') await this.reconcile();
        throw failure;
      }
    });
    return result.outcome === 'done' ? { outcome: 'done', confirmation } : result;
  }

  /**
   * Whether the server still has this tab's session after a `401`. A request sent just before the session was replaced
   * (ADR-0041 §5) is refused although the owner is still signed in. Waits for a replacement that is still under way,
   * in this tab or another one, and refreshes the CSRF value. It never clears the tab: the page does that on its `401`.
   */
  stillSignedIn(): Promise<boolean> {
    if (!this.enabled || !this.supported() || !this.auth.signedIn()) return Promise.resolve(false);
    const session = this.auth.token();
    this.check ??= this.locked(async () => {
      if (this.auth.token() !== session) return false;
      try {
        const presentation = await this.bootstrap();
        if (!presentation.authenticated || this.auth.token() !== session) return false;
        this.auth.refreshBrowserSession(presentation.email ?? '', presentation.csrf, presentation.emailVerified);
        return this.auth.token() === session;
      } catch {
        return false;
      }
    }).finally(() => { this.check = undefined; });
    return this.check;
  }

  private async ownerOperation(work: (headers: HttpHeaders) => Promise<void>): Promise<BrowserOwnerOperation> {
    if (!this.enabled) return { outcome: 'refused', status: 404 };
    const session = this.auth.token();
    if (!session) return { outcome: 'refused', status: 401 };
    const run = async (): Promise<BrowserOwnerOperation> => {
      // Another lifecycle change while this one waited for the lock: its CSRF value no longer applies.
      if (this.auth.token() !== session) return { outcome: 'refused', status: 409 };
      try {
        await work(this.control(this.auth.authHeaders().get(BROWSER_CSRF_HEADER) ?? undefined));
        return { outcome: 'done' };
      } catch (failure) {
        const response = failure as { status?: unknown; error?: { error?: unknown } } | null;
        const status = typeof response?.status === 'number' ? response.status : 0;
        if (status === 401) {
          if (this.auth.token() === session) this.auth.clearSession();
          this.announce('signed-out');
        }
        if (status <= 0) return { outcome: 'uncertain' };
        const error = typeof response?.error?.error === 'string' ? response.error.error : undefined;
        return { outcome: 'refused', status, error };
      }
    };
    return this.supported() ? this.locked(run) : run();
  }

  /**
   * A guarded request was refused because this tab's CSRF presentation is stale (`403 browser_csrf_*`, #435). Refresh
   * the presentation once under the lifecycle lock; concurrent refusals share one refresh. The refused request is never
   * repeated automatically: the caller asks the user to try again. A session the server no longer has clears the tab.
   */
  refreshPresentation(): Promise<void> {
    if (!this.enabled || !this.supported() || !this.auth.signedIn()) return Promise.resolve();
    const session = this.auth.token();
    this.refresh ??= this.locked(async () => {
      // Another lifecycle change while this one waited for the lock already replaced or cleared the presentation.
      if (this.auth.token() === session) await this.reconcile();
    }).finally(() => { this.refresh = undefined; });
    return this.refresh;
  }

  /** A revoked session cookie gets 401 and is expired by that answer; one fresh bootstrap then presents anonymously. */
  private async bootstrapOrRenew(): Promise<Presentation> {
    try {
      return await this.bootstrap();
    } catch (failure) {
      if ((failure as { status?: unknown } | null)?.status !== 401) throw failure;
      return this.bootstrap();
    }
  }

  /**
   * Inside the lock: replace this tab's view of the session with the server's, or clear it. With `clearUnlessConfirmed`
   * (another tab confirmed a sign-out), any answer other than a live session clears the tab: a refused or lost
   * bootstrap (for example 429 under a rate limit) must not leave it showing a session the server has revoked.
   * Discovery adopts a session that is in fact live on the next sign-in or navigation to a workspace page.
   */
  private async reconcile(clearUnlessConfirmed = false): Promise<void> {
    try {
      const presentation = await this.bootstrap();
      if (presentation.authenticated) this.auth.refreshBrowserSession(presentation.email ?? '', presentation.csrf, presentation.emailVerified);
      else this.auth.clearSession();
    } catch (failure) {
      if (clearUnlessConfirmed || (failure as { status?: unknown } | null)?.status === 401) this.auth.clearSession();
    }
  }

  /**
   * Ask the API to expire this browser's Keynest cookies (`POST /browser/clear`). It never signs anyone in or out:
   * a live session answers 409 and must use sign-out. Returns the status, or 0 when no answer arrived.
   */
  async clearCookies(): Promise<number> {
    // Under the lifecycle lock, so it never revokes the bootstrap of a sign-in running in another tab.
    if (this.supported()) return this.locked(() => this.clearCookiesNow());
    return this.clearCookiesNow();
  }

  private async clearCookiesNow(): Promise<number> {
    try {
      await firstValueFrom(this.http.post(`${this.api}/browser/clear`, {}, { headers: this.control(undefined) })
        .pipe(timeout(5000)));
      return 204;
    } catch (failure) {
      const status = (failure as { status?: unknown } | null)?.status;
      return typeof status === 'number' ? status : 0;
    }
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
    // Another tab changed the session, so this tab's CSRF value may be stale. A signed-in tab asks the server again
    // under the lock (a notice can arrive after this tab already adopted the new session); without Web Locks it clears.
    if (!this.auth.signedIn()) return;
    if (!this.supported()) { this.auth.clearSession();return; }
    void this.locked(() => this.reconcile(data === 'signed-out'));
  }
}
