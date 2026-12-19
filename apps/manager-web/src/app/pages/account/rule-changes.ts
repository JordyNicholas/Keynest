/** Password rules described in words, for settings and Vault notes; no Angular here so plain specs can run it. */
import { BuiltInPolicy } from '../tools/built-in-policy';
import { CharacterSets } from '../tools/character-rules';
import { describeSet } from '../tools/password-policy-checks';

type Rules = BuiltInPolicy['rules'];

const fieldLabels: Record<string, string> = {
  minLength: 'Minimum length', maxLength: 'Maximum length', requireUpper: 'Require uppercase letters',
  requireLower: 'Require lowercase letters', requireDigit: 'Require numbers', requireSymbol: 'Require symbols',
  minCategories: 'Minimum character types', excludeAmbiguous: 'Exclude look-alike characters',
  forbidWhitespace: 'Exclude whitespace', forbidUsernameSubstring: 'Exclude the username',
  bannedSubstrings: 'Blocked strings', bannedRegexes: 'Repeated characters rule', maxAgeDays: 'Expiry in days',
  characterSets: 'Character sets', maxConsecutive: 'Longest run of one character',
};

/** A field name in words. */
export function fieldLabel(field: string): string {
  return fieldLabels[field] ?? field;
}

function show(value: unknown): string {
  if (value === null || value === undefined || (Array.isArray(value) && !value.length)) return 'none';
  if (typeof value === 'boolean') return value ? 'yes' : 'no';
  if (Array.isArray(value)) return value.join(', ');
  if (typeof value === 'object') return describeSets(value as CharacterSets);
  return String(value);
}

/** Character sets in words. */
export function describeSets(sets: CharacterSets): string {
  const required = sets.required ?? [];
  return `allowed: ${describeSet(sets.allowed)}` + (required.length
    ? `; required: ${required.map((group) => describeSet(group)).join('; ')}` : '');
}

/** What would change if {@code next} replaced {@code current}, one line per field. */
export function ruleChanges(current: Rules, next: Rules): string[] {
  return Object.keys(fieldLabels).flatMap((field) => {
    const before = show((current as Record<string, unknown>)[field]);
    const after = show((next as Record<string, unknown>)[field]);
    return before === after ? [] : [`${fieldLabel(field)}: ${before} → ${after}`];
  });
}
