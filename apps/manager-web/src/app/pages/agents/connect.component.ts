import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Component, DestroyRef, ElementRef, HostListener, Injector, afterNextRender, effect, inject, signal, untracked, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { RouterLink } from '@angular/router';
import { Subscription, catchError, of, timeout } from 'rxjs';
import { API_STARTING_WAIT, API_STILL_STARTING, apiStarting, untilApiReady } from '../../auth/api-wake';
import { AuthFormComponent } from '../../auth/auth-form.component';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys, checkRefusal } from '../../auth/passkey';
import { API_BASE_URL } from '../../injectionTokens';
import { InlineErrorComponent } from '../inline-error.component';
import { MAX_AGENT_QUERY, PAGE_ADDRESS, returnTarget } from './agents';

type Stage = 'checking' | 'off' | 'bearer' | 'trouble' | 'sign-in' | 'refused' | 'ready' | 'leaving';
type Request = { agent: string; known: boolean; returnsTo: string; onThisComputer: boolean; alreadyConnected: number;
  days: number[]; cancel: string | null };
type Answer = { status?: unknown; problem?: unknown; location?: unknown } & { [name: string]: unknown };

const PROBLEMS: Readonly<Record<string, string>> = {
  UNREADABLE: 'Keynest couldn’t read this request. Open this page from your agent: go back to it and start again.',
  UNKNOWN_AGENT: 'Keynest doesn’t know this agent. If you started this, you can add the agent yourself in Account settings, under Connected agents. Keynest then gives you a client ID to paste into the agent.',
  RETURN_ADDRESS: 'This request asks Keynest to send you to an address that isn’t listed for this agent, so Keynest stopped here. Nothing was connected.',
};

/**
 * ADR-0044 §3 and §4: the page an AI agent opens to ask for a connection. It passes its own query to the API, which makes
 * every decision, and shows what the agent would get. The owner approves with fresh proof, and the page leaves for the
 * address the API built. It sends nothing before it knows that this Keynest offers agent connections, and the sign-in
 * form is part of the page, so no other page ever has to send anyone back here.
 */
@Component({
  selector: 'kn-connect-page',
  imports: [AuthFormComponent, InlineErrorComponent, MatButtonModule, RouterLink],
  templateUrl: './connect.component.html',
  styleUrls: ['../page-shared.css', '../account/verify-email.component.css', './connect.component.css'],
})
export class ConnectPageComponent {
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  readonly auth = inject(AuthService);
  private readonly sessions = inject(BrowserSessionService);
  private readonly passkeyPrompt = inject(Passkeys);
  private readonly page = inject(PAGE_ADDRESS);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  /** Read once: nothing that happens on this page may change what the owner is asked about. */
  private readonly query = this.page.search.replace(/^\?/, '');
  private readonly password = viewChild<ElementRef<HTMLInputElement>>('password');
  private readonly code = viewChild<ElementRef<HTMLInputElement>>('code');
  private readonly heading = viewChild<ElementRef<HTMLElement>>('heading');
  private request?: Subscription;
  private attempt = 0;
  /** Set once this Keynest is known to offer agent connections; the session matters only from then on. */
  private readonly offered = signal(false);
  readonly passkeys = this.passkeyPrompt.supported();
  readonly stage = signal<Stage>('checking');
  readonly waiting = signal('');
  readonly message = signal('');
  readonly error = signal('');
  readonly busy = signal(false);
  readonly asked = signal<Request | null>(null);
  readonly twoStep = signal(false);
  /** **Passkey required** is on, so a code could never approve. */
  readonly passkeyOnly = signal(false);
  readonly days = signal(7);

  constructor() {
    inject(DestroyRef).onDestroy(() => this.stop());
    effect(() => {
      const session = this.auth.token();
      if (this.offered()) untracked(() => this.sessionIs(session));
    });
    this.start();
  }

