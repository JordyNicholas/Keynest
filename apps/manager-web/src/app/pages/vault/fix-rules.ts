import { CharacterSets, policyViolations, setCharacters, SetMember } from '../tools/character-rules';
import { fieldLabel } from '../account/rule-changes';
import { itemRulesMessage } from './item-rules';

/**
 * ADR-0046: what a website said when it refused a password, as the owner puts it in a form, and what Keynest's own
 * correction of the item's rules comes to in plain words. No AI and no Angular here, so plain specs can run it.
 */

/** The kinds of character the form asks about. */
export type Kind = 'lowercase' | 'uppercase' | 'digit' | 'symbol';
/** What a website can ask for: one kind, or one of two. */
export type Needed = Kind | 'letter' | 'digitOrSymbol';
/** What a website can refuse altogether. */
export type Refused = Kind | 'space';

/** The form. Numbers stay text until they are checked, so a half-typed one is never sent. */
export type SiteSaid = {
  minLength: string;
  maxLength: string;
  needs: readonly Needed[];
  refuses: readonly Refused[];
  refusedSymbols: string;
  onlySymbols: string;
  requiredSymbols: string;
  maxConsecutive: string;
};

export const NOTHING_SAID: SiteSaid = { minLength: '', maxLength: '', needs: [], refuses: [], refusedSymbols: '',
  onlySymbols: '', requiredSymbols: '', maxConsecutive: '' };

export const neededLabels: readonly { id: Needed; label: string }[] = [
  { id: 'lowercase', label: 'A lowercase letter' },
  { id: 'uppercase', label: 'An uppercase letter' },
  { id: 'letter', label: 'A letter, either case' },
  { id: 'digit', label: 'A number' },
  { id: 'symbol', label: 'A symbol' },
  { id: 'digitOrSymbol', label: 'A number or a symbol' },
];

export const refusedLabels: readonly { id: Refused; label: string }[] = [
  { id: 'lowercase', label: 'Lowercase letters' },
  { id: 'uppercase', label: 'Uppercase letters' },
  { id: 'digit', label: 'Numbers' },
  { id: 'symbol', label: 'Any symbol' },
  { id: 'space', label: 'Spaces' },
];

