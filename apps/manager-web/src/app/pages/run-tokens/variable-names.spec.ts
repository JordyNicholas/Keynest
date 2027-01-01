import { describe, expect, it } from 'vitest';
import { suggestVariableName, variableNameProblem } from './variable-names';

describe('variable names for run tokens (ADR-0043 §3)', () => {
  it('allows capitals, digits and _ up to 64 characters', () => {
    for (const name of ['A', '_A1', 'DATABASE_PASSWORD', 'A'.repeat(64)]) expect(variableNameProblem(name)).toBe('');
    for (const name of ['', 'a', '1A', 'A-B', 'A B', 'É', 'A'.repeat(65), 'A\n']) expect(variableNameProblem(name)).not.toBe('');
  });

  it('refuses names that change how programs start', () => {
    for (const name of ['PATH', 'PATHEXT', 'COMSPEC', 'SHELL', 'IFS', 'ENV', 'BASH_ENV', 'NODE_OPTIONS', 'JAVA_TOOL_OPTIONS',
      'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'PERL5OPT', 'PERL5LIB', 'RUBYOPT', 'RUBYLIB', 'KEYNEST_URL', 'LD_PRELOAD', 'DYLD_X', 'PYTHONPATH'])
      expect(variableNameProblem(name)).toContain('doesn’t allow');
    expect(variableNameProblem('MY_PATH')).toBe('');
  });

  it('suggests an allowed, free name from a label', () => {
    expect(suggestVariableName('Stripe live key', [])).toBe('STRIPE_LIVE_KEY');
    expect(suggestVariableName('Conexão São Paulo!', [])).toBe('CONEXAO_SAO_PAULO');
    expect(suggestVariableName('Stripe live key', ['STRIPE_LIVE_KEY', 'STRIPE_LIVE_KEY_2'])).toBe('STRIPE_LIVE_KEY_3');
    for (const label of ['1Password', 'path', 'Python', 'keynest admin', '日本', '', 'x'.repeat(300)])
      expect(variableNameProblem(suggestVariableName(label, []))).toBe('');
    expect(suggestVariableName('日本', [])).toBe('SECRET');
    expect(suggestVariableName('path', [])).toBe('SECRET_PATH');
  });
});