  /** Asks whether this Keynest offers agent connections, before anyone is asked to sign in. */
  start(): void {
    this.stop();
    this.offered.set(false);
    this.error.set('');
    if (!this.auth.browserCookie) { this.show('bearer');return; }
    this.show('checking');
    this.request = this.http.get(`${this.api}/mcp/metadata`).pipe(timeout(15000)).subscribe({
      next: () => void this.found(),
      error: (failure: unknown) => {
        if (apiStarting(failure)) { this.wake();return; }
        const status = failure instanceof HttpErrorResponse ? failure.status : 0;
        // A server from before agent connections answers 401, as for any address it doesn't know.
        if (status === 404 || status === 401) { this.show('off');return; }
        this.trouble(status === 429 ? 'Too many requests right now. Wait a minute and try again.'
          : status > 0 ? 'Keynest could not check this request. Try again.'
          : 'Keynest did not answer. Check your connection and try again.');
      },
    });
  }

  private wake(): void {
    this.waiting.set(API_STARTING_WAIT);
    this.request = untilApiReady(this.http, this.api).subscribe((ready) => {
      this.waiting.set('');
      if (ready) this.start(); else this.trouble(API_STILL_STARTING);
    });
  }

  private async found(): Promise<void> {
    // Opened by hand, or with more than any agent sends: there is nothing to sign in for.
    if (!this.query || this.query.length > MAX_AGENT_QUERY) { this.refuse('UNREADABLE');return; }
    const attempt = this.attempt;
    await this.sessions.discover();
    if (attempt === this.attempt) this.offered.set(true);
  }

  private sessionIs(session: string): void {
    // Once the page is on its way back to the agent, a sign-out elsewhere must not bring the sign-in form up.
    if (this.stage() === 'leaving') return;
    this.stop();
    this.asked.set(null);
    this.error.set('');
    if (session) this.check(); else this.show('sign-in');
  }

  /** Asks the API what this request is for. Nothing is stored about it until the owner approves. */
  private check(): void {
    this.show('checking');
    const session = this.auth.token();
    this.request = this.http.post<Answer>(`${this.api}/account/agents/check`, { query: this.query },
      { headers: this.auth.authHeaders() }).pipe(timeout(15000)).subscribe({
        next: (answer) => { if (this.auth.token() === session) this.answered(answer); },
        error: (failure: unknown) => { if (this.auth.token() === session) this.checkFailed(failure); },
      });
  }

  private checkFailed(failure: unknown): void {
    const { status, code } = reasonOf(failure);
    if (status === 401) { this.auth.clearSession();return; }
    if (status === 404) { this.show('off');return; }
    if (status === 413 || code === 'AGENT_INVALID_REQUEST') { this.refuse('UNREADABLE');return; }
    if (code?.startsWith('browser_csrf')) void this.sessions.refreshPresentation();
    this.trouble(status === 429 ? 'Too many requests right now. Wait a minute and try again.'
      : code?.startsWith('browser_csrf') ? 'This request was refused because the page was out of date. Try again.'
      : 'Keynest could not check this request. Try again.');
  }

  /** What the API said about the request, whether it was asked to check or to approve it. */
  private answered(answer: Answer | null): void {
    if (answer?.status === 'return' || answer?.status === 'approved') { this.leave(answer.location);return; }
    if (answer?.status === 'refused') { this.refuse(answer.problem);return; }
    const days = Array.isArray(answer?.['days'])
      ? answer['days'].filter((day): day is number => Number.isInteger(day) && day > 0) : [];
    if (answer?.status !== 'ready' || typeof answer['agent'] !== 'string' || typeof answer['returnsTo'] !== 'string'
      || !days.length) {
      this.trouble('Keynest could not check this request. Try again.');return;
    }
    const already = answer['alreadyConnected'];
    this.asked.set({ agent: answer['agent'], known: answer['known'] === true, returnsTo: answer['returnsTo'],
      onThisComputer: answer['onThisComputer'] === true, alreadyConnected: typeof already === 'number' ? already : 0,
      days, cancel: returnTarget(answer['cancel']) });
    this.days.set(days.includes(7) ? 7 : days[0]);
    this.twoStepState();
  }

