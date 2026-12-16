import qrcode from 'qrcode-generator';

/** A wrong code may be tried this many times on one challenge before the owner has to sign in again (ADR-0029 §3). */
export const SECOND_FACTOR_ATTEMPTS = 5;

/** The second step of a sign-in, kept only in memory and dropped when the step closes. */
export interface SecondFactorStep {
  challenge: string;
  expiresAt: number;
}

/** A code-step answer from either sign-in route. */
export type SecondFactorProof = { code: string } | { recoveryCode: string };

export function isSecondFactorAnswer(body: unknown): body is { secondFactorRequired: true; challenge: string; expiresAt: string } {
  const value = body as { secondFactorRequired?: unknown; challenge?: unknown } | null;
  return typeof value === 'object' && value !== null && value.secondFactorRequired === true
    && typeof value.challenge === 'string' && value.challenge.length > 0;
}

export function secondFactorStep(body: { challenge: string; expiresAt?: unknown }, now = Date.now()): SecondFactorStep {
  const parsed = typeof body.expiresAt === 'string' ? Date.parse(body.expiresAt) : NaN;
  // The server's time decides; a missing or odd expiry falls back to the five minutes the ADR sets.
  return { challenge: body.challenge, expiresAt: Number.isFinite(parsed) ? parsed : now + 5 * 60_000 };
}

/** Six digits, ignoring spaces the owner may type to match how authenticator apps group them. */
export function normalizedCode(value: string): string | null {
  const digits = value.replace(/\s+/g, '');
  return /^\d{6}$/.test(digits) ? digits : null;
}

/** A recovery code as printed (`ABCD-EFGH-JKMN-PQRS`); the server accepts any case, spaces or dashes. */
export function normalizedRecoveryCode(value: string): string | null {
  const compact = value.replace(/[\s-]+/g, '');
  return /^[A-Za-z0-9]{16}$/.test(compact) ? value.trim() : null;
}

/**
 * The QR code of an `otpauth://` URI as one SVG path, drawn in the page (no image request, no HTML injection). The
 * path uses one unit per module inside a four-module quiet zone; `size` is the viewBox width and height.
 */
export function qrPath(uri: string): { size: number; path: string } {
  const code = qrcode(0, 'M');
  code.addData(uri, 'Byte');
  code.make();
  const count = code.getModuleCount();
  const quiet = 4;
  const parts: string[] = [];
  for (let row = 0; row < count; row++)
    for (let col = 0; col < count; col++)
      if (code.isDark(row, col)) parts.push(`M${col + quiet} ${row + quiet}h1v1h-1z`);
  return { size: count + 2 * quiet, path: parts.join('') };
}

/** Groups a Base32 secret in fours so it can be typed into an authenticator app by hand. */
export function groupedSecret(secret: string): string {
  return secret.replace(/\s+/g, '').replace(/(.{4})(?=.)/g, '$1 ');
}
