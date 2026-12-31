import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { appConfig } from './app.config';
import { AuthService } from './auth/auth.service';
import { BrowserSessionService } from './auth/browser-session.service';
import { SESSION_TRANSPORT } from './injectionTokens';

describe('The app’s own HTTP setup', () => {
  it('checks the session before a page sees a 401 (ADR-0041 §9)', async () => {
    const stillSignedIn = vi.fn(() => Promise.resolve(true));
    TestBed.configureTestingModule({ providers: [...appConfig.providers, provideHttpClientTesting(),
      { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }, { provide: BrowserSessionService, useValue: { stillSignedIn } }] });
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
    const failed = new Promise<HttpErrorResponse>((done) => {
      TestBed.inject(HttpClient).post('/api/v1/vault/items', {}).subscribe({ error: done });
    });
    TestBed.inject(HttpTestingController).expectOne('/api/v1/vault/items').flush(null, { status: 401, statusText: 'Unauthorized' });
    expect((await failed).status).toBe(403);
    expect(stillSignedIn).toHaveBeenCalledTimes(1);
    TestBed.inject(AuthService).clearSession();
  });
});
