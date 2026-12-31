import { ApplicationConfig, provideZoneChangeDetection } from '@angular/core';
import { provideRouter, withInMemoryScrolling } from '@angular/router';
import { provideHttpClient, withInterceptors } from '@angular/common/http';

import { replacedSession } from './auth/replaced-session.interceptor';
import { routes } from './app.routes';
import { environment } from '../environments/dev';
import { API_BASE_URL, SESSION_TRANSPORT, sessionTransportOf } from './injectionTokens';

export const appConfig: ApplicationConfig = {
  providers: [
    provideZoneChangeDetection({ eventCoalescing: true }),
    provideRouter(routes, withInMemoryScrolling({ anchorScrolling: 'enabled' })),
    provideHttpClient(withInterceptors([replacedSession])),
    { provide: API_BASE_URL, useValue: environment.apiBaseUrl },
    { provide: SESSION_TRANSPORT, useValue: sessionTransportOf(environment.sessionTransport) },
  ],
};
