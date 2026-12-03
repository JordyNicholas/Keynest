declare const KEYNEST_API_BASE_URL: string;
declare const KEYNEST_SESSION_TRANSPORT: string;

export const environment = {
  production: true,
  // npm run build validates and substitutes the public deployment destination.
  apiBaseUrl: typeof KEYNEST_API_BASE_URL === 'undefined' ? '/api/v1' : KEYNEST_API_BASE_URL,
  // npm run build validates KEYNEST_SESSION_TRANSPORT; browser cookies are opt-in and need a same-origin API (#413).
  sessionTransport: typeof KEYNEST_SESSION_TRANSPORT === 'undefined' ? 'bearer' : KEYNEST_SESSION_TRANSPORT,
};
