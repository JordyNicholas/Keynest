import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { MatDialog } from '@angular/material/dialog';
import { EMPTY, Observable, Subscription, catchError, defer, finalize, from, map, of, switchMap, tap, throwError, timeout } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { AiKeyConfirmation } from '../../auth/browser-session.service';
import { API_BASE_URL } from '../../injectionTokens';
import { AiProviderOption, AiProviders, providerList } from '../ai-providers';
import { ConfirmAiKeyDialogComponent, ConfirmAiKeyPurpose } from './confirm-ai-key-dialog.component';

/** One saved key as the server lists it: never the key or part of it (ADR-0041 §1). */
export type SavedAiKey = { providerId: string; providerName: string; savedAt: string; lastUsedAt: string | null;
  refusedAt: string | null };

type Listing = { available?: unknown; secondFactor?: unknown; providers?: unknown; keys?: unknown; uses?: unknown;
  usesSince?: unknown; confirmation?: unknown };

const optionalText = (value: unknown) => (typeof value === 'string' ? value : null);

/** Keeps only well-formed keys, so nothing odd from the server reaches a label. */
function keyList(value: unknown): SavedAiKey[] {
  if (!Array.isArray(value)) return [];
  return value.filter((entry) => providerList([{ id: entry?.providerId, name: entry?.providerName }]).length > 0
    && typeof entry.savedAt === 'string').map((entry) => ({ providerId: entry.providerId, providerName: entry.providerName,
      savedAt: entry.savedAt, lastUsedAt: optionalText(entry.lastUsedAt), refusedAt: optionalText(entry.refusedAt) }));
}

function confirmationOf(value: unknown): AiKeyConfirmation | null {
  const found = value as Partial<AiKeyConfirmation> | null;
  return typeof found?.until === 'string' && typeof found.usesLeft === 'number'
    ? { until: found.until, usesLeft: found.usesLeft, saveUntil: optionalText(found.saveUntil) } : null;
}

function later(time: string | null | undefined): boolean {
  return !!time && Date.parse(time) > Date.now();
}

/** The server's fixed code in a failed answer. */
export function aiFailureCode(failure: unknown): string | undefined {
  const code = (failure as { error?: { error?: unknown } | null } | null)?.error?.error;
  return typeof code === 'string' ? code : undefined;
}

/** What went wrong with a request that used the saved key, by the server's code, or null when the key isn't why. */
export function savedKeyFailure(code: unknown, provider: string): string | null {
  switch (code) {
    case 'AI_PROVIDER_AUTH_FAILED':
      return `${provider} refused your saved key. Replace it in Account settings, or use another key once.`;
    case 'AI_SAVED_KEY_MISSING': return `Your saved ${provider} key is gone, so nothing was sent. Enter a key to use once.`;
    case 'AI_SAVED_KEY_UNAVAILABLE': return 'Keynest couldn’t open your saved key right now. Try again later, or use another key once.';
    case 'AI_SAVED_KEYS_DISABLED': case 'AI_KEY_SESSION_REQUIRED':
      return 'Saved keys are turned off on this Keynest server, so nothing was sent. Enter a key to use once.';
    case 'AI_KEY_CONFIRMATION_REQUIRED': return 'Keynest needs to confirm it’s you again, so nothing was sent. Try again.';
  }
  return null;
}

/** A date as the page writes it, or an empty string. */
export function keyDate(value: string | null): string {
  const date = value ? new Date(value) : null;
  return date && !Number.isNaN(date.getTime())
    ? date.toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' }) : '';
}

/**
 * ADR-0041: the owner's saved AI provider keys for the current session: what the server lists, saving and removing, and
 * asking once per session for a code or a passkey before a saved key is used. The key itself passes through only when
 * the owner saves it; it is never kept here and never comes back from the server.
 */
