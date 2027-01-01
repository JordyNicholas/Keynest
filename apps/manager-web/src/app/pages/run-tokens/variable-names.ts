/** Names a program or its loader reads before it starts, so a run token may not set them (ADR-0043 §3). */
const REFUSED = new Set(['PATH', 'PATHEXT', 'COMSPEC', 'SHELL', 'IFS', 'ENV', 'BASH_ENV', 'NODE_OPTIONS',
  'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'PERL5OPT', 'PERL5LIB', 'RUBYOPT', 'RUBYLIB']);
const REFUSED_PREFIXES = ['KEYNEST_', 'LD_', 'DYLD_', 'PYTHON'];

/** Why a variable name can't be used, or an empty string. The server applies the same rules. */
export function variableNameProblem(name: string): string {
  if (!name) return 'Enter a variable name.';
  if (!/^[A-Z_][A-Z0-9_]{0,63}$/.test(name))
    return 'Use capital letters, digits and _, starting with a letter or _, up to 64 characters.';
  if (REFUSED.has(name) || REFUSED_PREFIXES.some((prefix) => name.startsWith(prefix)))
    return `${name} can change how programs start, so Keynest doesn’t allow it.`;
  return '';
}

/** A variable name made from an item's label, such as STRIPE_LIVE_KEY for "Stripe live key", that isn't in {@code taken}. */
export function suggestVariableName(label: string, taken: readonly string[]): string {
  let base = label.normalize('NFD').replace(/[\u0300-\u036f]/g, '').toUpperCase().replace(/[^A-Z0-9]+/g, '_')
    .replace(/^_+|_+$/g, '').slice(0, 56).replace(/_+$/, '');
  if (!base || variableNameProblem(base)) base = base && variableNameProblem(`SECRET_${base}`.slice(0, 56)) === '' ? `SECRET_${base}`.slice(0, 56) : 'SECRET';
  let name = base;
  for (let next = 2; taken.includes(name); next++) name = `${base}_${next}`;
  return name;
}
