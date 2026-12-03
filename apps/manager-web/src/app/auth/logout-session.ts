import { HttpClient } from '@angular/common/http';
import { catchError, defer, map, Observable, of, timeout } from 'rxjs';
import { AuthService } from './auth.service';
import { BrowserSessionService } from './browser-session.service';

/** Revoke the captured tab session; a late completion must not clear a newer session. */
export function logoutSession(http: HttpClient, api: string, auth: AuthService,
  browser?: BrowserSessionService): Observable<void> {
  if (auth.browserCookie) {
    if (!browser) throw new Error('Browser-cookie sign-out needs the browser session service');
    // An unconfirmed browser sign-out leaves the tab signed in; callers then show BROWSER_SIGN_OUT_UNCERTAIN.
    return defer(() => browser.signOut()).pipe(map(() => undefined));
  }
  const token = auth.token();
  if (!token) return of(undefined);
  const headers = auth.authHeaders();
  return http.post(`${api}/auth/logout`, {}, { headers }).pipe(
    timeout(5000), catchError(() => of(undefined)),
    map(() => { if (auth.token() === token) auth.clearSession(); }),
  );
}
