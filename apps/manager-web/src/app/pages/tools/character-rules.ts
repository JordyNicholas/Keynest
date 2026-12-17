/**
 * Version 2 password rules in the browser (ADR-0030): character sets, a run limit and the full policy check, kept
 * equal to the Java policy library by the shared checks in libs/keynest-policy/src/test/resources/vectors.
 */
export type CharacterClassName = 'upper' | 'lower' | 'digit' | 'special';
export type SetMember = CharacterClassName | { custom: string };
export type CharacterSets = { allowed: SetMember[]; required?: SetMember[][] };

/** The same class characters as the Java CharacterClass. */
export const classCharacters: Readonly<Record<CharacterClassName, string>> = {
  upper: 'ABCDEFGHIJKLMNOPQRSTUVWXYZ',
  lower: 'abcdefghijklmnopqrstuvwxyz',
  digit: '0123456789',
  special: ' !"#$%&\'()*+,-./:;<=>?@[\\]^_`{|}~',
};
export const ambiguousCharacters = '0OIl1';
export const repeatRegex = '(.)\\1{3,}';

/** The rules the browser checks: a policy's rules as the API returns them. */
export type CheckedRules = {
  minLength: number;
  maxLength: number;
  requireUpper: boolean;
  requireLower: boolean;
  requireDigit: boolean;
  requireSymbol: boolean;
  minCategories: number;
  excludeAmbiguous: boolean;
  forbidWhitespace: boolean;
  forbidUsernameSubstring: boolean;
  bannedSubstrings: readonly string[];
  bannedRegexes?: readonly string[];
  characterSets?: CharacterSets | null;
  maxConsecutive?: number | null;
};

/** The characters of a set, each once, in ASCII order. */
export function setCharacters(members: readonly SetMember[]): string {
  const characters = new Set<string>();
  for (const member of members) {
    const text = typeof member === 'string' ? classCharacters[member] ?? '' : member.custom;
    for (const character of text) characters.add(character);
  }
  return [...characters].sort().join('');
}

/** Java's Character.isWhitespace for one UTF-16 code unit. */
export function isJavaWhitespace(character: string): boolean {
  return /[\t\n\u000b\f\r\u001c-\u001f]/.test(character)
    || (/[\p{Zs}\u2028\u2029]/u.test(character) && !/[\u00a0\u2007\u202f]/.test(character));
}

/**
 * The characters a password may use once ambiguous characters and whitespace are removed as the flags say, or
 * {@code null} when the rules have no character sets.
 */
export function effectiveAllowed(rules: Pick<CheckedRules, 'characterSets' | 'excludeAmbiguous' | 'forbidWhitespace'>): string | null {
  if (!rules.characterSets) return null;
  return [...setCharacters(rules.characterSets.allowed)]
    .filter((c) => !(rules.excludeAmbiguous && ambiguousCharacters.includes(c)))
    .filter((c) => !(rules.forbidWhitespace && isJavaWhitespace(c)))
    .join('');
}

/** Longest run of one identical UTF-16 code unit, as Java counts it. */
export function longestRun(password: string): number {
  let longest = 0;
  let run = 0;
  for (let i = 0; i < password.length; i++) {
    run = i > 0 && password[i] === password[i - 1] ? run + 1 : 1;
    longest = Math.max(longest, run);
  }
  return longest;
}

/** Java's String.isBlank: empty, or only Character.isWhitespace characters. */
export function isJavaBlank(text: string): boolean {
  return units(text).every(isJavaWhitespace);
}

/** Java's Pattern "(.)\\1{3,}": four of one code point in a row; "." skips Java's line terminators. */
const repeatPattern = /([^\n\r\u0085\u2028\u2029])\1{3,}/u;

function units(password: string): string[] {
  return Array.from({ length: password.length }, (_, i) => password[i]);
}

/** The violation codes the Java PasswordValidator gives for this password (the shared checks compare them as a set). */
export function policyViolations(password: string, rules: CheckedRules, usernameOrEmail?: string | null): string[] {
  if (!password) return ['password.required'];
  const violations: string[] = [];
  const chars = units(password);
  if (password.length < rules.minLength) violations.push('password.too_short');
  if (password.length > rules.maxLength) violations.push('password.too_long');
  if (rules.forbidWhitespace && chars.some(isJavaWhitespace)) violations.push('password.whitespace_forbidden');
  if (rules.excludeAmbiguous && chars.some((c) => ambiguousCharacters.includes(c))) violations.push('password.ambiguous_chars');

  const hasUpper = chars.some((c) => /\p{Uppercase}/u.test(c));
  const hasLower = chars.some((c) => /\p{Lowercase}/u.test(c));
  const hasDigit = chars.some((c) => /\p{Nd}/u.test(c));
  const hasSymbol = chars.some((c) => !/[\p{L}\p{Nd}]/u.test(c) && !isJavaWhitespace(c));
  if (rules.requireUpper && !hasUpper) violations.push('password.require_upper');
  if (rules.requireLower && !hasLower) violations.push('password.require_lower');
  if (rules.requireDigit && !hasDigit) violations.push('password.require_digit');
  if (rules.requireSymbol && !hasSymbol) violations.push('password.require_symbol');
  if ([hasUpper, hasLower, hasDigit, hasSymbol].filter(Boolean).length < rules.minCategories) {
    violations.push('password.min_categories');
  }

  if (rules.forbidUsernameSubstring && usernameOrEmail && !isJavaBlank(usernameOrEmail)) {
    const at = usernameOrEmail.indexOf('@');
    const needle = (at >= 0 ? usernameOrEmail.slice(0, at) : usernameOrEmail).toLowerCase();
    if (needle.length >= 3 && password.toLowerCase().includes(needle)) violations.push('password.contains_username');
  }
  const lower = password.toLowerCase();
  if (rules.bannedSubstrings.some((banned) => banned && !isJavaBlank(banned) && lower.includes(banned.toLowerCase()))) {
    violations.push('password.banned_substring');
  }

  if (rules.characterSets) {
    const allowed = setCharacters(rules.characterSets.allowed);
    if (chars.some((c) => !allowed.includes(c))) violations.push('password.char_not_allowed');
    const groups = (rules.characterSets.required ?? []).map(setCharacters);
    if (groups.some((group) => !chars.some((c) => group.includes(c)))) violations.push('password.require_set');
  }
  if (rules.maxConsecutive && longestRun(password) > rules.maxConsecutive) violations.push('password.max_consecutive');
  for (const pattern of rules.bannedRegexes ?? []) {
    if (pattern !== repeatRegex) throw new Error('This policy needs a generator update. Ask your administrator.');
    if (repeatPattern.test(password)) {
      violations.push('password.banned_regex');
      break;
    }
  }
  return violations;
}
