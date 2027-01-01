import { HttpClient } from '@angular/common/http';
import { Component, DestroyRef, ElementRef, Injector, afterNextRender, computed, effect, inject, signal, untracked, viewChild } from '@angular/core';
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { MatDialog } from '@angular/material/dialog';
import { Subscription, catchError, debounceTime, distinctUntilChanged, finalize, map, of, switchMap, tap, timeout } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { API_BASE_URL } from '../../injectionTokens';
import { InlineErrorComponent } from '../inline-error.component';
import { VaultItem } from '../vault/vault-item';
import { VaultPage } from '../vault/vault-metadata';
import { ConfirmRunTokenDialogComponent, RunTokenOutcome } from './confirm-run-token-dialog.component';
import { NewRunToken, RunToken, RunTokenRequest, RunTokens, runTokenFailure } from './run-tokens';
import { suggestVariableName, variableNameProblem } from './variable-names';

/** The kinds of item a run token may cover (ADR-0043 §3), and how the picker names them. */
const KINDS: Readonly<Record<string, string>> = { login: 'password', 'api-token': 'API token', 'backup-passphrase': 'backup passphrase' };
const MAX_ITEMS = 25;

type Choice = { id: string; label: string; detail: string };
type Chosen = Choice & { variable: string };

function host(url: string | undefined): string {
  if (!url) return '';
  try { return new URL(url).hostname || url; } catch { return url; }
}

function choiceOf(item: VaultItem): Choice {
  const kind = KINDS[item.kind ?? 'login'];
  return { id: item.id, label: item.label, detail: [kind, host(item.url) || item.username].filter(Boolean).join(', ') };
}

/** Account → Run tokens (ADR-0043 §5): the owner's tokens, making one, showing it once and revoking one. */
@Component({
  selector: 'kn-run-tokens',
  imports: [InlineErrorComponent, MatButtonModule],
  templateUrl: './run-tokens.component.html',
  styleUrls: ['../page-shared.css', './run-tokens.component.css'],
})
export class RunTokensComponent {
  readonly run = inject(RunTokens);
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly auth = inject(AuthService);
  private readonly sessions = inject(BrowserSessionService);
  private readonly dialogs = inject(MatDialog);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  readonly browserSession = this.auth.browserCookie;
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private request?: Subscription;
  private labelsRequest?: Subscription;
  private readonly top = viewChild<ElementRef<HTMLElement>>('top');
  private readonly nameField = viewChild<ElementRef<HTMLInputElement>>('nameField');
  private readonly searchField = viewChild<ElementRef<HTMLInputElement>>('searchField');
  private readonly makeButton = viewChild('makeButton', { read: ElementRef });
  private readonly madeHeading = viewChild<ElementRef<HTMLElement>>('madeHeading');
  private readonly confirmRevoke = viewChild('confirmRevoke', { read: ElementRef });
  readonly lifetimes = [1, 7, 30, 90];
  readonly maxItems = MAX_ITEMS;
  readonly busy = signal(false);
  readonly error = signal('');
  readonly notice = signal('');
  /** The form for a new token is open. */
  readonly making = signal(false);
  readonly name = signal('');
  readonly days = signal(30);
  readonly chosen = signal<Chosen[]>([]);
  /** Problems show once the owner tried to go on, not while they type. */
  readonly checked = signal(false);
  readonly refused = signal<string[]>([]);
  readonly query = signal('');
  readonly choices = signal<Choice[]>([]);
  readonly searching = signal(false);
  readonly searchFailed = signal(false);
  /** The search found more than it shows. */
  readonly more = signal(false);
  /** The new token, on this page only until the owner closes it. */
  readonly made = signal<NewRunToken | null>(null);
  readonly copied = signal('');
  readonly revoking = signal<string | null>(null);
  /** Labels of the items that tokens cover, by ID, or null while they aren't known. */
  readonly labels = signal<ReadonlyMap<string, string> | null>(null);
  readonly full = computed(() => this.run.limit() > 0 && this.run.tokens().length >= this.run.limit());
  readonly open = computed(() => this.choices().filter((choice) => !this.chosen().some((item) => item.id === choice.id)));