/** The longest symbol list, and the largest length, the server takes. */
export const SYMBOLS_MAX_LENGTH = 200;
const MAX_LENGTH = 1024;
const MAX_RUN = 16;
const symbol = /[!-/:-@[-`{-~]/;

/** The `stated` part of POST /vault/item-rules/correct; a part left out says nothing. */
export type Stated = {
  minLength?: number;
  maxLength?: number;
  uppercase?: 'REQUIRED' | 'NOT_ALLOWED';
  lowercase?: 'REQUIRED' | 'NOT_ALLOWED';
  digit?: 'REQUIRED' | 'NOT_ALLOWED';
  symbol?: 'REQUIRED' | 'NOT_ALLOWED';
  letterRequired?: true;
  digitOrSymbolRequired?: true;
  symbolsAllowed?: 'ONLY_LISTED' | 'ANY_EXCEPT_LISTED';
  symbolsList?: string;
  requiredSymbolsList?: string;
  spaces?: 'NOT_ALLOWED';
  maxConsecutive?: number;
};

/** One set of rules in the parts the page shows; a part that says nothing is null or absent. */
export type RulesShape = { minLength?: number | null; maxLength?: number | null; characterSets: CharacterSets;
  maxConsecutive?: number | null };

export type GaveWay = 'LENGTH' | 'CHARACTERS' | 'SYMBOLS' | 'NOW_ALLOWED' | 'REQUIRED' | 'ALL';

/** The answer of POST /vault/item-rules/correct, all worked out by Keynest. */
export type RulesCorrection = {
  rules: string;
  changed: boolean;
  gaveWay: GaveWay[];
  /** The corrected rules by themselves. */
  item: RulesShape;
  /** What applies to the item now and what would apply, account rules included. */
  before: RulesShape;
  after: RulesShape;
  notKept: string[];
};

/** Why the form can't be sent, or null when it can. */
export function siteSaidError(said: SiteSaid): string | null {
  const lengths = [said.minLength, said.maxLength].map((value) => value.trim()).filter(Boolean);
  if (lengths.some((value) => !whole(value, MAX_LENGTH))) return 'Enter the length as a whole number from 1 to 1024.';
  const run = said.maxConsecutive.trim();
  if (run && !whole(run, MAX_RUN)) return 'Enter how many times a character may repeat as a whole number from 1 to 16.';
  const lists = [said.refusedSymbols, said.onlySymbols, said.requiredSymbols].map((value) => value.trim()).filter(Boolean);
  if (lists.some((value) => !symbol.test(value) || /[a-z0-9]/i.test(value))) {
    return 'Enter only the symbols themselves, one after another and without words, for example #%&.';
  }
  if (said.refusedSymbols.trim() && said.onlySymbols.trim()) {
    return 'Fill in either the symbols the website doesn’t accept or the only ones it accepts, not both.';
  }
  const clash = said.refuses.some((kind) => (said.needs as readonly string[]).includes(kind))
    || (said.refuses.includes('symbol') && lists.length > 0);
  if (clash) return 'The website can’t both need something and refuse it. Check what you ticked.';
  return Object.keys(stated(said)).length ? null : 'Say what the website complained about first.';
}

function whole(value: string, max: number): boolean {
  return /^[0-9]{1,4}$/.test(value) && Number(value) >= 1 && Number(value) <= max;
}

/** The form as the server takes it. Call it only when {@link siteSaidError} finds nothing. */
export function stated(said: SiteSaid): Stated {
  const use = (kind: Kind) => said.refuses.includes(kind) ? 'NOT_ALLOWED' as const
    : said.needs.includes(kind) ? 'REQUIRED' as const : undefined;
  const refused = said.refusedSymbols.trim();
  const only = said.onlySymbols.trim();
  const required = said.requiredSymbols.trim();
  const either = said.needs.includes('digitOrSymbol');
  const all: { [K in keyof Stated]: Stated[K] | undefined } = {
    minLength: said.minLength.trim() ? Number(said.minLength) : undefined,
    maxLength: said.maxLength.trim() ? Number(said.maxLength) : undefined,
    uppercase: use('uppercase'),
    lowercase: use('lowercase'),
    digit: use('digit'),
    // "One of these symbols" asks for a symbol by itself, unless a number would do as well.
    symbol: use('symbol') ?? (required && !either ? 'REQUIRED' : undefined),
    letterRequired: said.needs.includes('letter') || undefined,
    digitOrSymbolRequired: either || undefined,
    symbolsAllowed: only ? 'ONLY_LISTED' : refused ? 'ANY_EXCEPT_LISTED' : undefined,
    symbolsList: only || refused || undefined,
    requiredSymbolsList: required || undefined,
    spaces: said.refuses.includes('space') ? 'NOT_ALLOWED' : undefined,
    maxConsecutive: said.maxConsecutive.trim() ? Number(said.maxConsecutive) : undefined,
  };
  return Object.fromEntries(Object.entries(all).filter(([, value]) => value !== undefined)) as Stated;
}

const kinds: readonly { name: string; one: string; has: RegExp }[] = [
  { name: 'lowercase letters', one: 'a lowercase letter', has: /[a-z]/ },
  { name: 'uppercase letters', one: 'an uppercase letter', has: /[A-Z]/ },
  { name: 'numbers', one: 'a number', has: /[0-9]/ },
  { name: 'symbols', one: 'a symbol', has: symbol },
  { name: 'spaces', one: 'a space', has: / / },
];

const characters = (members: readonly SetMember[]) => [...setCharacters(members)];

/** What is in `from` and not in `other`: whole kinds by name, single characters as themselves. */
function missing(from: string[], other: string[]): string {
  const parts: string[] = [];
  for (const kind of kinds) {
    const gone = from.filter((character) => kind.has.test(character) && !other.includes(character));
    if (!gone.length) continue;
    const whole = !other.some((character) => kind.has.test(character));
    parts.push(whole || kind.name === 'spaces' ? kind.name : gone.join(' '));
  }
  return parts.join(', ');
}

/** A required group in words; symbols are named one by one when only some of the allowed ones count. */
function needed(group: readonly SetMember[], allowed: string[]): string {
  const members = characters(group);
  const present = kinds.filter((kind) => members.some((character) => kind.has.test(character)));
  const names = present.map((kind) => {
    if (kind.name !== 'symbols') return kind.one;
    const own = members.filter((character) => symbol.test(character));
    return own.length === allowed.filter((character) => symbol.test(character)).length ? kind.one : `one of ${own.join(' ')}`;
  });
  const letters = names.includes('a lowercase letter') && names.includes('an uppercase letter');
  return (letters ? ['a letter', ...names.slice(2)] : names).join(' or ');
}

/** What changes for the item, one line each, account rules included. */
export function correctionChanges(answer: RulesCorrection): string[] {
  const { before, after } = answer;
  const lines: string[] = [];
  if (before.minLength !== after.minLength) lines.push(`Shortest length: ${before.minLength ?? 'none'} → ${after.minLength ?? 'none'}`);
  if (before.maxLength !== after.maxLength) lines.push(`Longest length: ${before.maxLength ?? 'none'} → ${after.maxLength ?? 'none'}`);
  const had = characters(before.characterSets.allowed);
  const has = characters(after.characterSets.allowed);
  const gone = missing(had, has);
  const added = missing(has, had);
  if (gone) lines.push(`No longer used: ${gone}`);
  if (added) lines.push(`Now used: ${added}`);
  const old = (before.characterSets.required ?? []).map((group) => needed(group, had));
  const now = (after.characterSets.required ?? []).map((group) => needed(group, has));
  const more = now.filter((name) => !old.includes(name));
  const less = old.filter((name) => !now.includes(name));
  if (more.length) lines.push(`Now always includes: ${more.join(', ')}`);
  if (less.length) lines.push(`No longer always includes: ${less.join(', ')}`);
  const run = (limit?: number | null) => limit ? `at most ${limit}` : 'no limit';
  if ((before.maxConsecutive ?? null) !== (after.maxConsecutive ?? null)) {
    lines.push(`The same character in a row: ${run(before.maxConsecutive)} → ${run(after.maxConsecutive)}`);
  }
  // The server compares the rules themselves; words that can't tell two apart must not hide that something changes.
  if (answer.changed && !lines.length && !answer.gaveWay.length) lines.push('Which characters a password must include. The Password Rules text below has them.');
  return lines;
}

const gaveWayText: Record<GaveWay, string> = {
  LENGTH: 'The old length limits contradict the website’s, so the website’s replace them.',
  CHARACTERS: 'The old rules allowed nothing that the website accepts, so the website’s characters replace them.',
  SYMBOLS: 'The old rules allowed none of the symbols the website accepts, so the website’s replace them.',
  NOW_ALLOWED: 'The old rules didn’t allow something the website needs, so it is allowed now.',
  REQUIRED: 'The old rules needed something the website doesn’t accept, so they no longer ask for it.',
  ALL: 'No password could meet the old rules and the website’s, so only the website’s are left.',
};

/** What had to give way in the old rules, in words. */
export function gaveWayLines(answer: RulesCorrection): string[] {
  return answer.gaveWay.map((code) => gaveWayText[code] ?? 'An old rule contradicts the website’s, so it is gone.');
}

/** Account rules that the corrected ones are weaker than; character sets that differ aren't weaker as such. */
export function weakerThanAccount(answer: RulesCorrection): string[] {
  return answer.notKept.filter((field) => field !== 'characterSets').map(fieldLabel);
}

/**
 * ADR-0046 §2: whether the corrected rules would still allow the password in the form. Checked in the browser only, and
 * without the account's rules, which the website doesn't know.
 */
export function stillFits(password: string, answer: RulesCorrection): boolean {
  const { item } = answer;
  return Boolean(password) && policyViolations(password, {
    minLength: item.minLength ?? 1, maxLength: item.maxLength ?? Number.MAX_SAFE_INTEGER,
    requireUpper: false, requireLower: false, requireDigit: false, requireSymbol: false, minCategories: 0,
    excludeAmbiguous: false, forbidWhitespace: false, forbidUsernameSubstring: false, bannedSubstrings: [],
    characterSets: item.characterSets, maxConsecutive: item.maxConsecutive ?? null,
  }).length === 0;
}

const failures: Record<string, string> = {
  'item_rules.nothing_stated': 'Say what the website complained about first.',
  'item_rules.contradicts': 'These answers contradict each other, for example a shortest length above the longest. Check them against the error.',
  'item_rules.switched_off': itemRulesMessage('item_rules.switched_off'),
  'item_rules.cannot_apply': 'No password can meet this together with your account rules. Check it against the error.',
};

/** A failed correction in words, by the server's fixed code. */
export function correctionFailure(status: number, violation: unknown): string {
  if (typeof violation === 'string') {
    return failures[violation] ?? `Keynest can’t read the rules this item has in the form now. ${itemRulesMessage(violation)}`;
  }
  if (status === 401) return 'Your session expired. Sign in again.';
  if (status === 403) return 'This request was refused. Reload the page and try again.';
  if (status === 429) return 'Too many tries in a short time. Wait a minute and try again.';
  if (status === 400 || status === 413) return 'Keynest can’t use these answers. Check them and try again.';
  return 'Could not correct the rules. Try again later.';
}
