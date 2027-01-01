import { DatePipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { Component, DestroyRef, ElementRef, Injector, afterNextRender, inject, signal, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { Observable, Subscription, timeout } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { API_BASE_URL } from '../../injectionTokens';
import { PreserveDisclosureSizeDirective } from '../../ui/preserve-disclosure-size.directive';
import { InlineErrorComponent } from '../inline-error.component';
import { AddedAgent, AgentConnection, MAX_AGENTS, addedList, connectionList, endedBecause, utcDay } from './agents';

type Listing = { address?: unknown; connections?: unknown; past?: unknown; added?: unknown };
/** The row the owner is asked about before it is disconnected or removed. */
type Asking = { kind: 'disconnect' | 'remove'; id: string; name: string };

/**
 * ADR-0044 §4 and §5: **Account → Connected agents**. Lists the owner's connections, past ones and the agents they added
 * by hand. It shows nothing at all while this Keynest doesn't offer agent connections (`404`). Disconnecting needs no
 * password, because it only takes access away; adding an agent connects nothing by itself.
 */
@Component({
  selector: 'kn-connected-agents',
  imports: [DatePipe, InlineErrorComponent, MatButtonModule, PreserveDisclosureSizeDirective],
  templateUrl: './connected-agents.component.html',
  styleUrls: ['../page-shared.css', './connected-agents.component.css'],
})
export class ConnectedAgentsComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly sessions = inject(BrowserSessionService);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  private readonly url = `${inject(API_BASE_URL)}/account/agents`;
  private readonly session = this.auth.token();
  private reading?: Subscription;
  private request?: Subscription;
  private readonly top = viewChild<ElementRef<HTMLElement>>('top');
  private readonly confirm = viewChild('confirm', { read: ElementRef });
  private readonly nameField = viewChild<ElementRef<HTMLInputElement>>('agentName');
  private readonly addressField = viewChild<ElementRef<HTMLInputElement>>('returnAddress');
  /** A bearer session can only list and disconnect. */
  readonly browserSession = this.auth.browserCookie;
  readonly max = MAX_AGENTS;
  readonly endedBecause = endedBecause;
  readonly utcDay = utcDay;
  readonly state = signal<'hidden' | 'ready' | 'failed'>('hidden');
  readonly open = signal(false);
  readonly address = signal('');
  readonly connections = signal<AgentConnection[]>([]);
  readonly past = signal<AgentConnection[]>([]);
  readonly added = signal<AddedAgent[]>([]);
  readonly asking = signal<Asking | null>(null);
  readonly adding = signal(false);
  readonly busy = signal(false);
  readonly error = signal('');
  readonly notice = signal('');

  constructor() {
    this.destroyRef.onDestroy(() => { this.reading?.unsubscribe();this.request?.unsubscribe(); });
    this.load();
  }

  load(): void {
    if (!this.current()) return;
    this.reading?.unsubscribe();
    this.reading = this.http.get<Listing>(this.url, { headers: this.auth.authHeaders() }).pipe(timeout(15000)).subscribe({
      next: (body) => {
        if (!this.current()) return;
        this.address.set(typeof body?.address === 'string' ? body.address : '');
        this.connections.set(connectionList(body?.connections));
        this.past.set(connectionList(body?.past));
        this.added.set(addedList(body?.added));
        this.state.set('ready');
      },
      error: (failure: { status?: unknown } | null) => {
        // Off (404), or a server from before agent connections (401): there is nothing to show. Any other failure shows,
        // so that an owner who came to disconnect an agent isn't left without the list.
        if (this.current()) this.state.set(failure?.status === 404 || failure?.status === 401 ? 'hidden' : 'failed');
      },
    });
  }

  ask(kind: Asking['kind'], row: { id: string; name: string }): void {
    if (this.busy()) return;
    this.reset();
    this.asking.set({ kind, id: row.id, name: row.name });
    this.focus(this.confirm);
  }

  asks(kind: Asking['kind'], id: string): boolean {
    const asking = this.asking();
    return asking?.kind === kind && asking.id === id;
  }

  cancel(): void {
    if (this.busy()) return;
    this.reset();
    this.focus(this.top);
  }

  disconnect(): void {
    const asking = this.asking();
    if (!asking) return;
    this.run(this.http.post(`${this.url}/${encodeURIComponent(asking.id)}/disconnect`, {}, { headers: this.auth.authHeaders() }),
      `${asking.name} is disconnected. It can’t ask Keynest anything until you approve it again.`, this.confirm);
  }

  remove(): void {
    const asking = this.asking();
    if (!asking) return;
    this.run(this.http.post(`${this.url}/added/${encodeURIComponent(asking.id)}/remove`, {}, { headers: this.auth.authHeaders() }),
      `${asking.name} is removed, and its connections are ended.`, this.confirm);
  }

  begin(): void {
    if (this.busy()) return;
    this.reset();
    this.adding.set(true);
    this.focus(this.nameField);
  }

  add(event: Event): void {
    event.preventDefault();
    const name = this.nameField()?.nativeElement.value.trim() ?? '';
    const returnAddress = this.addressField()?.nativeElement.value.trim() ?? '';
    if (!name || !returnAddress) { this.error.set('Enter a name and a return address.');return; }
    this.run(this.http.post(`${this.url}/added`, { name, returnAddress }, { headers: this.auth.authHeaders() }),
      `${name} is added. Paste its client ID into the agent, then connect from there.`, this.nameField);
  }

  private run(request: Observable<unknown>, done: string, again: () => ElementRef<HTMLElement> | undefined): void {
    if (this.busy() || !this.current()) return;
    this.error.set('');
    this.notice.set('');
    this.busy.set(true);
    this.request = request.pipe(timeout(15000)).subscribe({
      next: () => {
        if (!this.current()) return;
        this.reset();
        this.notice.set(done);
        this.load();
        this.focus(this.top);
      },
      error: (failure: unknown) => {
        if (!this.current()) return;
        this.busy.set(false);
        this.error.set(this.message(failure));
        this.focus(again);
      },
    });
  }

  private message(failure: unknown): string {
    const response = failure as { status?: unknown; error?: { error?: unknown } | null } | null;
    const status = typeof response?.status === 'number' ? response.status : 0;
    const code = typeof response?.error?.error === 'string' ? response.error.error : '';
    switch (code) {
      case 'AGENT_NAME': return 'Use a name of 1 to 64 ordinary characters.';
      case 'AGENT_RETURN_ADDRESS': return 'Enter the return address exactly as the agent gives it. It must start with https://, or with http:// and localhost or 127.0.0.1.';
      case 'AGENT_TOO_MANY_ADDED': return `You already added ${this.max} agents, the most Keynest allows. Remove one first.`;
      case 'AGENT_NOT_FOUND': this.load();return 'That one is already gone.';
    }
    if (status === 401) return 'Your session expired. Sign in again.';
    if (code.startsWith('browser_csrf')) {
      void this.sessions.refreshPresentation();
      return 'This request was refused because the page was out of date. Try again.';
    }
    if (status === 429) return 'Too many requests. Wait a minute and try again.';
    if (status > 0) return 'Keynest could not do this. Try again later.';
    // No answer: the server may have done it, so the list says.
    this.load();
    return 'Keynest did not answer. Check the list before you try again.';
  }

  private reset(): void {
    this.busy.set(false);
    this.error.set('');
    this.notice.set('');
    this.asking.set(null);
    this.adding.set(false);
  }

  private current(): boolean { return !!this.session && this.auth.token() === this.session; }

  private focus(target: () => ElementRef<HTMLElement> | undefined): void {
    if (this.destroyRef.destroyed) return;
    afterNextRender(() => target()?.nativeElement.focus(), { injector: this.injector });
  }
}
