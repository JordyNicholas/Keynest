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

/** Pages whose API routes still need a bearer session; browser-cookie builds return to the Vault (#413). */
export const bearerOnlyGuard: CanActivateFn = () =>
  inject(AuthService).browserCookie ? inject(Router).createUrlTree(['/vault']) : true;
