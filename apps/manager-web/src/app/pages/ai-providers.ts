import { HttpClient } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { AuthService } from '../auth/auth.service';
import { API_BASE_URL } from '../injectionTokens';

/** An AI provider this Keynest server offers, as GET /account/password-policy names it (ADR-0040 §2). */
export type AiProviderOption = { id: string; name: string };

/** ADR-0040 §3: Google's free-tier terms let it use and review what is sent. */
const FREE_TIER_NOTE = 'On Gemini’s free tier, Google may use what you send to improve its products and people may '
  + 'review it';

/** The free-tier note for a provider, or null when it has none. {@code ending} finishes the sentence. */
export function freeTierNote(provider: AiProviderOption | null, ending = '.'): string | null {
  return provider?.id === 'gemini' ? FREE_TIER_NOTE + ending : null;
}

/** Keeps only well-formed entries, so nothing odd from the server reaches a label. */
export function providerList(value: unknown): AiProviderOption[] {
  if (!Array.isArray(value)) return [];
  return value.filter((entry): entry is AiProviderOption => typeof entry?.id === 'string'
    && /^[a-z0-9-]{1,32}$/.test(entry.id) && typeof entry?.name === 'string' && entry.name.length > 0
    && entry.name.length <= 40).map(({ id, name }) => ({ id, name }));
}

/**
 * Which AI providers this server offers and whether it offers rules suggested from pasted text (ADR-0039 §2,
 * ADR-0040 §2), read once per session from the account rules answer, with the owner's choice of provider for the
 * session.
 */
@Injectable({ providedIn: 'root' })
export class AiProviders {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private checkedFor: string | null | undefined;
  private readonly chosenId = signal<string | null>(null);
  private readonly preferredId = signal<string | null>(null);
  readonly loaded = signal(false);
  readonly failed = signal(false);
  readonly providers = signal<AiProviderOption[]>([]);
  readonly rulesSuggest = signal(false);
  /** The chosen provider; before a choice, the one with a saved key, or else the first one offered. */
  readonly chosen = computed(() => {
    const list = this.providers();
    const named = (id: string | null) => list.find((provider) => provider.id === id);
    return named(this.chosenId()) ?? named(this.preferredId()) ?? list[0] ?? null;
  });

  choose(id: string): void {
    this.chosenId.set(id);
  }

  /** The provider to start with while the owner hasn't chosen one: the one they saved a key for (ADR-0041 §9). */
  prefer(id: string | null): void {
    this.preferredId.set(id);
  }

  /** Reads what this server offers for the current session, once. */
  check(): void {
    const session = this.auth.token();
    if (session === this.checkedFor) return;
    this.checkedFor = session;
    this.chosenId.set(null);
    this.loaded.set(false);
    this.failed.set(false);
    this.providers.set([]);
    this.rulesSuggest.set(false);
    if (!session) return;
    this.http.get<{ aiRulesSuggest?: boolean; aiProviders?: unknown }>(`${this.apiBaseUrl}/account/password-policy`,
      { headers: this.auth.authHeaders() }).subscribe({
      next: (policy) => {
        if (this.auth.token() !== session) return;
        const list = providerList(policy.aiProviders);
        this.providers.set(list);
        this.rulesSuggest.set(policy.aiRulesSuggest === true && list.length > 0);
        this.loaded.set(true);
      },
      // A failed read is tried again the next time a page asks.
      error: () => {
        if (this.checkedFor !== session) return;
        this.checkedFor = undefined;
        this.failed.set(true);
        this.loaded.set(true);
      },
    });
  }
}