  constructor() {
    this.run.load();
    let session = this.auth.token();
    effect(() => {
      const now = this.auth.token();
      if (now === session) return;
      session = now;
      untracked(() => this.startAgain());
    });
    effect(() => { if (this.run.tokens().length && !this.labels()) untracked(() => this.loadLabels()); });
    toObservable(computed(() => (this.making() ? this.query().trim() : null))).pipe(debounceTime(250), distinctUntilChanged(),
      switchMap((query) => (query === null ? of([]) : this.search(query))), takeUntilDestroyed())
      .subscribe((choices) => this.choices.set(choices));
    this.destroyRef.onDestroy(() => { this.request?.unsubscribe();this.labelsRequest?.unsubscribe();this.made.set(null); });
  }

  /** Another session, perhaps another owner's: nothing of the last one stays, and focus is left where it is. */
  private startAgain(): void {
    this.request?.unsubscribe();
    this.labelsRequest?.unsubscribe();
    this.reset();
    this.made.set(null);
    this.labels.set(null);
    this.choices.set([]);
    this.run.load();
  }

  /** One search per kind would miss the order; the page keeps the kinds a token may cover. */
  private search(query: string) {
    this.searching.set(true);
    this.searchFailed.set(false);
    this.more.set(false);
    return this.http.post<VaultPage>(`${this.api}/vault/items/search`, { page: 0, size: 50, query, field: 'all', sort: 'label' },
      { headers: this.auth.authHeaders() }).pipe(timeout(15000),
      tap((page) => this.more.set((page.totalMatches ?? 0) > page.items.length)),
      map((page) => page.items.filter((item) => !item.unavailable && (item.kind ?? 'login') in KINDS).map(choiceOf)),
      catchError(() => { this.searchFailed.set(true);return of([] as Choice[]); }), finalize(() => this.searching.set(false)));
  }

  private loadLabels(): void {
    this.labelsRequest?.unsubscribe();
    const session = this.auth.token();
    this.labelsRequest = this.http.get<VaultItem[]>(`${this.api}/vault/items`, { headers: this.auth.authHeaders() })
      .pipe(timeout(15000)).subscribe({
        next: (items) => { if (Array.isArray(items) && this.auth.token() === session) this.labels.set(new Map(items.filter((item) => !item.unavailable).map((item) => [item.id, item.label]))); },
        error: () => undefined,
      });
  }

  label(itemId: string): string {
    const labels = this.labels();
    return labels ? labels.get(itemId) || 'an item Keynest can’t show now' : 'one of your items';
  }

  date(value: string): string {
    const date = new Date(value);
    return Number.isNaN(date.getTime()) ? ''
      : date.toLocaleString(undefined, { year: 'numeric', month: 'long', day: 'numeric', hour: 'numeric', minute: '2-digit' });
  }

  uses(token: RunToken): string {
    if (!token.lastUsedAt) return 'Not used yet.';
    return `Used ${token.uses === 1 ? 'once' : `${token.uses} times`}, last on ${this.date(token.lastUsedAt)}.`;
  }

  begin(): void {
    if (this.busy()) return;
    this.reset();
    this.making.set(true);
    this.focus(this.nameField);
  }

  add(choice: Choice): void {
    if (this.chosen().length >= MAX_ITEMS || this.chosen().some((item) => item.id === choice.id)) return;
    this.chosen.update((items) => [...items, { ...choice, variable: suggestVariableName(choice.label, items.map((item) => item.variable)) }]);
    // The search is gone once the token is full.
    this.focus(() => this.searchField() ?? this.makeButton());
  }

  drop(id: string): void {
    this.chosen.update((items) => items.filter((item) => item.id !== id));
    this.refused.update((ids) => ids.filter((refused) => refused !== id));
    this.focus(this.searchField);
  }

  rename(id: string, variable: string): void {
    this.chosen.update((items) => items.map((item) => (item.id === id ? { ...item, variable } : item)));
  }

  problem(item: Chosen): string {
    const problem = variableNameProblem(item.variable);
    if (problem) return problem;
    return this.chosen().some((other) => other.id !== item.id && other.variable === item.variable)
      ? 'Two items can’t share a variable name.' : '';
  }

