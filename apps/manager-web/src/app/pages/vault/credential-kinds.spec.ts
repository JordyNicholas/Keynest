import vectors from '../../../../../../libs/keynest-policy/src/test/resources/vectors/credential-kind-checks.json';
import { authenticatorKey, generateBackupPassphrase, kindOf, kindViolations, recoveryCodes, SecretKind } from './credential-kinds';

type Vector = { kind: SecretKind; secret: string; username: string | null; violations: string[] };

describe('Vault item kinds in the browser', () => {
  it('gives the same violations as the Java policy library for every shared check', () => {
    const cases = vectors.cases as Vector[];
    for (const vector of cases) {
      expect(new Set(kindViolations(vector.kind, vector.secret, vector.username)), `${vector.kind}: ${JSON.stringify(vector.secret)}`)
        .toEqual(new Set(vector.violations));
    }
    expect(cases.length).toBeGreaterThanOrEqual(30);
  });

  it('refuses oversized input before parsing it', () => {
    expect(kindViolations('authenticator-key', 'A'.repeat(2049))).toEqual(['secret.too_long']);
    expect(kindViolations('recovery-codes', 'abcd\n'.repeat(1000))).toEqual(['secret.too_long']);
    expect(kindViolations('recovery-codes', Array.from({ length: 51 }, (_, i) => `code-${i}`).join('\n'))).toEqual(['secret.too_many_codes']);
  });

  it('normalizes keys and splits code lists as the library does', () => {
    expect(authenticatorKey(' jbsw-y3dp ehpk=3pxp ')).toBe('JBSWY3DPEHPK3PXP');
    expect(authenticatorKey('otpauth://totp/A?secret=jbsw%2By3dp')).toBeNull();
    expect(authenticatorKey('otpauth://totp/A?secret=JB%ZZ')).toBeNull();
    expect(recoveryCodes(' one-1 \r\n\r\n two-2\rthree-3\n')).toEqual(['one-1', 'two-2', 'three-3']);
  });

  it('generates replacement backup passphrases that pass the kind rules', () => {
    for (let attempt = 0; attempt < 25; attempt++) {
      const passphrase = generateBackupPassphrase('jordan');
      expect(passphrase).toMatch(/^[A-HJ-NP-Za-km-z2-9]{24}$/);
      expect(kindViolations('backup-passphrase', passphrase, 'jordan')).toEqual([]);
    }
  });

  it('reads a missing or unknown kind as a login', () => {
    expect(kindOf(undefined)).toBe('login');
    expect(kindOf('ssh-key')).toBe('login');
    expect(kindOf('api-token')).toBe('api-token');
  });
});
