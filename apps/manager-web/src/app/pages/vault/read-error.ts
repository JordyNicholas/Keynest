import { NOTHING_SAID, Needed, Refused, SiteSaid, Stated } from './fix-rules';

/**
 * ADR-0046 §4: a website's pasted error, which the owner's AI provider reads to fill in the form of fix-rules.ts. Which
 * text may go out, and what comes back. No Angular here, so plain specs can run it.
 */

/** The longest error the server takes. */
export const ERROR_TEXT_MAX_LENGTH = 1000;

/** POST /ai/rules/read-error: fixed fields and the rules Keynest wrote from them, or a fixed reason; no model text. */
export type ErrorReading = { found: boolean; reason?: 'NO_RULES' | 'UNREADABLE'; rules?: string;
  stated?: { [K in keyof Stated]?: unknown } };

// The server has the same rules in PastedError.java, tested with the same read-error-examples.json.
const labels = '(?:[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]{0,62})\\.){1,10}';
const site = `${labels}\\p{L}{2,24}`;
// Not "characters.Uppercase", which is two sentences without a space; or an IP address.
const host = `(?:${labels}(?:[\\p{Ll}\\p{Lo}]{2,24}|\\p{Lu}{2,24}|\\p{Lu}\\p{Ll}{1,2})|(?:[0-9]{1,3}\\.){3}[0-9]{1,3})(?![\\p{L}\\p{N}])`;
const email = new RegExp(`[\\p{L}\\p{N}][._%+'\\-]{0,10}@${site}`, 'u');
const link = new RegExp(`[a-zA-Z][a-zA-Z0-9+.\\-]{1,20}://|(?<![\\p{L}\\p{N}])[wW]{3}\\.[\\p{L}\\p{N}]|${host}(?::[0-9]{1,5})?(?:/|[?#][\\p{L}\\p{N}])`, 'u');

/** Whether the text holds an email address or a link; a plain site name such as acme.com is neither. */
export function holdsAddress(text: string): boolean {
  const plain = text.normalize('NFKC').replace(/\p{Cf}/gu, '');
  return email.test(plain) || link.test(plain);
}

/** Why the pasted error can't be sent, or null when it can. {@code secrets} are the form's password and username. */
export function errorTextProblem(text: string, secrets: readonly string[]): string | null {
  if (!text.trim()) return 'Paste the website’s error first.';
  if (text.length > ERROR_TEXT_MAX_LENGTH) return 'Keep the text to 1,000 characters. Paste only the error, not the whole page.';
  const lower = text.toLowerCase();
  if (secrets.some((value) => value.trim().length >= 4 && lower.includes(value.trim().toLowerCase()))) {
    return 'This text contains the password or username from this form. Take it out, then try again.';
  }
  return holdsAddress(text) ? 'This text contains an email address or a link. Take it out, then try again.' : null;
}

const count = (value: unknown) => typeof value === 'number' && Number.isInteger(value) ? String(value) : '';
const symbols = (value: unknown) => typeof value === 'string' ? value.replace(/[^!-/:-@[-`{-~]/g, '') : '';

/** What was read, as the form of fix-rules.ts holds it. Only the fields the form knows get in. */
export function saidFrom(stated: ErrorReading['stated']): SiteSaid {
  const read = stated ?? {};
  const kinds = ['lowercase', 'uppercase', 'digit', 'symbol'] as const;
  const needs: Needed[] = kinds.filter((kind) => read[kind] === 'REQUIRED');
  if (read.letterRequired === true) needs.push('letter');
  if (read.digitOrSymbolRequired === true) needs.push('digitOrSymbol');
  const refuses: Refused[] = kinds.filter((kind) => read[kind] === 'NOT_ALLOWED');
  if (read.spaces === 'NOT_ALLOWED') refuses.push('space');
  return { ...NOTHING_SAID, minLength: count(read.minLength), maxLength: count(read.maxLength), needs, refuses,
    refusedSymbols: read.symbolsAllowed === 'ANY_EXCEPT_LISTED' ? symbols(read.symbolsList) : '',
    onlySymbols: read.symbolsAllowed === 'ONLY_LISTED' ? symbols(read.symbolsList) : '',
    requiredSymbols: symbols(read.requiredSymbolsList), maxConsecutive: count(read.maxConsecutive) };
}

/** Why nothing was filled in, by the server's fixed reason. */
export function nothingRead(reason: unknown, provider: string): string {
  return reason === 'NO_RULES'
    ? `${provider} found no rule in this error that Keynest can set. Look for the rules on the website’s page. If the error says “too long”, enter a length below the one it refused. Otherwise make another password and try that.`
    : `${provider}’s answer contradicts itself, so Keynest set it aside. Try again, or fill in the form below.`;
}

/** A failed reading in words, by the server's fixed code. */
export function readErrorFailure(status: number, code: unknown, provider: string): string {
  switch (code) {
    case 'AI_CREDENTIAL_REQUIRED': case 'AI_CREDENTIAL_INVALID': case 'AI_PROVIDER_AUTH_FAILED':
      return `${provider} did not accept this key. Enter a valid key with access to the configured model.`;
    case 'AI_DISABLED': return 'Reading errors with AI is turned off on this Keynest server. Fill in the form below.';
    case 'AI_PROVIDER_UNSUPPORTED': return `${provider} isn’t set up on this Keynest server any more. Reload the page.`;
    case 'AI_INVALID_OUTPUT': return `Keynest couldn’t use ${provider}’s answer. Try again, or fill in the form below.`;
    case 'AI_RATE_LIMITED': case 'AI_CAPACITY_LIMITED':
      return 'Too many AI requests right now, or your key’s quota with the provider is used up. Try again later, or fill in the form below.';
    case 'AI_INVALID_REQUEST': case 'AI_REQUEST_TOO_LARGE':
      return 'Keynest can’t send this text. Paste only the error, without addresses or links, or fill in the form below.';
    case 'AI_TIMEOUT': return `${provider} took too long to answer. Try again, or fill in the form below.`;
  }
  if (status === 401) return 'Your session expired. Sign in again.';
  if (status === 403) return 'This request was refused. Reload the page and try again.';
  if (status === 429) return 'Too many tries in a short time. Wait a minute and try again.';
  return 'Keynest couldn’t read the error. Try again later, or fill in the form below.';
}
