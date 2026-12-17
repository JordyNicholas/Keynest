import { characterGroups, CharacterSelection, maxPasswordLength, minPasswordLength, validPasswordLength } from './password-options';
import { CharacterSets, classCharacters, effectiveAllowed, policyViolations, setCharacters } from './character-rules';

const substitutions: Readonly<Partial<Record<string, string>>> = {
  a: '@4',
  e: '3',
  i: '!1',
  o: '0',
  s: '$5',
  t: '7',
};

function randomIndex(size: number): number {
  const sample = new Uint32Array(1);
  const range = 2 ** 32;
  const limit = range - (range % size);
  do {
    crypto.getRandomValues(sample);
  } while (sample[0] >= limit);
  return sample[0] % size;
}

function randomCharacter(characters: string): string {
  return characters[randomIndex(characters.length)];
}

export function generateBrowserPassword(
  length: number | null,
  selection: CharacterSelection,
  keyword: string,
  {
    minLength = minPasswordLength, maxLength = maxPasswordLength, excludeAmbiguous = false,
    bannedSubstrings = [] as readonly string[], bannedRegexes = [] as readonly string[],
    username = '', forbidUsernameSubstring = true,
    characterSets = null as CharacterSets | null | undefined, maxConsecutive = null as number | null | undefined,
    forbidWhitespace = false, requiredGroups = null as Partial<CharacterSelection> | null | undefined, minCategories = 0,
  } = {},
): string {
  if (characterSets) {
    return generateWithCharacterSets(length, keyword, {
      minLength, maxLength, requireLower: !!requiredGroups?.lower, requireUpper: !!requiredGroups?.upper,
      requireDigit: !!requiredGroups?.digits, requireSymbol: !!requiredGroups?.symbols, minCategories,
      excludeAmbiguous, forbidWhitespace, forbidUsernameSubstring, bannedSubstrings, bannedRegexes, characterSets,
      maxConsecutive,
    }, username);
  }
  if (maxConsecutive) {
    // A run limit on version 1 rules: draw run-aware from the chosen types, one character of each, as above.
    const groups = characterGroups.filter(({ id }) => selection[id])
      .map(({ characters }) => excludeAmbiguous ? characters.replace(/[0OIl1]/g, '') : characters);
    if (!groups.length) throw new Error('Choose at least one character type.');
    if (!validPasswordLength(length) || length < minLength || length > maxLength) {
      throw new Error(`Choose a length between ${minLength} and ${maxLength}.`);
    }
    return generateWithCharacterSets(length, keyword, {
      minLength, maxLength, requireLower: false, requireUpper: false, requireDigit: false, requireSymbol: false,
      minCategories, excludeAmbiguous, forbidWhitespace, forbidUsernameSubstring, bannedSubstrings, bannedRegexes,
      characterSets: { allowed: [{ custom: groups.join('') }], required: groups.map((group) => [{ custom: group }]) },
      maxConsecutive,
    }, username);
  }
  for (let attempt = 0; attempt < 100; attempt++) {
    const password = generateCandidate(length, selection, keyword, minLength, maxLength, excludeAmbiguous);
    const lower = password.toLowerCase();
    const local = username.trim().split('@')[0].toLowerCase();
    if (bannedSubstrings.some((word) => word.trim() && lower.includes(word.toLowerCase()))) continue;
    if (forbidUsernameSubstring && local.length >= 3 && lower.includes(local)) continue;
    if (bannedRegexes.some((pattern) => {
      if (pattern !== '(.)\\1{3,}') throw new Error('This policy needs a generator update. Ask your administrator.');
      return /(.)\1{3,}/.test(password);
    })) continue;
    return password;
  }
  throw new Error('The keyword conflicts with the password rules. Try another keyword or a longer password.');
}

function generateCandidate(
  length: number | null, selection: CharacterSelection, keyword: string,
  minLength: number, maxLength: number, excludeAmbiguous: boolean,
): string {
  if (!validPasswordLength(length) || length < minLength || length > maxLength) {
    throw new Error(`Choose a length between ${minLength} and ${maxLength}.`);
  }

  const groups = characterGroups
    .filter(({ id }) => selection[id])
    .map(({ characters }) => excludeAmbiguous ? characters.replace(/[0OIl1]/g, '') : characters);
  if (!groups.length) throw new Error('Choose at least one character type.');
  const pool = groups.join('');

  if (!/^[a-z0-9]*$/i.test(keyword)) {
    throw new Error('Use letters and numbers in the keyword.');
  }
  const randomLength = length - keyword.length;
  if (keyword && randomLength < minPasswordLength) {
    throw new Error('Increase the length to leave room for at least eight random characters beyond the keyword.');
  }

  const transformed = Array.from(keyword, (character) => {
    const lower = character.toLowerCase();
    const alternatives = new Set(lower + character.toUpperCase() + (substitutions[lower] ?? ''));
    const available = Array.from(alternatives).filter((variant) => pool.includes(variant)).join('');
    if (!available) throw new Error('Choose character types that can represent the keyword.');
    return randomCharacter(available);
  }).join('');

  const random = groups.map(randomCharacter);
  while (random.length < randomLength) {
    random.push(randomCharacter(pool));
  }
  for (let index = random.length - 1; index > 0; index--) {
    const other = randomIndex(index + 1);
    [random[index], random[other]] = [random[other], random[index]];
  }

  if (transformed) random.splice(randomIndex(random.length + 1), 0, transformed);
  return random.join('');
}

