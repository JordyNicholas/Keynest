import { CharacterSets } from './character-rules';
import { maxPasswordLength, minPasswordLength } from './password-options';

export type BuiltInPolicy = {
  id: string;
  /** Account settings only: default, length-blocklist or custom. */
  mode?: string;
  rules: {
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
    bannedSubstrings: string[];
    bannedRegexes?: string[];
    maxAgeDays?: number | null;
    /** Version 2 character sets (ADR-0030); absent or null for version 1 rules. */
    characterSets?: CharacterSets | null;
    /** Longest run of one identical character; absent or null when not limited. */
    maxConsecutive?: number | null;
  };
};

export function generatorOptionsForPolicy(rules: BuiltInPolicy['rules']) {
  return {
    minLength: Math.max(minPasswordLength, rules.minLength),
    maxLength: Math.min(maxPasswordLength, rules.maxLength),
    requiredGroups: {
      lower: rules.requireLower,
      upper: rules.requireUpper,
      digits: rules.requireDigit,
      symbols: rules.requireSymbol,
    },
    minCategories: rules.minCategories,
    excludeAmbiguous: rules.excludeAmbiguous,
    forbidUsernameSubstring: rules.forbidUsernameSubstring,
    bannedSubstrings: rules.bannedSubstrings ?? [],
    bannedRegexes: rules.bannedRegexes ?? [],
    forbidWhitespace: rules.forbidWhitespace,
    characterSets: rules.characterSets ?? null,
    maxConsecutive: rules.maxConsecutive ?? null,
  };
}
