/**
 * Public build selection of the Web session transport (#413). `bearer` (the default) keeps the existing tab-scoped
 * bearer session. `browser-cookie` uses the opt-in API browser session routes and needs the API on the same origin,
 * because its `__Host-` cookies and Origin checks never cross origins.
 */
export function sessionTransport(value, apiBaseUrl) {
  if (value === undefined || value === '' || value === 'bearer') return 'bearer';
  if (value !== 'browser-cookie')
    throw new Error('KEYNEST_SESSION_TRANSPORT must be bearer or browser-cookie');
  if (typeof apiBaseUrl !== 'string' || !apiBaseUrl.startsWith('/'))
    throw new Error('KEYNEST_SESSION_TRANSPORT=browser-cookie needs a same-origin KEYNEST_API_BASE_URL path such as /api/v1');
  return 'browser-cookie';
}
