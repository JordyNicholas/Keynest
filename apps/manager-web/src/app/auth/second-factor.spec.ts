import { groupedSecret, isSecondFactorAnswer, normalizedCode, normalizedRecoveryCode, qrPath, secondFactorStep } from './second-factor';

describe('Two-step sign-in helpers (ADR-0029)', () => {
  it('accepts six digits with spaces and nothing else', () => {
    expect(normalizedCode('123456')).toBe('123456');
    expect(normalizedCode(' 123 456 ')).toBe('123456');
    for (const value of ['', '12345', '1234567', '12345a', '１２３４５６']) expect(normalizedCode(value)).toBeNull();
  });

  it('accepts a recovery code in any case with dashes or spaces', () => {
    expect(normalizedRecoveryCode('ABCD-EFGH-JKMN-PQRS')).toBe('ABCD-EFGH-JKMN-PQRS');
    expect(normalizedRecoveryCode(' abcd efgh jkmn pqrs ')).toBe('abcd efgh jkmn pqrs');
    for (const value of ['', 'ABCD-EFGH', 'ABCD-EFGH-JKMN-PQRS-T', 'ABCD-EFGH-JKMN-PQR!']) expect(normalizedRecoveryCode(value)).toBeNull();
  });

  it('recognises only a well-formed second-factor answer', () => {
    expect(isSecondFactorAnswer({ secondFactorRequired: true, challenge: 'c', expiresAt: '2026-12-16T00:00:00Z' })).toBe(true);
    for (const body of [null, {}, { secondFactorRequired: 'true', challenge: 'c' }, { secondFactorRequired: true, challenge: '' },
      { token: 't', email: 'e' }]) expect(isSecondFactorAnswer(body)).toBe(false);
  });

  it('keeps the server expiry and falls back to five minutes', () => {
    expect(secondFactorStep({ challenge: 'c', expiresAt: '2026-12-16T00:05:00Z' }).expiresAt).toBe(Date.parse('2026-12-16T00:05:00Z'));
    expect(secondFactorStep({ challenge: 'c', expiresAt: 'later' }, 1000).expiresAt).toBe(1000 + 300_000);
  });

  it('draws a QR code as one path with a quiet zone, deterministically', () => {
    const uri = 'otpauth://totp/Keynest:owner%40example.invalid?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=Keynest';
    const first = qrPath(uri);
    expect(first.size).toBeGreaterThanOrEqual(21 + 8);
    expect(first.path).toMatch(/^(M\d+ \d+h1v1h-1z)+$/);
    expect(first.path).toContain('M4 4h1v1h-1z');
    expect(qrPath(uri)).toEqual(first);
    expect(qrPath(`${uri}x`).path).not.toBe(first.path);
  });

  it('groups a Base32 key in fours', () => {
    expect(groupedSecret('JBSWY3DPEHPK3PXP')).toBe('JBSW Y3DP EHPK 3PXP');
    expect(groupedSecret('JBSW Y3DP EHP')).toBe('JBSW Y3DP EHP');
  });
});
