import { CredentialKind, kindOf } from '../vault/credential-kinds';

/** The longest text that can be pasted (ADR-0045 §3). */
export const PASTE_MAX_LENGTH = 30000;
const MAX_NAMED = 5;
const MAX_NAME = 100;

/** POST /ai/breach/clean: the text with private details taken out, and how many of each kind. */
export type CleanedNotice = { text: string; unreadItems: number; sendLimit: number;
  removed: { links: number; emails: number; usernames: number; numbers: number; codes: number; names: number } };

export type Said = 'EXPOSED' | 'NOT_EXPOSED' | 'NOT_SAID';
export type Exposed = { passwords: Said; paymentDetails: Said; idNumbers: Said; contactDetails: Said };

/** POST /ai/breach/read: what the notice says, or the text cleaned again when it wasn't clean and nothing was sent. */
export type NoticeReading = { sent: boolean; cleaned?: CleanedNotice; found: boolean; reason?: string; sites?: string[];
  companies?: string[]; lastDay?: string; precision?: 'DAY' | 'MONTH' | 'YEAR'; exposed?: Exposed };

export type BreachSearch = { sites: string[]; companies: string[]; lastDay: string | null };
export type BreachRef = { id: string; label: string; changePasswordUrl?: string | null };
export type BreachStatus = 'CHANGE' | 'CHANGED_SINCE' | 'ADDED_SINCE' | 'NO_DATE';
export type AffectedItem = BreachRef & { username?: string | null; kind?: string; match: 'SITE' | 'NAME'; status: BreachStatus;
  lastChangedAt?: string | null; addedAt: string; sharedWith: BreachRef[] };

/** POST /vault/breach-check: the saved items at the sites and companies, never a secret. */
export type BreachReport = { searched: BreachSearch; affected: AffectedItem[]; uncheckedCount: number; notComparedCount: number };

const count = (many: number, one: string, more: string) => (many === 1 ? `1 ${one}` : `${many} ${more}`);

/** "Taken out: 2 links, 1 email address." */
export function removedText(removed: CleanedNotice['removed']): string {
  const parts = [
    removed.links && count(removed.links, 'link', 'links'),
    removed.emails && count(removed.emails, 'email address', 'email addresses'),
    removed.usernames && count(removed.usernames, 'username', 'usernames'),
    removed.numbers && count(removed.numbers, 'number', 'numbers'),
    removed.codes && count(removed.codes, 'code or password', 'codes or passwords'),
    removed.names && count(removed.names, 'name in a greeting', 'names in a greeting'),
  ].filter(Boolean);
  return parts.length ? `Taken out: ${parts.join(', ')}.` : 'Keynest found nothing to take out.';
}

/**
 * Only the spaces and empty lines that an edit leaves behind, written as the server writes them, so that deleting a
 * line doesn't make the text look changed to the server. Words are never touched here.
 */
