import { inject } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { AuthService } from './auth.service';
import { BrowserSessionService } from './browser-session.service';

/** Keep anonymous visitors outside every workspace page. Browser-cookie builds first reconcile with the server. */
export const authGuard: CanActivateFn = () => {
  const auth = inject(AuthService);
  const router = inject(Router);
  if (auth.signedIn()) {
    return true;
  }
  if (!auth.browserCookie) {
    return router.createUrlTree(['/']);
  }
  return inject(BrowserSessionService).discover().then(found => found || router.createUrlTree(['/']));
};

/**
 * Pages open to everyone that still need to know the current session (verification links opened in a new tab):
 * browser-cookie builds reconcile with the server first, and never redirect.
 */
export const discoverSessionGuard: CanActivateFn = () => {
  const auth = inject(AuthService);
  if (!auth.browserCookie || auth.signedIn()) return true;
  return inject(BrowserSessionService).discover().then(() => true, () => true);
};