@Injectable({ providedIn: 'root' })
export class SavedAiKeys {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly dialogs = inject(MatDialog);
  private readonly ai = inject(AiProviders);
  private readonly url = `${inject(API_BASE_URL)}/account/ai-keys`;
  private session: string | undefined;
  private request?: Subscription;
  private confirmation: AiKeyConfirmation | null = null;
  /** A question is open or about to open, so a second press must not start another. */
  readonly asking = signal(false);
  readonly loaded = signal(false);
  readonly failed = signal(false);
  /** Whether this session can save and use keys: the server's switch is on and this is a browser session. */
  readonly available = signal(false);
  readonly secondFactor = signal(false);
  readonly providers = signal<AiProviderOption[]>([]);
  readonly keys = signal<SavedAiKey[]>([]);
  readonly uses = signal<{ count: number; since: string | null }>({ count: 0, since: null });
  /** The saved key that a request to the chosen provider can use, or null when the owner gives one. */
  readonly forChosen = computed(() => {
    const { id, needsKey } = this.ai.chosen() ?? {};
    return this.available() && needsKey ? this.keys().find((key) => key.providerId === id) ?? null : null;
  });

  /** Reads the list for the two AI forms. Bearer sessions can't use a saved key, so nothing is asked there. */
  loadForUse(): void {
    if (this.auth.browserCookie) this.load();
    else this.loaded.set(true);
  }

  /** Reads the list again. What this session already showed stays until the answer arrives. */
  load(): void {
    this.request?.unsubscribe();
    this.request = this.read().subscribe();
  }

  /** One read of the list, which ends without an error; nothing is shown once another session took over. */
  private read(): Observable<void> {
    const session = this.auth.token();
    if (session !== this.session) this.forget();
    this.session = session;
    if (!session) return of(undefined);
    return this.http.get<Listing>(this.url, { headers: this.auth.authHeaders() }).pipe(timeout(15000),
      map((body) => { if (this.auth.token() === session) this.show(body); }),
      catchError(() => {
        if (this.auth.token() === session) { this.failed.set(true);this.loaded.set(true); }
        return of(undefined);
      }));
  }

  private show(body: Listing | null): void {
    const first = !this.loaded();
    this.available.set(body?.available === true);
    this.secondFactor.set(body?.secondFactor === true);
    this.providers.set(providerList(body?.providers));
    this.keys.set(keyList(body?.keys));
    const uses = body?.uses;
    this.uses.set({ count: typeof uses === 'number' && uses > 0 ? uses : 0, since: optionalText(body?.usesSince) });
    this.confirmation = confirmationOf(body?.confirmation);
    // Only at first: a later answer must not change the provider under a key the owner is typing.
    if (first) this.startWithSavedKey();
    this.failed.set(false);
    this.loaded.set(true);
  }

  /** The AI forms start with the provider a usable key is saved for, or with none (ADR-0042 §1). */
  private startWithSavedKey(): void {
    // Not one for a server that is gone, which would leave the usable one unchosen.
    const usable = this.keys().find((key) => this.providers().some(({ id }) => id === key.providerId));
    this.ai.prefer(this.available() ? usable?.providerId ?? null : null);
  }

  /** Turning two-step sign-in off deleted every saved key (ADR-0041 §4). */
  deleted(): void {
    this.keys.set([]);
    this.startWithSavedKey();
    this.load();
  }

  private forget(): void {
    this.request?.unsubscribe();
    this.confirmation = null;
    this.loaded.set(false);
    this.failed.set(false);
    this.available.set(false);
    this.secondFactor.set(false);
    this.providers.set([]);
    this.keys.set([]);
    this.uses.set({ count: 0, since: null });
    this.ai.prefer(null);
  }

  /**
   * Sends a request that uses the saved key. The first one in a session asks for a code or a passkey, then goes on; it
   * completes with nothing when the owner closes that question. The server decides, so when it asks for the
   * confirmation that this tab thought it had, the owner is asked once and the request is sent again: the first one
   * reached no provider. {@code send} runs again then, so it must read everything it needs. Before asking, the list is
   * read once more, because another tab may have confirmed this session since.
   */
  use<T>(send: () => Observable<T>): Observable<T> {
    return this.confirmed('use', () => later(this.confirmation?.until) && this.confirmation!.usesLeft > 0,
      'AI_KEY_CONFIRMATION_REQUIRED', send).pipe(
      tap(() => { if (this.forChosen()?.refusedAt) this.load(); }),
      catchError((failure: unknown) => {
        // The list no longer describes this key: it was refused, removed or switched off.
        if (['AI_PROVIDER_AUTH_FAILED', 'AI_SAVED_KEY_MISSING', 'AI_SAVED_KEYS_DISABLED', 'AI_KEY_SESSION_REQUIRED']
          .includes(aiFailureCode(failure) ?? '')) this.load();
        return throwError(() => failure);
      }));
  }