type SetRules = Parameters<typeof policyViolations>[1] & { characterSets: CharacterSets };

/**
 * Version 2 rules (ADR-0030): every character comes from the policy's allowed characters, one character of each
 * required group and required type is placed first, and the rest are drawn one by one without making a run longer
 * than the limit. The type checkboxes do not apply, because the policy says which characters to use.
 */
function generateWithCharacterSets(length: number | null, keyword: string, rules: SetRules, username: string): string {
  // The length limits come from the policy (account rules keep at least eight), capped at Keynest's maximum.
  const shortest = Math.max(1, rules.minLength);
  const longest = Math.min(maxPasswordLength, rules.maxLength);
  if (length === null || !Number.isInteger(length) || length < shortest || length > longest) {
    throw new Error(`Choose a length between ${shortest} and ${longest}.`);
  }
  const allowed = effectiveAllowed(rules) ?? '';
  if (!allowed) throw new Error('This policy leaves no characters to use.');
  if (!/^[a-z0-9]*$/i.test(keyword)) throw new Error('Use letters and numbers in the keyword.');
  const randomLength = length - keyword.length;
  if (keyword && randomLength < minPasswordLength) {
    throw new Error('Increase the length to leave room for at least eight random characters beyond the keyword.');
  }
  const within = (characters: string) => [...characters].filter((c) => allowed.includes(c)).join('');
  const symbols = [...allowed].filter((c) => !/[\p{L}\p{Nd}]/u.test(c) && c !== ' ').join('');
  const seeds = [
    ...(rules.characterSets.required ?? []).map((group) => within(setCharacters(group))),
    rules.requireLower ? within(classCharacters.lower) : null,
    rules.requireUpper ? within(classCharacters.upper) : null,
    rules.requireDigit ? within(classCharacters.digit) : null,
    rules.requireSymbol ? symbols : null,
  ].filter((choices): choices is string => choices !== null);
  if (seeds.some((choices) => !choices)) throw new Error('This policy needs characters it does not allow.');
  // Types the rules do not require but the category count needs: one each, picked afresh on every attempt.
  const required = [rules.requireLower, rules.requireUpper, rules.requireDigit, rules.requireSymbol];
  const optional = [within(classCharacters.lower), within(classCharacters.upper), within(classCharacters.digit), symbols]
    .filter((choices, index) => !required[index] && choices);
  const extra = Math.max(0, Math.min(optional.length, rules.minCategories - required.filter(Boolean).length));
  if (seeds.length + extra > randomLength) throw new Error('Choose a longer password to fit every required character.');
  const limit = rules.maxConsecutive ?? Number.MAX_SAFE_INTEGER;

  for (let attempt = 0; attempt < 100; attempt++) {
    const transformed = Array.from(keyword, (character) => {
      const lower = character.toLowerCase();
      const variants = [...new Set(lower + character.toUpperCase() + (substitutions[lower] ?? ''))]
        .filter((variant) => allowed.includes(variant)).join('');
      if (!variants) throw new Error('This policy does not allow the characters the keyword needs.');
      return randomCharacter(variants);
    }).join('');
    const chars: (string | null)[] = Array.from({ length: randomLength }, () => null);
    const positions = Array.from({ length: randomLength }, (_, i) => i);
    const picks = [...optional];
    for (let i = picks.length - 1; i > 0; i--) {
      const other = randomIndex(i + 1);
      [picks[i], picks[other]] = [picks[other], picks[i]];
    }
    const attemptSeeds = [...seeds, ...picks.slice(0, extra)];
    for (let i = 0; i < attemptSeeds.length; i++) {
      const swap = i + randomIndex(randomLength - i);
      [positions[i], positions[swap]] = [positions[swap], positions[i]];
      chars[positions[i]] = randomCharacter(attemptSeeds[i]);
    }
    let filled = true;
    for (let i = 0; i < randomLength && filled; i++) {
      if (chars[i] !== null) continue;
      const options = [...allowed].filter((c) => runThrough(chars, i, c) <= limit).join('');
      if (!options) filled = false;
      else chars[i] = randomCharacter(options);
    }
    if (!filled) continue;
    const random = chars as string[];
    if (transformed) random.splice(randomIndex(random.length + 1), 0, transformed);
    const password = random.join('');
    if (!policyViolations(password, rules, username).length) return password;
  }
  throw new Error('The keyword conflicts with the password rules. Try another keyword or a longer password.');
}

function runThrough(chars: readonly (string | null)[], at: number, c: string): number {
  let run = 1;
  for (let i = at - 1; i >= 0 && chars[i] === c; i--) run++;
  for (let i = at + 1; i < chars.length && chars[i] === c; i++) run++;
  return run;
}
