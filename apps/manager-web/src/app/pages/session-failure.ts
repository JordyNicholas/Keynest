import { Injectable, inject } from '@angular/core';
import { AuthService } from '../auth/auth.service';
import { BrowserSessionService } from '../auth/browser-session.service';
import { httpErrorMessage } from './http-error-message';
import { ITEM_UNAVAILABLE } from './vault/vault-metadata';

/** Shown after a stale browser-session CSRF refusal; the tab's presentation is refreshed so a retry can succeed (#435). */
export const BROWSER_CSRF_RETRY = 'This tab\'s session check was out of date. Try again. If this keeps happening, sign out and sign in again.';

/** Shown when a Vault write committed but the server could not record it in its rollback anchor (ADR-0025). */
export const VAULT_WRITE_UNCERTAIN = 'Your change may have been saved. Refresh Vault to check before trying again.';

/**
 * Message for a failed Vault request that also reconciles the session (#435):
 * - `401`: the session expired or was revoked, so the tab state is dropped and the page returns to sign-in, as Overview does.
 * - Browser-cookie `403` with a `browser_csrf_*` code: the CSRF presentation is stale. One presentation refresh runs
 *   under the lifecycle lock and the user is asked to retry; nothing is repeated automatically.
 * - `503` with `VAULT_WRITE_UNCERTAIN`: the write may have been saved, so the user checks before repeating it.
 * - `409` with `VAULT_ITEM_UNAVAILABLE`: the item, or one with the same login, differs from the rollback record (ADR-0025).
 * Only local messages reach the UI; the server body is read for its fixed code alone.
 */
@Injectable({ providedIn: 'root' })
export class SessionFailures {
  private readonly auth = inject(AuthService);
  private readonly browser = inject(BrowserSessionService);

  /**
   * "Try again" for a request refused because this tab's session check was out of date, or null for any other failure.
   * That includes a request sent just before the session was replaced (ADR-0041 §9). The check is refreshed once.
   */
  stale(failure: unknown): string | null {
    const response = failure as { status?: unknown; error?: { error?: unknown } | null } | null;
    if (response?.status !== 403 || !this.auth.browserCookie || !isBrowserCsrfRefusal(response.error?.error)) return null;
    void this.browser.refreshPresentation();
    return BROWSER_CSRF_RETRY;
  }

  message(failure: unknown, action: string): string {
    const stale = this.stale(failure);
    if (stale) return stale;
    const response = failure as { status?: unknown; error?: { error?: unknown; code?: unknown } | null } | null;
    const status = typeof response?.status === 'number' ? response.status : 0;
    if (status === 401) {
      this.auth.clearSession();
    } else if (status === 503 && response?.error?.code === 'VAULT_WRITE_UNCERTAIN') {
      return VAULT_WRITE_UNCERTAIN;
    } else if (status === 409 && response?.error?.code === 'VAULT_ITEM_UNAVAILABLE') {
      return ITEM_UNAVAILABLE;
    }
    return httpErrorMessage(status, action);
  }
}

function isBrowserCsrfRefusal(code: unknown): boolean {
  return typeof code === 'string' && code.startsWith('browser_csrf_');
}