  /**
   * Saves or replaces the key for a provider, after the owner proved the password with a code or a passkey in the last
   * five minutes. {@code takeKey} gives the key at the moment it is sent; it is read again after a second question.
   */
  save(providerId: string, takeKey: () => string): Observable<{ checked: boolean }> {
    return this.confirmed('save', () => later(this.confirmation?.saveUntil), 'AI_KEY_PROOF_REQUIRED', () =>
      this.http.post<{ checked?: unknown }>(this.url, { providerId },
        { headers: this.auth.authHeaders().set('X-Keynest-AI-Key', takeKey()) }).pipe(timeout(30000)))
      .pipe(map((answer) => ({ checked: answer?.checked === true })), tap(() => { this.ai.prefer(providerId);this.load(); }));
  }

  /** Removes a saved key. One that is already gone counts as removed. */
  remove(providerId: string): Observable<void> {
    return this.http.post(`${this.url}/${encodeURIComponent(providerId)}/remove`, {}, { headers: this.auth.authHeaders() })
      .pipe(timeout(15000), catchError((failure: unknown) => failure instanceof HttpErrorResponse && failure.status === 404
        && aiFailureCode(failure) === 'AI_SAVED_KEY_MISSING' ? of(null) : throwError(() => failure)),
      tap(() => {
        this.keys.update((keys) => keys.filter((key) => key.providerId !== providerId));
        // Without its key there is no reason to start with this provider (ADR-0042 §1).
        this.startWithSavedKey();
        this.load();
      }), map(() => undefined));
  }

  private confirmed<T>(purpose: ConfirmAiKeyPurpose, known: () => boolean, required: string, send: () => Observable<T>): Observable<T> {
    const afterAsking = (first: Observable<unknown>) => this.question(purpose, first, known)
      .pipe(switchMap((yes) => (yes ? send() : EMPTY)));
    return defer(() => {
      if (known()) return send();
      if (this.asking()) return EMPTY;
      return afterAsking(purpose === 'use' ? this.read() : of(undefined));
    }).pipe(catchError((failure: unknown) => {
      if (aiFailureCode(failure) !== required) return throwError(() => failure);
      this.confirmation = null;
      // Another request is already asking, so this one says that it needs it instead of opening a second question.
      if (this.asking()) return throwError(() => failure);
      return afterAsking(of(undefined));
    }));
  }

  /** Whether the owner may go on: at once when {@code first} shows a confirmation, or once the dialog got one. */
  private question(purpose: ConfirmAiKeyPurpose, first: Observable<unknown>, known: () => boolean): Observable<boolean> {
    return defer(() => {
      this.asking.set(true);
      const session = this.auth.token();
      return first.pipe(switchMap(() => {
        if (known()) return of(true);
        if (!session || this.auth.token() !== session) return of(false);
        const dialog = this.dialogs.open<ConfirmAiKeyDialogComponent, ConfirmAiKeyPurpose, AiKeyConfirmation | false>(
          ConfirmAiKeyDialogComponent, { id: 'confirm-ai-key', data: purpose, width: 'min(32rem, 94vw)', maxWidth: '94vw',
            ariaLabelledBy: 'confirm-ai-key-title', autoFocus: 'first-tabbable', restoreFocus: true });
        // The page that asked can go away first, and takes its question along.
        return from(dialog.afterClosed()).pipe(finalize(() => dialog.close()), map((confirmation) => {
          if (!confirmation || this.auth.token() !== session) return false;
          this.confirmation = confirmation;
          return true;
        }));
      }), finalize(() => this.asking.set(false)));
    });
  }
}
