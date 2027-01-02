import { HttpClient } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { AuthService } from '../auth/auth.service';
import { API_BASE_URL } from '../injectionTokens';

/** What a provider does with the text, in Keynest's words from the provider's own pages (ADR-0042 §5). */
export type AiProviderNotice = { company: string; training: string; keeps: string; place: string; terms: string; checkedOn: string };

/** Where a server the operator added runs, as the operator set it (ADR-0042 §4). */
export type OwnServerNetwork = 'private' | 'public';

/**
 * An AI provider this Keynest server offers, as GET /account/password-policy names it (ADR-0040 §2), with its model,
 * whether that pair passed the success test with a real key, and its data notice (ADR-0042 §5 and §6).
 * A server the operator added has a network instead of a notice, and may need no key.
 */
export type AiProviderOption = { id: string; name: string; model: string; tried: boolean; needsKey: boolean;
  /** Whether Keynest asks the provider about a key before saving it (ADR-0041 §4). */
  checksKey: boolean;
  ownServer: OwnServerNetwork | null; notice: AiProviderNotice | null };

const sentence = (value: unknown): value is string => typeof value === 'string' && value.length > 0 && value.length <= 300;

/** The notice when every part is there and its link is a web address, or null. */
function noticeOf(value: unknown): AiProviderNotice | null {
  const { company, training, keeps, place, terms, checkedOn } = (value ?? {}) as Partial<Record<keyof AiProviderNotice, unknown>>;
  return sentence(company) && sentence(training) && sentence(keeps) && sentence(place) && sentence(terms)
    && terms.startsWith('https://') && typeof checkedOn === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(checkedOn)
    ? { company, training, keeps, place, terms, checkedOn } : null;
}

/** Keeps only well-formed entries, so nothing odd from the server reaches a label. */
export function providerList(value: unknown): AiProviderOption[] {
  if (!Array.isArray(value)) return [];
  return value.filter((entry): entry is AiProviderOption => typeof entry?.id === 'string'
    && /^[a-z0-9-]{1,32}$/.test(entry.id) && typeof entry?.name === 'string' && entry.name.length > 0
    && entry.name.length <= 40).map((entry) => ({ id: entry.id, name: entry.name,
      model: typeof entry.model === 'string' ? entry.model : '', tried: entry.tried === true,
      // Only an explicit no: an older server doesn't say, and all of its providers need a key. The same for its check.
      needsKey: (entry as { needsKey?: unknown }).needsKey !== false,
      checksKey: (entry as { checksKey?: unknown }).checksKey !== false,
      ownServer: entry.ownServer === 'private' || entry.ownServer === 'public' ? entry.ownServer : null, notice: noticeOf(entry.notice) }));
}

/**
 * Which AI providers this server offers and whether it offers rules suggested from pasted text (ADR-0039 §2,
 * ADR-0040 §2), reading a website's pasted error (ADR-0046 §1) and reading a pasted breach notice (ADR-0045 §6), read once per session from the account rules answer,
 * with the owner's choice of provider for the session.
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
  readonly rulesError = signal(false);
  readonly breachHelper = signal(false);
  /**
   * The chosen provider; before a choice, the one with a saved key, or the only one offered. With more than one and no
   * saved key it is null: the owner chooses, after seeing where the text goes (ADR-0042 §1).
   */
  readonly chosen = computed(() => {
    const list = this.providers();
    const named = (id: string | null) => list.find((provider) => provider.id === id);
    return named(this.chosenId()) ?? named(this.preferredId()) ?? (list.length === 1 ? list[0] : null);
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
    this.rulesError.set(false);
    this.breachHelper.set(false);
    if (!session) return;
    this.http.get<{ aiRulesSuggest?: boolean; aiRulesError?: boolean; aiBreachHelper?: boolean; aiProviders?: unknown }>(`${this.apiBaseUrl}/account/password-policy`,
      { headers: this.auth.authHeaders() }).subscribe({
      next: (policy) => {
        if (this.auth.token() !== session) return;
        const list = providerList(policy.aiProviders);
        this.providers.set(list);
        this.rulesSuggest.set(policy.aiRulesSuggest === true && list.length > 0);
        this.rulesError.set(policy.aiRulesError === true && list.length > 0);
        this.breachHelper.set(policy.aiBreachHelper === true && list.length > 0);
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
