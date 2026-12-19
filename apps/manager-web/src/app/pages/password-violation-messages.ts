const messages = new Map([
  ['password.too_short', 'Use a longer password.'],
  ['password.too_long', 'Use a shorter password.'],
  ['password.whitespace_forbidden', 'Remove whitespace.'],
  ['password.ambiguous_chars', 'Remove 0, O, I, l and 1, or change the ambiguous-character option in your account policy.'],
  ['password.require_upper', 'Add an uppercase letter.'],
  ['password.require_lower', 'Add a lowercase letter.'],
  ['password.require_digit', 'Add a digit.'],
  ['password.require_symbol', 'Add a symbol.'],
  ['password.min_categories', 'Use the required mix of lowercase letters, uppercase letters, numbers and symbols.'],
  ['password.contains_username', 'Remove the username from the password.'],
  ['password.banned_substring', 'Remove the blocked strings listed in your account policy.'],
  ['password.banned_regex', 'Avoid four or more identical characters in a row.'],
  ['password.char_not_allowed', 'Use only the characters these rules allow.'],
  ['password.require_set', 'Include a character from each required group.'],
  ['password.max_consecutive', 'Use fewer identical characters in a row.'],
  ['password.common', 'Choose a less common password: this one is on your server’s list of common passwords.'],
  ['password.required', 'Enter a value.'],
  ['secret.too_long', 'This is longer than Keynest keeps for this kind of item.'],
  ['secret.not_base32', 'Use the key exactly as the website shows it: letters A–Z and digits 2–7.'],
  ['secret.otpauth_invalid', 'Use an otpauth://totp/ link with one secret in it, or paste the setup key instead.'],
  ['secret.no_codes', 'Enter at least one recovery code.'],
  ['secret.too_many_codes', 'Keep at most 50 recovery codes in one item.'],
  ['secret.duplicate_code', 'Remove the code that appears twice.'],
  ['secret.control_character', 'Remove the invisible control characters.'],
  ['secret.same_as_account_password', 'Use a different passphrase: this one is your Keynest account password.'],
]);

export function passwordViolationMessages(codes: unknown): string[] {
  if (!Array.isArray(codes)) return [];
  return codes.flatMap((code) => typeof code === 'string' ? messages.get(code) ?? [] : []);
}
