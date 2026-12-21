/** A wrong code may be tried this many times on one challenge before the owner has to sign in again (ADR-0029 §3). */
export const SECOND_FACTOR_ATTEMPTS = 5;

/** The second step of a sign-in, kept only in memory and dropped when the step closes. */
export interface SecondFactorStep {
  challenge: string;
  expiresAt: number;
  /** ADR-0034: passkey request options for this same step, on browser sign-ins of owners with a passkey. */
  passkey?: unknown;
  /** ADR-0034 §1: Passkey required is on, so an authenticator code will not be taken. */
  passkeyRequired?: boolean;
}

/** A code-step answer: a code or a recovery code on either route, or a passkey response on the browser route. */
export type SecondFactorProof = { code: string } | { recoveryCode: string } | { passkey: string };

export function isSecondFactorAnswer(body: unknown): body is { secondFactorRequired: true; challenge: string; expiresAt: string } {
  const value = body as { secondFactorRequired?: unknown; challenge?: unknown } | null;
  return typeof value === 'object' && value !== null && value.secondFactorRequired === true
    && typeof value.challenge === 'string' && value.challenge.length > 0;
}

export function secondFactorStep(body: { challenge: string; expiresAt?: unknown; passkey?: unknown; passkeyRequired?: unknown },
  now = Date.now()): SecondFactorStep {
  const parsed = typeof body.expiresAt === 'string' ? Date.parse(body.expiresAt) : NaN;
  // The server's time decides; a missing or odd expiry falls back to the five minutes the ADR sets.
  const step: SecondFactorStep = { challenge: body.challenge, expiresAt: Number.isFinite(parsed) ? parsed : now + 5 * 60_000 };
  if (typeof body.passkey === 'object' && body.passkey !== null) step.passkey = body.passkey;
  if (body.passkeyRequired === true) step.passkeyRequired = true;
  return step;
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

/** Groups a Base32 secret in fours so it can be typed into an authenticator app by hand. */
export function groupedSecret(secret: string): string {
  return secret.replace(/\s+/g, '').replace(/(.{4})(?=.)/g, '$1 ');
}
