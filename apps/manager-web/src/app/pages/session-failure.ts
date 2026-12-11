import { Injectable, inject } from '@angular/core';
import { AuthService } from '../auth/auth.service';
import { BrowserSessionService } from '../auth/browser-session.service';
import { httpErrorMessage } from './http-error-message';

/** Shown after a stale browser-session CSRF refusal; the tab's presentation is refreshed so a retry can succeed (#435). */
export const BROWSER_CSRF_RETRY = 'This tab\'s session check was out of date. Try again. If this keeps happening, sign out and sign in again.';

/**
 * Message for a failed Vault request that also reconciles the session (#435):
 * - `401`: the session expired or was revoked, so the tab state is dropped and the page returns to sign-in, as Overview does.
 * - Browser-cookie `403` with a `browser_csrf_*` code: the CSRF presentation is stale. One presentation refresh runs
 *   under the lifecycle lock and the user is asked to retry; nothing is repeated automatically.
 * Only local messages reach the UI; the server body is read for its fixed code alone.
 */
@Injectable({ providedIn: 'root' })
export class SessionFailures {
  private readonly auth = inject(AuthService);
  private readonly browser = inject(BrowserSessionService);

  message(failure: unknown, action: string): string {
    const response = failure as { status?: unknown; error?: { error?: unknown } | null } | null;
    const status = typeof response?.status === 'number' ? response.status : 0;
    if (status === 401) {
      this.auth.clearSession();
    } else if (status === 403 && this.auth.browserCookie && isBrowserCsrfRefusal(response?.error?.error)) {
      void this.browser.refreshPresentation();
      return BROWSER_CSRF_RETRY;
    }
    return httpErrorMessage(status, action);
  }
}

function isBrowserCsrfRefusal(code: unknown): boolean {
  return typeof code === 'string' && code.startsWith('browser_csrf_');
}