  confirm(event: Event): void {
    event.preventDefault();
    if (this.busy() || this.dialogs.getDialogById('confirm-run-token')) return;
    this.checked.set(true);
    this.refused.set([]);
    this.error.set('');
    this.notice.set('');
    const name = this.name().trim();
    if (!name) { this.error.set('Give the token a name, so you know later what uses it.');this.focus(this.nameField);return; }
    if (!this.chosen().length) { this.error.set('Add at least one item.');this.focus(this.searchField);return; }
    if (this.chosen().some((item) => this.problem(item))) { this.error.set('Correct the marked variable names.');this.focusProblem();return; }
    const session = this.auth.token();
    this.dialogs.open<ConfirmRunTokenDialogComponent, RunTokenRequest, RunTokenOutcome>(ConfirmRunTokenDialogComponent, {
      id: 'confirm-run-token', width: 'min(32rem, 94vw)', maxWidth: '94vw', ariaLabelledBy: 'confirm-run-token-title',
      autoFocus: 'first-tabbable', restoreFocus: true,
      data: { name, expiresInDays: this.days(), variables: this.chosen().map((item) => ({ name: item.variable, itemId: item.id })) },
    }).afterClosed().pipe(takeUntilDestroyed(this.destroyRef)).subscribe((outcome) => {
      if (!outcome || this.auth.token() !== session) return;
      if ('unsure' in outcome) { this.notice.set(outcome.unsure);this.focus(this.top);return; }
      if ('refused' in outcome) { this.refused.set(outcome.items);this.error.set(outcome.refused);return; }
      this.reset();
      this.labels.set(null);
      this.made.set(outcome.made);
      this.focus(this.madeHeading);
    });
  }

  copy(): void {
    const token = this.made()?.token;
    if (!token) return;
    const failed = () => this.copied.set('Keynest couldn’t copy the token. Select it and copy it yourself.');
    if (!navigator.clipboard) { failed();return; }
    navigator.clipboard.writeText(token).then(() => this.copied.set('Token copied. Clear your clipboard once you have stored it.'), failed);
  }

  close(): void {
    this.request?.unsubscribe();
    this.reset();
    this.made.set(null);
    this.focus(this.top);
  }

  askRevoke(id: string): void {
    if (this.busy()) return;
    this.error.set('');
    this.notice.set('');
    this.revoking.set(id);
    this.focus(this.confirmRevoke);
  }

  keep(): void {
    this.revoking.set(null);
    this.focus(this.top);
  }

  revoke(token: RunToken): void {
    if (this.busy()) return;
    const session = this.auth.token();
    this.error.set('');
    this.busy.set(true);
    this.request = this.run.revoke(token.id).pipe(finalize(() => this.busy.set(false))).subscribe({
      next: () => {
        if (this.auth.token() !== session) return;
        this.revoking.set(null);
        this.notice.set(`${token.readable ? `“${token.name}”` : 'The token'} is revoked and no longer works. If someone else may have had it, change the secrets it covered too.`);
        this.focus(this.top);
      },
      error: (failure) => {
        if (this.auth.token() !== session) return;
        const status = (failure as { status?: unknown } | null)?.status;
        if (status === 403 && runTokenFailure(failure)?.startsWith('browser_csrf')) {
          void this.sessions.refreshPresentation();
          this.error.set('This request was refused because the page was out of date. Try again.');
        } else if (status === 401) this.error.set('Your session expired. Sign in again.');
        else this.error.set('Keynest couldn’t confirm that this token is revoked. Try again.');
        this.focus(this.confirmRevoke);
      },
    });
  }

  private reset(): void {
    this.error.set('');this.notice.set('');this.copied.set('');
    this.making.set(false);this.checked.set(false);this.refused.set([]);this.revoking.set(null);
    this.name.set('');this.days.set(30);this.chosen.set([]);this.query.set('');
  }

  private focusProblem(): void {
    afterNextRender(() => this.host.nativeElement.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus(), { injector: this.injector });
  }

  private focus(target: () => ElementRef<HTMLElement> | undefined): void {
    if (this.destroyRef.destroyed) return;
    afterNextRender(() => target()?.nativeElement.focus(), { injector: this.injector });
  }
}
