import { qrPath } from './qr-path';

describe('qrPath', () => {
  it('draws a QR code as one path with a quiet zone, deterministically', () => {
    const uri = 'otpauth://totp/Keynest:owner%40example.invalid?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=Keynest';
    const first = qrPath(uri);
    expect(first.size).toBeGreaterThanOrEqual(21 + 8);
    expect(first.path).toMatch(/^(M\d+ \d+h1v1h-1z)+$/);
    expect(first.path).toContain('M4 4h1v1h-1z');
    expect(qrPath(uri)).toEqual(first);
    expect(qrPath(`${uri}x`).path).not.toBe(first.path);
  });
});
