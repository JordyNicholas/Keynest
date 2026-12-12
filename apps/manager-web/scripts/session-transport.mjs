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