  /** Whether to ask for a code from the start. Without an answer the API says so after the password. */
  private twoStepState(): void {
    const session = this.auth.token();
    this.request = this.http.get<{ enabled?: unknown; passkeyRequired?: unknown }>(`${this.api}/account/second-factor`,
      { headers: this.auth.authHeaders() }).pipe(timeout(15000), catchError(() => of(null))).subscribe((status) => {
        if (this.auth.token() !== session) return;
        this.twoStep.set(status?.enabled === true);
        this.passkeyOnly.set(status?.enabled === true && status.passkeyRequired === true);
        this.show('ready');
      });
  }

  async approve(event: Event): Promise<void> {
    event.preventDefault();
    if (this.passkeyOnly()) { await this.approveWithPasskey();return; }
    const typed = this.typed();
    if (!typed) return;
    const code = (this.code()?.nativeElement.value ?? '').replace(/\s+/g, '');
    if (this.twoStep() && !/^[0-9]{6}$/.test(code)) {
      this.error.set('Enter the six-digit code from your authenticator app.');return;
    }
    this.clear();
    this.send(++this.attempt, this.twoStep() ? { password: typed, code } : { password: typed });
  }

  /** A passkey made for this step alone: one made to unlock or to save an AI key can't approve an agent. */
  async approveWithPasskey(): Promise<void> {
    const typed = this.typed();
    if (!typed) return;
    // Cleared at once, not kept through the browser's passkey prompt.
    this.clear();
    const attempt = ++this.attempt;
    this.busy.set(true);
    const check = await this.sessions.passkeyCheck('agent-approve');
    if (attempt !== this.attempt) return;
    if (check.outcome !== 'ready') {
      this.fail(checkRefusal(check, this.sessions,
        'No passkey is set up for this account. Enter the code from your authenticator app.'));
      return;
    }
    const passkey = await this.passkeyPrompt.get(check.options, this.destroyRef);
    if (attempt !== this.attempt) return;
    if (passkey.outcome !== 'done') {
      const other = this.passkeyOnly() ? '' : ' Or enter a code from your authenticator app.';
      this.fail((passkey.outcome === 'cancelled' ? 'The passkey was not used. Try again.'
        : 'This browser could not use a passkey here.') + other);
      return;
    }
    this.send(attempt, { password: typed, passkey: passkey.credential });
  }

  private typed(): string {
    if (this.busy() || this.stage() !== 'ready' || !this.auth.signedIn()) return '';
    this.error.set('');
    const password = this.password()?.nativeElement.value ?? '';
    if (!password) this.error.set('Enter your Keynest password.');
    return password;
  }

  private send(attempt: number, proof: { password: string; code?: string; passkey?: string }): void {
    this.busy.set(true);
    this.request = this.http.post<Answer>(`${this.api}/account/agents/approve`,
      { query: this.query, days: String(this.days()), ...proof }, { headers: this.auth.authHeaders() })
      .pipe(timeout(20000)).subscribe({
        next: (answer) => { if (attempt === this.attempt) this.answered(answer); },
        error: (failure: unknown) => { if (attempt === this.attempt) this.approvalFailed(failure); },
      });
  }

  private approvalFailed(failure: unknown): void {
    const { status, code } = reasonOf(failure);
    if (status === 401) { this.auth.clearSession();return; }
    if (status === 404) { this.show('off');return; }
    if (code === 'AGENT_SECOND_STEP_NEEDED') this.twoStep.set(true);
    if (code === 'AGENT_PASSKEY_REQUIRED') { this.twoStep.set(true);this.passkeyOnly.set(true); }
    if (code?.startsWith('browser_csrf')) void this.sessions.refreshPresentation();
    this.fail(approvalRefusal(status, code));
  }

