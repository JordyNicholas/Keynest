/**
 * One press of the companion's button (ADR-0032 §2): what it reads from the pressed tab's top page, and the page reading
 * it hands to Manager Web. It reads each visible password field's declared rules and its form's name; never a value.
 */

/** What the page script returns for one visible password field, attributes as written. */
export type RawField = {
  form: string | null;
  passwordRules: string | null;
  minLength: string | null;
  maxLength: string | null;
};

/** What the page script returns: the page's address and up to 10 visible password fields. */
export type RawPage = { href: string; fields: RawField[]; more: boolean };

export const READING_TYPE = 'keynest-companion-reading';
export const READING_VERSION = 1;
export const MAX_FIELDS = 10;
export const RULES_MAX_LENGTH = 2048;
export const FORM_NAME_MAX_LENGTH = 200;

/** The hand-off Manager Web accepts (apps/manager-web item-rules.ts): exactly these keys. */
export type Reading = {
  type: typeof READING_TYPE;
  version: typeof READING_VERSION;
  origin: string;
  readAt: number;
  fields: { form: string | null; rules: string }[];
};

export type ReadOutcome =
  | { ok: true; reading: Reading; unusable: number; more: boolean }
  | { ok: false; reason: 'not_https' | 'no_rules'; unusable: number };

/**
 * Runs in the pressed tab's top page: `chrome.scripting.executeScript` sends the function's source, so it uses nothing
 * outside its own body. It reads only attributes of visible `input type="password"` fields and their form's name.
 */
export function readPasswordFields(): RawPage {
  const limit = 10;
  const attributeLimit = 2049;
  // Trimmed before it is cut, so that a value over the limit still reads as too long, never as a shorter rule.
  const take = (value: string | null) => (value === null ? null : value.trim().slice(0, attributeLimit));
  // Through the prototype, so that a form control named "getAttribute" cannot stand in for the method.
  const attribute = (element: Element, name: string) => Element.prototype.getAttribute.call(element, name);
  const fields: RawField[] = [];
  let more = false;
  for (const input of Array.from(document.querySelectorAll('input'))) {
    if (input.type !== 'password') continue;
    const style = getComputedStyle(input);
    if (input.getClientRects().length === 0 || style.visibility === 'hidden' || style.visibility === 'collapse') continue;
    if (fields.length === limit) {
      more = true;
      break;
    }
    fields.push({
      form: take(input.form ? attribute(input.form, 'name') : null),
      passwordRules: take(attribute(input, 'passwordrules')),
      minLength: take(attribute(input, 'minlength')),
      maxLength: take(attribute(input, 'maxlength')),
    });
  }
  return { href: location.href, fields, more };
}

const HTTPS_ORIGIN = /^https:\/\/[a-z0-9.-]+(:\d{1,5})?$/;
const LOCALHOST_ORIGIN = /^http:\/\/localhost(:\d{1,5})?$/;
const PRINTABLE_ASCII = /^[\x20-\x7e]+$/;
const LENGTH = /^\d{1,9}$/;

/** The page's origin when Keynest may read it: `https`, or `http://localhost` for development. */
export function pageOrigin(href: string): string | null {
  let url: URL;
  try {
    url = new URL(href);
  } catch {
    return null;
  }
  const origin = url.origin;
  return HTTPS_ORIGIN.test(origin) || LOCALHOST_ORIGIN.test(origin) ? origin : null;
}

function length(value: string | null): number | null {
  if (value === null) return null;
  const trimmed = value.trim();
  if (!LENGTH.test(trimmed)) return null;
  const n = Number(trimmed);
  return n > 0 ? n : null;
}

/**
 * A field's rules as a Password Rules string, or null when it declares none. A `passwordrules` attribute is taken as
 * written (trimmed); `minlength` and `maxlength` alone become `minlength: n; maxlength: m;`. Manager Web and the API
 * parse the string again with the strict parser.
 */
export function rulesFor(field: RawField): string | null {
  const declared = field.passwordRules?.trim();
  if (declared) return declared;
  const min = length(field.minLength);
  const max = length(field.maxLength);
  const parts = [min === null ? '' : `minlength: ${min};`, max === null ? '' : `maxlength: ${max};`].filter(Boolean);
  return parts.length ? parts.join(' ') : null;
}

function formName(value: string | null): string | null {
  const name = value?.trim().slice(0, FORM_NAME_MAX_LENGTH);
  return name ? name : null;
}

/**
 * The page reading for one press, checked against the limits Manager Web applies: an `https` page, 1 to 10 fields,
 * rules of printable ASCII and at most 2,048 characters. Rules a field declares but that break a limit are left out and
 * counted as unusable; fields with the same form and rules appear once.
 */
export function buildReading(page: RawPage, now: number): ReadOutcome {
  const fields: Reading['fields'] = [];
  const seen = new Set<string>();
  let unusable = 0;
  for (const field of page.fields.slice(0, MAX_FIELDS)) {
    const rules = rulesFor(field);
    if (rules === null) continue;
    if (rules.length > RULES_MAX_LENGTH || !PRINTABLE_ASCII.test(rules)) {
      unusable++;
      continue;
    }
    const form = formName(field.form);
    const key = JSON.stringify([form, rules]);
    if (seen.has(key)) continue;
    seen.add(key);
    fields.push({ form, rules });
  }
  const origin = pageOrigin(page.href);
  if (origin === null) return { ok: false, reason: 'not_https', unusable };
  if (fields.length === 0) return { ok: false, reason: 'no_rules', unusable };
  return {
    ok: true,
    reading: { type: READING_TYPE, version: READING_VERSION, origin, readAt: now, fields },
    unusable,
    more: page.more,
  };
}
