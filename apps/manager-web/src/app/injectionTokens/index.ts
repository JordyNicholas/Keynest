import { InjectionToken } from '@angular/core';

export const API_BASE_URL = new InjectionToken<string>('API_BASE_URL');

/** Build-selected Web session transport (#413). Only `browser-cookie` uses the opt-in API browser session routes. */
export type SessionTransport = 'bearer' | 'browser-cookie';
/** Only the exact build value selects browser cookies; anything else keeps bearer sessions. */
export function sessionTransportOf(value: unknown): SessionTransport {
  return value === 'browser-cookie' ? 'browser-cookie' : 'bearer';
}
export const SESSION_TRANSPORT = new InjectionToken<SessionTransport>('SESSION_TRANSPORT', {
  providedIn: 'root', factory: () => 'bearer',
});