  /** Back to the agent with a refusal it understands. */
  cancel(): void {
    const target = this.asked()?.cancel;
    if (!this.busy()) this.leave(target);
  }

  /** The page is replaced, so Back doesn't return to a request that was already answered. */
  private leave(location: unknown): void {
    const target = returnTarget(location);
    if (!target) { this.trouble('Keynest could not send you back to the agent. Go back to it and start again.');return; }
    this.stop();
    this.show('leaving');
    this.page.replace(target);
  }

  private refuse(problem: unknown): void {
    this.message.set(PROBLEMS[typeof problem === 'string' && Object.hasOwn(PROBLEMS, problem) ? problem : 'UNREADABLE']);
    this.show('refused');
  }

  private trouble(message: string): void {
    this.message.set(message);
    this.show('trouble');
  }

  private show(stage: Stage): void {
    this.clear();
    this.busy.set(false);
    this.stage.set(stage);
    if (stage !== 'checking') this.focus(this.heading);
  }

  /** The fields come back enabled, and the focus goes to the first one that has to be typed again. */
  private fail(message: string): void {
    this.busy.set(false);
    this.error.set(message);
    this.focus(this.password);
  }

  private focus(target: () => ElementRef<HTMLElement> | undefined): void {
    if (this.destroyRef.destroyed) return;
    afterNextRender(() => target()?.nativeElement.focus(), { injector: this.injector });
  }

  @HostListener('window:pagehide') @HostListener('document:visibilitychange') conceal(): void { this.clear(); }

  private clear(): void {
    for (const field of [this.password(), this.code()]) if (field) field.nativeElement.value = '';
  }

  private stop(): void {
    ++this.attempt;
    this.request?.unsubscribe();
    this.clear();
    this.busy.set(false);
  }
}

function reasonOf(failure: unknown): { status: number; code?: string } {
  const response = failure as { status?: unknown; error?: { error?: unknown } | null } | null;
  const code = response?.error?.error;
  return { status: typeof response?.status === 'number' ? response.status : 0, code: typeof code === 'string' ? code : undefined };
}

/** Why an approval was refused, by the server's fixed code. */
export function approvalRefusal(status: number, code?: string): string {
  switch (code) {
    case 'AGENT_PASSWORD_INCORRECT': return 'That password is not right. Try again.';
    case 'AGENT_CODE_INCORRECT': return 'That code is not right. Enter your password and the current code from your authenticator app.';
    case 'AGENT_CODE_ALREADY_USED': return 'That code was already used. Wait for the next one in your authenticator app.';
    case 'AGENT_PASSKEY_INCORRECT': return 'That passkey was not accepted. Try again.';
    case 'AGENT_PASSKEY_REQUIRED': return 'Passkey required is on for this account, so use a passkey here.';
    case 'AGENT_SECOND_STEP_NEEDED': return 'Two-step sign-in is on for this account. Enter your password again, with a code or a passkey.';
    case 'AGENT_APPROVAL_CLOSED': return 'Too many wrong answers, so Keynest stopped approving agents for now. Sign out, sign in again, then start again from your agent.';
    case 'AGENT_TOO_MANY_CONNECTIONS': return 'You already have 10 connected agents, the most Keynest allows. Disconnect one in Account settings, then start again from your agent.';
    case 'AGENT_PASSWORD_BUSY': return 'Keynest is busy. Wait a moment and try again.';
  }
  if (status === 429) return 'Too many attempts. Wait a minute and try again.';
  if (code?.startsWith('browser_csrf')) return 'This request was refused because the page was out of date. Try again.';
  // An approval the agent never collected ends by itself after a minute.
  if (status <= 0) return 'Keynest did not answer, and the agent got nothing. Try again.';
  return 'Keynest could not connect this agent. Try again later.';
}
