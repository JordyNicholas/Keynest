import { passwordViolationMessages } from './password-violation-messages';

describe('passwordViolationMessages', () => {
  it('explains the reasons a save or check can give, including the operator list', () => {
    const codes = ['password.too_short', 'password.too_long', 'password.whitespace_forbidden', 'password.ambiguous_chars',
      'password.require_upper', 'password.require_lower', 'password.require_digit', 'password.require_symbol',
      'password.min_categories', 'password.contains_username', 'password.banned_substring', 'password.banned_regex',
      'password.char_not_allowed', 'password.require_set', 'password.max_consecutive', 'password.common'];
    expect(passwordViolationMessages(codes)).toHaveLength(codes.length);
    expect(passwordViolationMessages(['password.common'])[0]).toContain('common passwords');
  });

  it('explains every refusal a Vault item kind can give (ADR-0031)', () => {
    const codes = ['password.required', 'secret.too_long', 'secret.not_base32', 'secret.otpauth_invalid', 'secret.no_codes',
      'secret.too_many_codes', 'secret.duplicate_code', 'secret.control_character', 'secret.same_as_account_password'];
    expect(passwordViolationMessages(codes)).toHaveLength(codes.length);
    expect(passwordViolationMessages(['secret.same_as_account_password'])[0]).toContain('account password');
  });

  it('ignores unknown and malformed codes', () => {
    expect(passwordViolationMessages(['password.unknown', 7, null])).toEqual([]);
    expect(passwordViolationMessages('password.common')).toEqual([]);
  });
});
