import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Injectable, inject, signal } from '@angular/core';
import { Observable, Subscription, catchError, map, of, tap, throwError, timeout } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';

export type RunVariable = { name: string; itemId: string };

/** One token as the server lists it: never the token itself (ADR-0043 §5). */
export type RunToken = { id: string; readable: boolean; name: string; variables: RunVariable[]; createdAt: string;
  expiresAt: string; lastUsedAt: string | null; uses: number };

/** What a new token covers, before the owner proved who they are. */
export type RunTokenRequest = { name: string; expiresInDays: number; variables: RunVariable[] };

export type RunTokenProof = { password: string; code?: string; passkey?: string };

/** A new token. The server sends it in this one answer only. */
export type NewRunToken = { token: string; name: string; expiresAt: string };

type Listing = { available?: unknown; secondFactor?: unknown; limit?: unknown; tokens?: unknown };

const text = (value: unknown) => (typeof value === 'string' ? value : '');

/** Keeps only well-formed entries, so nothing odd from the server reaches the page. */
function tokenOf(value: unknown): RunToken | null {
  const entry = value as Partial<Record<keyof RunToken, unknown>> | null;
  if (!text(entry?.id) || !text(entry?.createdAt) || !text(entry?.expiresAt)) return null;
  const variables = Array.isArray(entry!.variables) ? entry!.variables : [];
  return { id: text(entry!.id), readable: entry!.readable === true, name: text(entry!.name),
    variables: variables.map((variable) => ({ name: text(variable?.name), itemId: text(variable?.itemId) }))
      .filter((variable) => variable.name && variable.itemId),
    createdAt: text(entry!.createdAt), expiresAt: text(entry!.expiresAt), lastUsedAt: text(entry!.lastUsedAt) || null,
    uses: typeof entry!.uses === 'number' && entry!.uses > 0 ? entry!.uses : 0 };
}

/** The server's fixed code in a failed answer. */
export function runTokenFailure(failure: unknown): string | undefined {
  const code = (failure as { error?: { error?: unknown } | null } | null)?.error?.error;
  return typeof code === 'string' ? code : undefined;
}

/**
 * ADR-0043 §5: the owner's run tokens for the current session: what the server lists, making one and revoking one. A new
 * token passes through once, to the page that shows it, and is never kept here.
 */
@Injectable({ providedIn: 'root' })
export class RunTokens {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly url = `${inject(API_BASE_URL)}/account/run-tokens`;
  private session: string | undefined;
  private request?: Subscription;
  readonly loaded = signal(false);
  readonly failed = signal(false);
  /** Whether this session can make tokens: the server's switch is on and this is a browser session. */
  readonly available = signal(false);
  readonly secondFactor = signal(false);
  readonly limit = signal(0);
  readonly tokens = signal<RunToken[]>([]);

  /** Reads the list again. What this session already showed stays until the answer arrives. */
  load(): void {
    this.request?.unsubscribe();
    const session = this.auth.token();
    if (session !== this.session) this.forget();
    this.session = session;
    if (!session) return;
    this.request = this.http.get<Listing>(this.url, { headers: this.auth.authHeaders() }).pipe(timeout(15000)).subscribe({
      next: (body) => { if (this.auth.token() === session) this.show(body); },
      error: () => { if (this.auth.token() === session) { this.failed.set(true);this.loaded.set(true); } },
    });
  }

  private show(body: Listing | null): void {
    this.available.set(body?.available === true);
    this.secondFactor.set(body?.secondFactor === true);
    this.limit.set(typeof body?.limit === 'number' ? body.limit : 0);
    this.tokens.set((Array.isArray(body?.tokens) ? body.tokens : []).map(tokenOf).filter((token) => token !== null));
    this.failed.set(false);
    this.loaded.set(true);
  }

  private forget(): void {
    this.loaded.set(false);
    this.failed.set(false);
    this.available.set(false);
    this.secondFactor.set(false);
    this.limit.set(0);
    this.tokens.set([]);
  }

  make(request: RunTokenRequest, proof: RunTokenProof): Observable<NewRunToken> {
    return this.http.post<{ token?: unknown; details?: unknown }>(this.url, { ...request, ...proof },
      { headers: this.auth.authHeaders() }).pipe(timeout(30000), map((body) => {
        const token = text(body?.token);
        const details = tokenOf(body?.details);
        if (!token || !details) throw { status: 0 };
        return { token, name: details.name, expiresAt: details.expiresAt };
      }), tap(() => this.load()));
  }

  /** Ends a token at once. One that is already gone counts as revoked. */
  revoke(id: string): Observable<void> {
    return this.http.post(`${this.url}/${encodeURIComponent(id)}/revoke`, {}, { headers: this.auth.authHeaders() })
      .pipe(timeout(15000), catchError((failure: unknown) => failure instanceof HttpErrorResponse && failure.status === 404
        && runTokenFailure(failure) === 'RUN_TOKEN_MISSING' ? of(null) : throwError(() => failure)),
      tap(() => { this.tokens.update((tokens) => tokens.filter((token) => token.id !== id));this.load(); }),
      map(() => undefined));
  }
}
