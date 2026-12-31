import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { catchError, from, switchMap, throwError } from 'rxjs';
import { AuthService, BROWSER_CSRF_HEADER } from './auth.service';
import { BrowserSessionService } from './browser-session.service';

/** The code a page sees in place of the `401`: `SessionFailures` answers it with "Try again". */
export const SESSION_REPLACED = 'browser_csrf_replaced';

/**
 * ADR-0041 §9: confirming saved AI keys replaces this browser's session, in this tab or another one. A request that was
 * sent just before is then refused with `401`, although the owner is still signed in. So a `401` in a browser-cookie
 * build checks the session once more before a page treats it as over. When the session is live, a read is sent again and
 * anything else is reported as a stale page, for the owner to repeat: it may not be safe to send twice.
 *
 * The session's own requests (`/browser/…` and the confirmation) run under the lifecycle lock and are left alone.
 */
export const replacedSession: HttpInterceptorFn = (request, next) => {
  const auth = inject(AuthService);
  if (!auth.browserCookie || /\/browser\/|\/account\/ai-keys\/confirm$/.test(request.url)) return next(request);
  const sessions = inject(BrowserSessionService);
  const session = auth.token();
  return next(request).pipe(catchError((failure: unknown) => {
    if (!(failure instanceof HttpErrorResponse) || failure.status !== 401 || !session || auth.token() !== session)
      return throwError(() => failure);
    return from(sessions.stillSignedIn()).pipe(switchMap((live) => {
      if (!live) return throwError(() => failure);
      if (request.method === 'GET') {
        const csrf = auth.authHeaders().get(BROWSER_CSRF_HEADER);
        return next(csrf ? request.clone({ setHeaders: { [BROWSER_CSRF_HEADER]: csrf } }) : request);
      }
      return throwError(() => new HttpErrorResponse({ status: 403, statusText: 'Session replaced',
        url: failure.url ?? undefined, error: { error: SESSION_REPLACED } }));
    }));
  }));
};
