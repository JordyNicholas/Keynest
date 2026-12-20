/**
 * Public build selection of the Web session transport (#413, D20). Unset or empty, it follows the API destination:
 * a same-origin API path (the default `/api/v1`) selects `browser-cookie`, so the session credential stays in an
 * HttpOnly cookie that page script can't read (T02); an absolute API URL keeps `bearer`, because the `__Host-` cookies
 * and Origin checks never cross origins. `bearer` stays available as an explicit choice for same-origin builds whose
 * API does not run browser sessions.
 */
export function sessionTransport(value, apiBaseUrl) {
  const sameOrigin = typeof apiBaseUrl === 'string' && apiBaseUrl.startsWith('/');
  if (value === undefined || value === '') return sameOrigin ? 'browser-cookie' : 'bearer';
  if (value === 'bearer') return 'bearer';
  if (value !== 'browser-cookie')
    throw new Error('KEYNEST_SESSION_TRANSPORT must be bearer or browser-cookie');
  if (!sameOrigin)
    throw new Error('KEYNEST_SESSION_TRANSPORT=browser-cookie needs a same-origin KEYNEST_API_BASE_URL path such as /api/v1');
  return 'browser-cookie';
}

/** The acknowledgement that lets a production build keep the script-readable bearer (ADR-0033 §1). */
export const BEARER_BUILD_ACKNOWLEDGEMENT = 'script-readable-session';

/**
 * ADR-0033 §1: a production build of Manager Web uses only the HttpOnly cookie session, so no deployed page holds a
 * token its scripts can read. A bearer production build (a separate API address, or `KEYNEST_SESSION_TRANSPORT=bearer`)
 * is refused unless `KEYNEST_BEARER_BUILD` carries the explicit acknowledgement, which exists for CI fixtures, local
 * testing against a loopback API and the browser-session rollback procedure only. Development builds are not checked.
 */
export function productionTransport(transport, production, acknowledgement) {
  if (!production || transport !== 'bearer') return transport;
  if (acknowledgement === BEARER_BUILD_ACKNOWLEDGEMENT) return transport;
  throw new Error('A production build of Manager Web uses only the cookie session (ADR-0033). Serve Manager Web and '
    + 'the API from one address with the API at /api/v1 (docs/operators/browser-sessions.md) and leave '
    + 'KEYNEST_SESSION_TRANSPORT unset. Only for CI, local testing or the browser-session rollback, set '
    + `KEYNEST_BEARER_BUILD=${BEARER_BUILD_ACKNOWLEDGEMENT}.`);
}
