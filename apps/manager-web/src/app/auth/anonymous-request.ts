/**
 * Options for the public account-creation requests (#345): `/auth/registrations/request` and `/activate`.
 *
 * The API refuses every `/api/v1/auth` request that carries a Keynest browser cookie (ADR-0033), and a browser-cookie
 * build often holds one: a sign-in attempt, or opening an activation link, leaves a five-minute bootstrap cookie. These
 * two requests have no owner, so the browser is told to send no credentials with them; no session is read or changed.
 */
export function anonymousRequest(browserCookie: boolean): { credentials?: 'omit' } {
  return browserCookie ? { credentials: 'omit' } : {};
}
