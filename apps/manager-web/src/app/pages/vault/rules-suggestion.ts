import { HttpClient } from '@angular/common/http';
import { Injectable, computed, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { AiProviders } from '../ai-providers';
import { API_BASE_URL } from '../../injectionTokens';
import type { ConvertedPolicy } from '../account/password-policy-settings.component';
import { fieldLabel } from '../account/rule-changes';
import { describeSet } from '../tools/password-policy-checks';

/** The longest pasted text the server takes (ADR-0039 §2). */
export const SUGGEST_TEXT_MAX_LENGTH = 2048;
/** ADR-0032's floor: rules that allow shorter passwords get a warning. */
export const SHORT_PASSWORD_FLOOR = 8;

/** POST /ai/rules/suggest: Keynest's own rules string and what it computed from it; never the model's text. */
export type RulesSuggestionAnswer = { found: boolean; rules?: string | null; converted?: ConvertedPolicy | null;
  reason?: 'NO_RULES' | 'UNREADABLE' | 'NOT_USABLE' };

/** What the page shows about a suggestion, all computed by Keynest. */
export type SuggestionNotes = { lines: string[]; weaker: string[]; notCarried: string[]; short: boolean };

/**
 * Why pasted text can't be sent, or null when it can. ADR-0039 §2 step 3: the browser refuses text that contains the
 * form's password or username (ignoring case) when that value has at least 4 characters.
 */
export function suggestTextError(text: string, secrets: readonly string[]): string | null {
  const trimmed = text.trim();
  if (!trimmed) return 'Paste the website’s password rules first.';
  if (text.length > SUGGEST_TEXT_MAX_LENGTH) return 'Keep the text to 2,048 characters.';
  const lower = text.toLowerCase();
  if (secrets.some((value) => value.trim().length >= 4 && lower.includes(value.trim().toLowerCase()))) {
    return 'This text contains the password or username from this form. Remove it before asking for a suggestion.';
  }
  return null;
}

/** The suggested rules in plain words, with what is weaker than the account rules and what can't be carried. */
export function suggestionNotes(answer: RulesSuggestionAnswer): SuggestionNotes {
  const rules = answer.converted?.rules;
  const lines: string[] = [];
  if (rules) {
    lines.push(`Length: ${rules.minLength} to ${rules.maxLength} characters`);
    const required = [rules.requireLower && 'a lowercase letter', rules.requireUpper && 'an uppercase letter',
      rules.requireDigit && 'a number', rules.requireSymbol && 'a symbol'].filter(Boolean);
    if (required.length) lines.push(`Needs ${required.join(', ')}`);
    // The site's own character rules: which characters it allows and which groups each password must include.
    const sets = rules.characterSets;
    if (sets?.allowed.length) lines.push(`Allows only ${describeSet(sets.allowed)}`);
    for (const group of sets?.required ?? []) lines.push(`Must include ${describeSet(group)}`);
    if (rules.maxConsecutive) lines.push(`At most ${rules.maxConsecutive} of the same character in a row`);
  }
  return {
    lines,
    // The account's character sets give way to the site's even when the site's are stricter, so they aren't listed.
    weaker: (answer.converted?.notKept ?? []).filter((field) => field !== 'characterSets').map(fieldLabel),
    notCarried: (answer.converted?.notCarried ?? []).map(fieldLabel),
    short: !!rules && rules.minLength < SHORT_PASSWORD_FLOOR,
  };
}

/** Why a suggestion found nothing, in words, by the server's fixed reason; {@code provider} names the provider. */
export function suggestionNone(reason: unknown, provider = 'The AI provider'): string {
  switch (reason) {
    case 'NO_RULES': return `${provider} found no password rules in this text. Check that you pasted the rules, or type them instead.`;
    case 'UNREADABLE': return `${provider} answered with rules Keynest couldn’t read, so Keynest set them aside. Try again, or type the rules.`;
    case 'NOT_USABLE': return 'Keynest read the suggested rules but can’t use them for an item. You can type them instead.';
  }
  return 'Keynest couldn’t turn this text into rules. You can type them instead.';
}

/** A suggestion failure in words, by the server's fixed code; {@code provider} names the chosen provider. */
export function suggestionFailure(status: number, code: unknown, provider = 'The AI provider'): string {
  switch (code) {
    case 'AI_CREDENTIAL_REQUIRED': case 'AI_CREDENTIAL_INVALID': case 'AI_PROVIDER_AUTH_FAILED':
      return `${provider} did not accept this key. Enter a valid key with access to the configured model.`;
    case 'AI_DISABLED': return 'Rule suggestions are turned off on this Keynest server.';
    case 'AI_PROVIDER_UNSUPPORTED': return `${provider} isn’t set up on this Keynest server any more. Reload the page.`;
    case 'AI_INVALID_OUTPUT': return 'Keynest couldn’t turn this text into rules. You can type them instead.';
    case 'AI_RATE_LIMITED': case 'AI_CAPACITY_LIMITED':
      return 'Too many AI requests right now, or your key’s quota with the provider is used up. Try again later.';
    case 'AI_INVALID_REQUEST': case 'AI_REQUEST_TOO_LARGE':
      return 'Keynest can’t send this text. Remove unusual characters and keep it under 2,048 characters.';
    case 'AI_TIMEOUT': return `${provider} took too long to answer. Try again.`;
  }
  if (status === 401) return 'Your session expired. Sign in again.';
  if (status === 403) return 'This request was refused. Reload the page and try again.';
  return 'Could not get a suggestion. Try again later.';
}

/**
 * ADR-0039 §2: whether this server offers rules suggested from pasted text, and the request itself, sent to the provider
 * the owner chose (ADR-0040 §3).
 */
@Injectable({ providedIn: 'root' })
export class RulesSuggestion {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly ai = inject(AiProviders);
  readonly offered = computed(() => this.ai.rulesSuggest());
  /** Whether the server has said what it offers, or couldn't. */
  readonly loaded = this.ai.loaded;
  readonly providers = this.ai.providers;
  readonly provider = this.ai.chosen;

  /** Reads what the server offers for the current session, once. */
  check(): void {
    this.ai.check();
  }

  choose(id: string): void {
    this.ai.choose(id);
  }

  /**
   * One request, with the key given for it, with the owner's saved key when {@code key} is null (ADR-0041 §5), or with
   * none when it is undefined, for a server that needs none (ADR-0042 §4).
   */
  suggest(text: string, key: string | null | undefined, providerId = this.provider()?.id): Observable<RulesSuggestionAnswer> {
    const body = { providerId, text };
    const headers = this.auth.authHeaders();
    return this.http.post<RulesSuggestionAnswer>(`${this.apiBaseUrl}/ai/rules/suggest`,
      key === null ? { ...body, savedKey: true } : body,
      { headers: key == null ? headers : headers.set('X-Keynest-AI-Key', key) });
  }
}
