import { HttpClient, HttpErrorResponse, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, TestRequest, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { Observable, firstValueFrom } from 'rxjs';
import { API_BASE_URL, SESSION_TRANSPORT } from '../injectionTokens';
import { SessionFailures, BROWSER_CSRF_RETRY } from '../pages/session-failure';
import { AuthService, BROWSER_CSRF_HEADER } from './auth.service';
import { SESSION_REPLACED, replacedSession } from './replaced-session.interceptor';

const BOOTSTRAP = '/api/v1/browser/bootstrap';
const GONE = { status: 401, statusText: 'Unauthorized' };

describe('A request in flight while its session was replaced (ADR-0041 §9)', () => {
  let http: HttpTestingController;
  let client: HttpClient;
  let auth: AuthService;

  function configure(transport: 'bearer' | 'browser-cookie' = 'browser-cookie') {
    TestBed.configureTestingModule({ providers: [provideHttpClient(withInterceptors([replacedSession])), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: transport }] });
    http = TestBed.inject(HttpTestingController);
    client = TestBed.inject(HttpClient);
    auth = TestBed.inject(AuthService);
    if (transport === 'bearer') auth.setSession('token', 'owner@example.invalid');
    else auth.setBrowserSession('owner@example.invalid', 'old-csrf');
  }
  beforeEach(() => { sessionStorage.clear();localStorage.clear(); });
  afterEach(() => { http.verify();auth.clearSession(); });

  async function next(url: string): Promise<TestRequest> {
    for (let i = 0; i < 200; i++) {
      const found = http.match(url);
      if (found.length) { expect(found).toHaveLength(1);return found[0]; }
      await new Promise(resolve => setTimeout(resolve, 2));
    }
    throw new Error(`no ${url} request`);
  }
  const live = async () => (await next(BOOTSTRAP)).flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'new-csrf' });
  const failure = (request: Observable<unknown>) => firstValueFrom(request)
    .then(() => { throw new Error('expected a failure'); }, (error: HttpErrorResponse) => error);

  it('sends a read again with the new CSRF value', async () => {
    configure();
    const items = firstValueFrom(client.get('/api/v1/vault/items', { headers: auth.authHeaders() }));
    (await next('/api/v1/vault/items')).flush(null, GONE);
    await live();
    const again = await next('/api/v1/vault/items');
    expect(again.request.headers.get(BROWSER_CSRF_HEADER)).toBe('new-csrf');
    again.flush([]);
    expect(await items).toEqual([]);
  });

  it('reports a change as a stale page, never sends it twice and keeps the page signed in', async () => {
    configure();
    const marker = auth.token();
    const result = failure(client.post('/api/v1/vault/items', {}, { headers: auth.authHeaders() }));
    (await next('/api/v1/vault/items')).flush(null, GONE);
    await live();
    const error = await result;
    expect(error.status).toBe(403);expect(error.error).toEqual({ error: SESSION_REPLACED });
    expect(auth.token()).toBe(marker);
    // The Vault pages answer it with "Try again" and keep what was typed.
    expect(TestBed.inject(SessionFailures).message(error, 'save')).toBe(BROWSER_CSRF_RETRY);
    await live();
  });

  it('passes the 401 on when the session is over, a second time, or when the check fails', async () => {
    configure();
    const over = failure(client.get('/api/v1/vault/items'));
    (await next('/api/v1/vault/items')).flush(null, GONE);
    (await next(BOOTSTRAP)).flush(null, GONE);
    expect((await over).status).toBe(401);
    expect(auth.signedIn()).toBe(true); // The page itself clears on its 401, as before.

    const twice = failure(client.get('/api/v1/vault/items'));
    (await next('/api/v1/vault/items')).flush(null, GONE);
    await live();
    (await next('/api/v1/vault/items')).flush(null, GONE);
    expect((await twice).status).toBe(401);
  });

  it('leaves other failures, the session’s own requests and bearer builds alone', async () => {
    configure();
    const refused = failure(client.get('/api/v1/vault/items'));
    (await next('/api/v1/vault/items')).flush(null, { status: 403, statusText: 'Forbidden' });
    expect((await refused).status).toBe(403);
    for (const url of ['/api/v1/browser/logout', '/api/v1/account/ai-keys/confirm']) {
      const own = failure(client.post(url, {}));
      (await next(url)).flush(null, GONE);
      expect((await own).status).toBe(401);
    }
    http.verify();auth.clearSession();TestBed.resetTestingModule();configure('bearer');
    const bearer = failure(client.get('/api/v1/vault/items'));
    (await next('/api/v1/vault/items')).flush(null, GONE);
    expect((await bearer).status).toBe(401);
  });
});