export function tidyNotice(text: string): string {
  return text.replace(/\r\n?/g, '\n').replace(/ {2,}/g, ' ').replace(/ ?\n ?/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
}

/** The names in a field, separated by commas or line breaks. */
export function splitNames(value: string): string[] {
  return value.split(/[,;\n]/).map((name) => name.trim()).filter(Boolean);
}

/** The search for what the owner entered, or why it can't run. */
export function breachSearch(sites: string, companies: string, lastDay: string, today: string): BreachSearch | string {
  const siteNames = splitNames(sites);
  const companyNames = splitNames(companies);
  if (!siteNames.length && !companyNames.length) return 'Enter the website or the company first.';
  if (siteNames.length > MAX_NAMED || companyNames.length > MAX_NAMED) return 'Enter at most five websites and five companies.';
  if ([...siteNames, ...companyNames].some((name) => name.length > MAX_NAME)) return 'Keep each name to 100 characters.';
  const wrong = siteNames.find((site) => !/^[^\s]+\.[^\s.]{2,}/.test(site));
  if (wrong) return `“${wrong}” isn’t a website name. Write it like example.com, or enter it as the company.`;
  if (lastDay && lastDay > today) return 'The day can’t be in the future.';
  return { sites: siteNames, companies: companyNames, lastDay: lastDay || null };
}

/** What the notice says was exposed, in Keynest's own words. */
export function exposedAdvice(exposed: Exposed | undefined): string[] {
  const advice: string[] = [];
  if (exposed?.passwords === 'EXPOSED') advice.push('The email says passwords were exposed. Protected ones count too, so change yours.');
  if (exposed?.passwords === 'NOT_EXPOSED') advice.push('The email says passwords weren’t exposed. Changing yours is still the safe choice.');
  if (exposed?.paymentDetails === 'EXPOSED') advice.push('The email says payment details were exposed. Watch your statements, and ask your bank about a new card.');
  if (exposed?.idNumbers === 'EXPOSED') advice.push('The email says identity numbers were exposed. Look up what your country offers against identity fraud.');
  if (exposed?.contactDetails === 'EXPOSED') advice.push('The email says contact details were exposed. Expect more fake emails and calls that use them.');
  return advice;
}

/** Why the owner has to complete or check the date the notice gave. */
export function dateNote(reading: NoticeReading): string {
  if (!reading.lastDay) return 'The email gives no clear date. Enter the last day of the breach if you can find it.';
  if (reading.precision === 'MONTH') return 'The email gives only the month, so this is its last day so far.';
  if (reading.precision === 'YEAR') return 'The email gives only the year, so this is its last day so far.';
  return '';
}

/** Why nothing could be filled in, by the server's fixed reason. */
export function nothingRead(reason: unknown, provider: string): string {
  return reason === 'NO_COMPANY'
    ? `${provider} found no company or website in the text. Enter it below.`
    : `${provider} didn’t read this as a breach email. If it is one, enter the company and the date below.`;
}

/** A failed cleaning or reading in words, by the server's fixed code. */
export function noticeFailure(status: number, code: unknown, provider = 'The AI provider'): string {
  switch (code) {
    case 'AI_CREDENTIAL_REQUIRED': case 'AI_CREDENTIAL_INVALID': case 'AI_PROVIDER_AUTH_FAILED':
      return `${provider} did not accept this key. Enter a valid key with access to the configured model.`;
    case 'AI_DISABLED': return 'Reading breach emails is turned off on this Keynest server. Enter the company and the date below.';
    case 'AI_PROVIDER_UNSUPPORTED': return `${provider} isn’t set up on this Keynest server any more. Reload the page.`;
    case 'AI_INVALID_OUTPUT': return `Keynest couldn’t use ${provider}’s answer. Try again, or enter the company and the date below.`;
    case 'AI_RATE_LIMITED': case 'AI_CAPACITY_LIMITED':
      return 'Too many AI requests right now, or your key’s quota with the provider is used up. Try again later.';
    case 'AI_INVALID_REQUEST': case 'AI_REQUEST_TOO_LARGE':
      return 'Keynest can’t use this text. Shorten it, or enter the company and the date below.';
    case 'AI_TIMEOUT': return `${provider} took too long to answer. Try again.`;
  }
  if (status === 401) return 'Your session expired. Sign in again.';
  if (status === 403) return 'This request was refused. Reload the page and try again.';
  if (status === 429) return 'Too many requests. Wait a minute and try again.';
  return 'Keynest couldn’t read the email. Try again later, or enter the company and the date below.';
}

/** A failed search in words, by the server's fixed code. */
export function breachFailure(status: number, code: unknown): string {
  if (code === 'VAULT_BREACH_CHECK_INVALID') return 'Keynest can’t search for this. Check the website name, the company and the date.';
  if (code === 'VAULT_HEALTH_BUSY') return 'A password check is already running. Wait a few seconds and try again.';
  if (code === 'VAULT_ANCHOR_UNAVAILABLE')
    return 'Keynest could not confirm your vault against its records, so it searched nothing. Try again shortly, or ask whoever runs Keynest to check the vault.';
  return '';
}

const nouns: Readonly<Record<CredentialKind, string>> = { login: 'password', 'backup-passphrase': 'passphrase',
  'api-token': 'token', 'authenticator-key': 'authenticator key', 'recovery-codes': 'recovery codes' };

/** What to do about one item and why, by what Keynest knows about its dates. */
export function affectedAdvice(item: AffectedItem, date: (value: string) => string): string {
  const kind = kindOf(item.kind);
  const noun = nouns[kind];
  const these = kind === 'recovery-codes' ? 'these' : 'this';
  const act = kind === 'login' || kind === 'backup-passphrase' ? `Change ${these} ${noun}.`
    : `Replace ${these} ${noun} at the website, then here.`;
  const last = item.lastChangedAt ? `Last changed in Keynest on ${date(item.lastChangedAt)}`
    : `Added on ${date(item.addedAt)} and not changed in Keynest since`;
  switch (item.status) {
    case 'CHANGED_SINCE':
      return `Changed in Keynest on ${date(item.lastChangedAt ?? item.addedAt)}, after the breach.`
        + (kind === 'login' ? ' If you used the old password anywhere else, change it there too: Keynest doesn’t keep old passwords, so it can’t look for them.' : '');
    case 'ADDED_SINCE':
      return `${act} You added it to Keynest on ${date(item.addedAt)}, after the breach, so Keynest can’t tell how old it is.`;
    case 'NO_DATE': return `${act} ${last}. Without a date, Keynest can’t tell if that was before the breach.`;
    default: return `${act} ${last}.`;
  }
}
