/**
 * An owner's own password rules for one Vault item (ADR-0032 §4, §5): a Password Rules string, read from a page by the
 * browser companion or typed, that applies to one website-password item only after the owner confirms it. The server
 * parses it again and decides whether it applies; these checks only keep obviously bad input off the request.
 */

/** The longest rules string, the server parser's own limit. */
export const ITEM_RULES_MAX_LENGTH = 2048;

/** The rules as the server stores them (trimmed), or null when blank. */
export function normalizeItemRules(raw: string): string | null {
  const rules = raw.trim();
  return rules ? rules : null;
}

/** Why a typed rules string cannot be sent, or null when it can. */
export function itemRulesInputError(raw: string): string | null {
  const rules = normalizeItemRules(raw);
  if (!rules) return 'Enter the site’s rules first, for example: minlength: 8; maxlength: 12;';
  if (rules.length > ITEM_RULES_MAX_LENGTH) return `Keep the rules to ${ITEM_RULES_MAX_LENGTH} characters.`;
  if (!/^[\x20-\x7e]+$/.test(rules)) return 'Use only plain letters, digits, spaces and punctuation in the rules.';
  return null;
}

const ruleMessages = new Map([
  ['item_rules.listed_site', 'This website is on the shared list of site rules, so Keynest uses the rules listed for it.'],
  ['item_rules.switched_off', 'Websites’ own rules are turned off in Account settings, so your account rules apply.'],
  ['item_rules.needs_https', 'Rules for one item need an https website address.'],
  ['item_rules.not_login', 'Only website passwords can have their own rules.'],
  ['item_rules.needs_new_password', 'An item’s own rules change only together with a new password.'],
  ['item_rules.cannot_apply', 'No password can meet these rules together with your account rules.'],
  ['item_rules.too_short_to_generate', 'These rules allow fewer than 8 characters, which is shorter than Keynest generates. Enter the password you chose on the site instead.'],
  ['item_rules.not_ascii', 'Use only plain letters, digits, spaces and punctuation in the rules.'],
  ['rules.too_long', `Keep the rules to ${ITEM_RULES_MAX_LENGTH} characters.`],
  ['rules.empty', 'Enter the site’s rules first.'],
  ['rules.unknown_property', 'The rules use a word Keynest does not know. Use required, allowed, max-consecutive, minlength and maxlength.'],
  ['rules.unsupported_property', 'The rules use a property Keynest does not support.'],
  ['rules.unknown_class', 'The rules name a character class Keynest does not know. Use upper, lower, digit, special, ascii-printable or a set in [ ].'],
  ['rules.length_conflict', 'The minimum length is longer than the maximum.'],
]);

/** Plain words for a refused rules string: the server's codes are `item_rules.*` or the parser's `rules.*`. */
export function itemRulesMessage(code: unknown): string {
  if (typeof code !== 'string') return 'Keynest could not use these rules.';
  return ruleMessages.get(code)
    ?? (code.startsWith('rules.') ? 'Keynest could not read these rules. Check the spelling and the semicolons between rules.' : 'Keynest could not use these rules.');
}

/** The browser companion's hand-off (ADR-0032 §3): what one press read from one page. */
export type CompanionReading = {
  /** The page's origin, as the extension took it from the tab: `https://host[:port]`, or `http://localhost[:port]`. */
  origin: string;
  /** One entry per password field with rules: its form's name, if any, and the rules as a Password Rules string. */
  fields: { form: string | null; rules: string }[];
};

export const COMPANION_READING = 'keynest-companion-reading';
export const COMPANION_READY = 'keynest-companion-ready';
export const COMPANION_VERSION = 1;
/** A reading is used only within 5 minutes of the press that made it (ADR-0032 §3). */
export const READING_MAX_AGE_MS = 5 * 60 * 1000;
const MAX_FIELDS = 10;
const ORIGIN = /^(https:\/\/[a-z0-9.-]+(:\d{1,5})?|http:\/\/localhost(:\d{1,5})?)$/;

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value) && Object.getPrototypeOf(value) === Object.prototype;
}

function hasOnlyKeys(value: Record<string, unknown>, keys: string[]): boolean {
  const own = Object.keys(value);
  return own.length === keys.length && own.every((key) => keys.includes(key));
}

/**
 * A reading from a message's data, or null. The shape is exact: the type and version, the origin, `readAt` within the
 * last 5 minutes by this clock (a minute of skew allowed), and 1 to 10 fields of printable ASCII rules.
 */
export function parseCompanionReading(data: unknown, now: number): CompanionReading | null {
  if (!isPlainObject(data) || !hasOnlyKeys(data, ['type', 'version', 'origin', 'readAt', 'fields'])) return null;
  if (data['type'] !== COMPANION_READING || data['version'] !== COMPANION_VERSION) return null;
  const origin = data['origin'];
  const readAt = data['readAt'];
  const fields = data['fields'];
  if (typeof origin !== 'string' || origin.length > 300 || !ORIGIN.test(origin)) return null;
  if (typeof readAt !== 'number' || !Number.isFinite(readAt) || readAt < now - READING_MAX_AGE_MS || readAt > now + 60_000) return null;
  if (!Array.isArray(fields) || fields.length < 1 || fields.length > MAX_FIELDS) return null;
  const parsed: CompanionReading['fields'] = [];
  for (const field of fields) {
    if (!isPlainObject(field) || !hasOnlyKeys(field, ['form', 'rules'])) return null;
    const form = field['form'];
    const rules = field['rules'];
    if (form !== null && (typeof form !== 'string' || form.length > 200)) return null;
    if (typeof rules !== 'string' || itemRulesInputError(rules) !== null) return null;
    parsed.push({ form, rules: normalizeItemRules(rules)! });
  }
  return { origin, fields: parsed };
}

/**
 * A reading from a window message, or null. Only the extension's script on this very page can send one: the message
 * must come from this window and this origin. A page on another site that holds a reference to this window can post a
 * message too, but its origin is its own.
 */
export function companionReadingFrom(event: MessageEvent, win: Window, now: number): CompanionReading | null {
  if (event.source !== win || event.origin !== win.location.origin) return null;
  return parseCompanionReading(event.data, now);
}
