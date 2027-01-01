import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, TestRequest, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { API_BASE_URL, SESSION_TRANSPORT } from '../injectionTokens';
import { AuthService, BROWSER_CSRF_HEADER } from './auth.service';
import { BROWSER_SESSION_CHANNEL, BrowserSessionService } from './browser-session.service';

const BOOTSTRAP = '/api/v1/browser/bootstrap';
const LOGIN = '/api/v1/browser/login';
const LOGOUT = '/api/v1/browser/logout';
const CODE_STEP = '/api/v1/browser/login/second-factor';
const PASSWORD = 'Synthetic browser passphrase!42';

describe('BrowserSessionService (#413 slice 4)', () => {
  let http: HttpTestingController;
  let auth: AuthService;
  let sessions: BrowserSessionService;

  function configure(transport: 'bearer' | 'browser-cookie' = 'browser-cookie') {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: transport }] });
    http = TestBed.inject(HttpTestingController);
    auth = TestBed.inject(AuthService);
    sessions = TestBed.inject(BrowserSessionService);
  }

  /** Lifecycle requests start after the Web Lock is granted, so wait for them rather than expecting them at once. */
  async function next(url: string): Promise<TestRequest> {
    for (const end = Date.now() + 2000; Date.now() < end;) {
      const found = http.match(url);
      if (found.length > 1) expect.fail(`more than one ${url} request`);
      if (found.length === 1) return found[0];
      await new Promise(resolve => setTimeout(resolve, 2));
    }
    throw new Error(`no ${url} request`);
  }

  /**
   * Waits until a message between tabs, or an answer to one, has had its effect: a busy runner can take longer than any
   * fixed pause. A pause of 20 ms stays only where nothing should happen, where being late can't fail the test.
   */
  function heard(effect: () => void): Promise<void> {
    return vi.waitFor(effect, { timeout: 2000, interval: 5 });
  }

  function control(request: TestRequest, csrf: string | null) {
    expect(request.request.method).toBe('POST');
    expect(request.request.headers.get('X-Keynest-Browser')).toBe('1');
    expect(request.request.headers.has('Authorization')).toBe(false);
    expect(request.request.headers.get(BROWSER_CSRF_HEADER)).toBe(csrf);
    expect(request.request.withCredentials).toBe(false);
  }

  beforeEach(() => { sessionStorage.clear();localStorage.clear(); });
  afterEach(() => { http.verify();auth.clearSession(); });

  it('is inert in bearer builds', async () => {
    configure('bearer');
    expect(sessions.enabled).toBe(false);
    expect(await sessions.discover()).toBe(false);
    expect(await sessions.signIn('owner@example.invalid', PASSWORD)).toEqual({ outcome: 'unsupported' });
    await sessions.signOut();
    http.expectNone(() => true);
  });

  it('discovers a live session once for concurrent callers and keeps CSRF in memory only', async () => {
    configure();
    const first = sessions.discover(), second = sessions.discover();
    const request = await next(BOOTSTRAP);
    control(request, null);
    expect(request.request.body).toEqual({});
    request.flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'presented-csrf' });
    expect(await first).toBe(true);
    expect(await second).toBe(true);
    expect(auth.signedIn()).toBe(true);
    expect(auth.email()).toBe('owner@example.invalid');
    expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('presented-csrf');
    expect(sessionStorage.length + localStorage.length).toBe(0);
    expect(await sessions.discover()).toBe(true);
  });

  it('reports no session for an anonymous presentation or a failed discovery', async () => {
    configure();
    let result = sessions.discover();
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    expect(await result).toBe(false);
    result = sessions.discover();
    (await next(BOOTSTRAP)).flush({}, { status: 503, statusText: 'Unavailable' });
    expect(await result).toBe(false);
    expect(auth.signedIn()).toBe(false);
  });

  it('signs in with the bootstrap CSRF and announces the change to other tabs', async () => {
    configure();
    const other = new BroadcastChannel(BROWSER_SESSION_CHANNEL);
    const heard: unknown[] = [];
    other.onmessage = ({ data }) => heard.push(data);
    const result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    const login = await next(LOGIN);
    control(login, 'bootstrap-csrf');
    expect(login.request.body).toEqual({ email: 'owner@example.invalid', password: PASSWORD });
    login.flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'session-csrf', expiresAt: '2026-12-10T00:00:00Z' });
    expect(await result).toEqual({ outcome: 'signed-in' });
    expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    await vi.waitFor(() => expect(heard).toEqual(['signed-in']), { timeout: 2000 });
    expect(JSON.stringify(heard)).not.toContain('csrf');
    other.close();
  });

  it('keeps the passkey options of the code step once and sends a passkey response (ADR-0034)', async () => {
    configure();
    const expiresAt = new Date(Date.now() + 5 * 60_000).toISOString();
    const options = { challenge: 'c2ludGhldGlj', rpId: 'keynest.example', allowCredentials: [] };
    const result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush({ secondFactorRequired: true, challenge: 'synthetic-challenge', expiresAt, passkey: options,
      passkeyRequired: true });
    expect(await result).toEqual({ outcome: 'code-needed', expiresAt: Date.parse(expiresAt), passkey: true, passkeyRequired: true });
    expect(sessions.codeStepPasskey()).toEqual(options);
    expect(sessionStorage.length + localStorage.length).toBe(0);
    const step = sessions.completeSignIn({ passkey: '{"id":"synthetic"}' });
    const request = await next(CODE_STEP);
    control(request, 'bootstrap-csrf');
    expect(request.request.body).toEqual({ challenge: 'synthetic-challenge', passkey: '{"id":"synthetic"}' });
    request.flush({}, { status: 401, statusText: 'Unauthorized' });
    expect(await step).toEqual({ outcome: 'retry', status: 401 });
    // A refused passkey spent the options; the step stays for a recovery code.
    sessions.spendCodeStepPasskey();
    expect(sessions.codeStepPasskey()).toBeUndefined();
    expect(sessions.hasCodeStep()).toBe(true);
  });

  it('keeps the challenge in memory and finishes the sign-in with a code and the bootstrap CSRF (ADR-0029)', async () => {
    configure();
    const expiresAt = new Date(Date.now() + 5 * 60_000).toISOString();
    const result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush({ secondFactorRequired: true, challenge: 'synthetic-challenge', expiresAt });
    expect(await result).toEqual({ outcome: 'code-needed', expiresAt: Date.parse(expiresAt), passkey: false, passkeyRequired: false });
    expect(auth.signedIn()).toBe(false);
    expect(sessions.hasCodeStep()).toBe(true);
    expect(sessionStorage.length + localStorage.length).toBe(0);

    // A wrong code keeps the step; the server's 401 says nothing more.
    let step = sessions.completeSignIn({ code: '000000' });
    let request = await next(CODE_STEP);
    control(request, 'bootstrap-csrf');
    expect(request.request.body).toEqual({ challenge: 'synthetic-challenge', code: '000000' });
    request.flush({}, { status: 401, statusText: 'Unauthorized' });
    expect(await step).toEqual({ outcome: 'retry', status: 401 });
    expect(sessions.hasCodeStep()).toBe(true);

    step = sessions.completeSignIn({ recoveryCode: 'ABCD-EFGH-JKMN-PQRS' });
    request = await next(CODE_STEP);
    expect(request.request.body).toEqual({ challenge: 'synthetic-challenge', recoveryCode: 'ABCD-EFGH-JKMN-PQRS' });
    request.flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'session-csrf' });
    expect(await step).toEqual({ outcome: 'signed-in' });
    expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(sessions.hasCodeStep()).toBe(false);
  });

  it('ends the code step when the server refuses the bootstrap, when it expires and when no answer arrives', async () => {
    configure();
    async function open(expiresAt = new Date(Date.now() + 5 * 60_000).toISOString()) {
      const result = sessions.signIn('owner@example.invalid', PASSWORD);
      (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
      (await next(LOGIN)).flush({ secondFactorRequired: true, challenge: 'synthetic-challenge', expiresAt });
      return result;
    }
    await open();
    let step = sessions.completeSignIn({ code: '123456' });
    (await next(CODE_STEP)).flush({ error: 'browser_csrf_invalid' }, { status: 403, statusText: 'Forbidden' });
    expect(await step).toEqual({ outcome: 'restart', status: 403 });
    expect(sessions.hasCodeStep()).toBe(false);

    await open(new Date(Date.now() - 1000).toISOString());
    expect(await sessions.completeSignIn({ code: '123456' })).toEqual({ outcome: 'restart', status: 410 });
    http.expectNone(CODE_STEP);

    await open();
    step = sessions.completeSignIn({ code: '123456' });
    (await next(CODE_STEP)).error(new ProgressEvent('error'));
    expect(await step).toEqual({ outcome: 'unknown' });
    expect(sessions.hasCodeStep()).toBe(false);
    expect(auth.signedIn()).toBe(false);

    await open();
    sessions.cancelCodeStep();
    expect(await sessions.completeSignIn({ code: '123456' })).toEqual({ outcome: 'restart', status: 410 });
    http.expectNone(CODE_STEP);
  });

  it('adopts a session another tab already opened instead of signing in twice', async () => {
    configure();
    const result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'live-csrf' });
    expect(await result).toEqual({ outcome: 'signed-in' });
    http.expectNone(LOGIN);
  });

  it('returns refusals with their status and keeps the tab signed out', async () => {
    configure();
    const result = sessions.signIn('owner@example.invalid', 'wrong synthetic password');
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush({ error: 'browser_session_required' }, { status: 401, statusText: 'Unauthorized' });
    expect(await result).toEqual({ outcome: 'refused', status: 401 });
    expect(auth.signedIn()).toBe(false);
  });

  it('reports browser sessions off when the bootstrap is refused outside the browser routes (D20)', async () => {
    configure();
    // Routes not registered: the API answers like any unknown route, before and after the one renewal.
    let result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ error: 'authentication_required' }, { status: 401, statusText: 'Unauthorized' });
    (await next(BOOTSTRAP)).flush({ error: 'authentication_required' }, { status: 401, statusText: 'Unauthorized' });
    expect(await result).toEqual({ outcome: 'off' });
    // Behind a TLS-terminating proxy, the disabled CORS entry refuses with plain text.
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush('Invalid CORS request', { status: 403, statusText: 'Forbidden' });
    expect(await result).toEqual({ outcome: 'off' });
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush(null, { status: 404, statusText: 'Not Found' });
    expect(await result).toEqual({ outcome: 'off' });
    http.expectNone(LOGIN);
    expect(auth.signedIn()).toBe(false);
  });

  it('keeps browser lifecycle refusals as refusals, on the bootstrap and on sign-in', async () => {
    configure();
    // A stale cookie twice in a row stays a lifecycle refusal after the one renewal.
    let result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ error: 'browser_session_required' }, { status: 401, statusText: 'Unauthorized' });
    (await next(BOOTSTRAP)).flush({ error: 'browser_session_required' }, { status: 401, statusText: 'Unauthorized' });
    expect(await result).toEqual({ outcome: 'refused', status: 401 });
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ error: 'browser_unavailable' }, { status: 503, statusText: 'Service Unavailable' });
    expect(await result).toEqual({ outcome: 'refused', status: 503 });
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ error: 'browser_request_forbidden' }, { status: 403, statusText: 'Forbidden' });
    expect(await result).toEqual({ outcome: 'refused', status: 403 });
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ error: 'browser_rate_limited' }, { status: 429, statusText: 'Too Many Requests' });
    expect(await result).toEqual({ outcome: 'refused', status: 429 });
    // A wrong password after a working bootstrap is never read as browser sessions off.
    result = sessions.signIn('owner@example.invalid', 'wrong synthetic password');
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush({ error: 'authentication_required' }, { status: 401, statusText: 'Unauthorized' });
    expect(await result).toEqual({ outcome: 'refused', status: 401 });
  });

  it('treats a lost answer as unknown, clears local state and does not retry', async () => {
    configure();
    // Any local view of a session is uncertain after a lost answer and is discarded.
    auth.setBrowserSession('owner@example.invalid', 'stale-csrf');
    const result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).error(new ProgressEvent('error'), { status: 0, statusText: 'Offline' });
    expect(await result).toEqual({ outcome: 'unknown' });
    expect(auth.signedIn()).toBe(false);
    await new Promise(resolve => setTimeout(resolve, 20));
    http.expectNone(LOGIN);
  });

  it('reports a starting API without signing in or retrying, and never resends a login a gateway may have passed on (#467)', async () => {
    configure();
    const page = '<!doctype html><title>Service waking up</title>';
    let result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush(page, { status: 503, statusText: 'Service Unavailable' });
    expect(await result).toEqual({ outcome: 'starting', starting: 'not-reached' });
    http.expectNone(LOGIN);
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush(page, { status: 502, statusText: 'Bad Gateway' });
    expect(await result).toEqual({ outcome: 'starting', starting: 'not-reached' });
    http.expectNone(LOGIN);
    auth.setBrowserSession('owner@example.invalid', 'stale-csrf');
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush(page, { status: 504, statusText: 'Gateway Timeout' });
    expect(await result).toEqual({ outcome: 'starting', starting: 'maybe-reached' });
    expect(auth.signedIn()).toBe(false);
    // After a bootstrap reached the API, even a host's 503 page for the login is treated as possibly passed on.
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush(page, { status: 503, statusText: 'Service Unavailable' });
    expect(await result).toEqual({ outcome: 'starting', starting: 'maybe-reached' });
    result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush({ error: 'browser_password_busy' }, { status: 503, statusText: 'Unavailable' });
    expect(await result).toEqual({ outcome: 'refused', status: 503 });
    await new Promise(resolve => setTimeout(resolve, 20));
    http.expectNone(LOGIN);http.expectNone(BOOTSTRAP);
  });

  it('serializes lifecycle requests: a sign-out waits for a sign-in in progress', async () => {
    configure();
    auth.setBrowserSession('owner@example.invalid', 'old-csrf');
    const signIn = sessions.signIn('owner@example.invalid', PASSWORD);
    const bootstrap = await next(BOOTSTRAP);
    const signOut = sessions.signOut();
    await new Promise(resolve => setTimeout(resolve, 20));
    http.expectNone(LOGOUT);
    bootstrap.flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    (await next(LOGIN)).flush({ error: 'browser_session_required' }, { status: 401, statusText: 'Unauthorized' });
    await signIn;
    (await next(LOGOUT)).flush(null, { status: 204, statusText: 'No Content' });
    expect(await signOut).toBe('signed-out');
  });

  it('signs out with the session CSRF and clears and announces only a confirmed sign-out', async () => {
    configure();
    const other = new BroadcastChannel(BROWSER_SESSION_CHANNEL);
    const heard: unknown[] = [];
    other.onmessage = ({ data }) => heard.push(data);
    for (const answer of [204, 401]) {
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const done = sessions.signOut();
      const request = await next(LOGOUT);
      control(request, 'session-csrf');
      expect(request.request.body).toEqual({});
      request.flush(null, { status: answer, statusText: 'Answer' });
      expect(await done).toBe('signed-out');
      expect(auth.signedIn(), `answer ${answer}`).toBe(false);
    }
    await vi.waitFor(() => expect(heard).toEqual(['signed-out', 'signed-out']), { timeout: 2000 });
    other.close();
  });

  it('keeps the tab signed in and says so when sign-out is not confirmed, without retrying', async () => {
    configure();
    const other = new BroadcastChannel(BROWSER_SESSION_CHANNEL);
    const heard: unknown[] = [];
    other.onmessage = ({ data }) => heard.push(data);
    auth.setBrowserSession('owner@example.invalid', 'session-csrf');
    for (const answer of [0, 503]) {
      const done = sessions.signOut();
      const request = await next(LOGOUT);
      if (answer) request.flush(null, { status: answer, statusText: 'Answer' });
      else request.error(new ProgressEvent('error'), { status: 0, statusText: 'Offline' });
      expect(await done, `answer ${answer}`).toBe('uncertain');
      expect(auth.signedIn()).toBe(true);
    }
    await new Promise(resolve => setTimeout(resolve, 20));
    http.expectNone(LOGOUT);
    expect(heard).toEqual([]);
    other.close();
  });

  it('refreshes a stale CSRF value after a 403 so an explicit second sign-out can work', async () => {
    configure();
    auth.setBrowserSession('owner@example.invalid', 'stale-csrf');
    let done = sessions.signOut();
    (await next(LOGOUT)).flush({ error: 'browser_csrf_required' }, { status: 403, statusText: 'Forbidden' });
    (await next(BOOTSTRAP)).flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'fresh-csrf' });
    expect(await done).toBe('uncertain');
    expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('fresh-csrf');
    done = sessions.signOut();
    const again = await next(LOGOUT);
    control(again, 'fresh-csrf');
    again.flush(null, { status: 204, statusText: 'No Content' });
    expect(await done).toBe('signed-out');
  });

  it('refreshes a stale presentation once for concurrent Vault refusals and keeps the session marker (#435)', async () => {
    configure();
    auth.setBrowserSession('owner@example.invalid', 'stale-csrf');
    const marker = auth.token();
    const first = sessions.refreshPresentation(), second = sessions.refreshPresentation();
    const request = await next(BOOTSTRAP);
    control(request, null);
    request.flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'fresh-csrf' });
    await Promise.all([first, second]);
    http.expectNone(BOOTSTRAP);
    expect(auth.token()).toBe(marker);
    expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('fresh-csrf');
  });

  it('clears the tab when the refresh finds no session and does nothing once signed out (#435)', async () => {
    configure();
    auth.setBrowserSession('owner@example.invalid', 'stale-csrf');
    let done = sessions.refreshPresentation();
    (await next(BOOTSTRAP)).flush({}, { status: 401, statusText: 'Unauthorized' });
    await done;
    expect(auth.signedIn()).toBe(false);
    done = sessions.refreshPresentation();
    await done;
    http.expectNone(BOOTSTRAP);
  });

  it('refreshes nothing in bearer builds (#435)', async () => {
    configure('bearer');
    await sessions.refreshPresentation();
    http.expectNone(() => true);
  });

  it('does not send a queued sign-out once the session it captured has changed', async () => {
    configure();
    auth.setBrowserSession('owner@example.invalid', 'first-csrf');
    const signIn = sessions.signIn('owner@example.invalid', PASSWORD);
    const bootstrap = await next(BOOTSTRAP);
    const signOut = sessions.signOut();
    // While the sign-out waits for the lock, the tab adopts a new view of the session.
    bootstrap.flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'second-csrf' });
    await signIn;
    expect(await signOut).toBe('uncertain');
    http.expectNone(LOGOUT);
    expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('second-csrf');
  });

  it('renews once when sign-in finds a revoked session cookie', async () => {
    configure();
    const result = sessions.signIn('owner@example.invalid', PASSWORD);
    (await next(BOOTSTRAP)).flush({ error: 'browser_session_required' }, { status: 401, statusText: 'Unauthorized' });
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    const login = await next(LOGIN);
    control(login, 'bootstrap-csrf');
    login.flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'session-csrf' });
    expect(await result).toEqual({ outcome: 'signed-in' });
  });

  it('shares one anonymous discovery between concurrent callers', async () => {
    configure();
    const first = sessions.discover(), second = sessions.discover();
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    expect(await first).toBe(false);
    expect(await second).toBe(false);
  });

  it('re-asks the server when another tab announces a change, ignoring anything else', async () => {
    configure();
    auth.setBrowserSession('owner@example.invalid', 'session-csrf');
    const other = new BroadcastChannel(BROWSER_SESSION_CHANNEL);
    other.postMessage({ csrf: 'forged' });
    other.postMessage('signed-in-but-not-fixed');
    await new Promise(resolve => setTimeout(resolve, 20));
    http.expectNone(BOOTSTRAP);
    expect(auth.signedIn()).toBe(true);
    // A late notice after this tab already holds the live session keeps it, with the server's current CSRF value.
    other.postMessage('signed-in');
    const marker = auth.token();
    (await next(BOOTSTRAP)).flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'current-csrf' });
    await heard(() => expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('current-csrf'));
    expect(auth.signedIn()).toBe(true);
    // The same session is not a session change for the pages: the marker is kept.
    expect(auth.token()).toBe(marker);
    // A different account presented by the server is a change.
    other.postMessage('signed-in');
    (await next(BOOTSTRAP)).flush({ authenticated: true, email: 'other@example.invalid', csrf: 'other-csrf' });
    await heard(() => expect(auth.email()).toBe('other@example.invalid'));
    expect(auth.token()).not.toBe(marker);
    other.postMessage('signed-out');
    (await next(BOOTSTRAP)).flush({ authenticated: false, csrf: 'bootstrap-csrf' });
    await heard(() => expect(auth.signedIn()).toBe(false));
    // A signed-out tab ignores notices and allocates nothing.
    other.postMessage('signed-in');
    await new Promise(resolve => setTimeout(resolve, 20));
    http.expectNone(BOOTSTRAP);
    other.close();
  });

  it('clears the tab when another tab signed out and the bootstrap is refused or gets no answer', async () => {
    configure();
    const other = new BroadcastChannel(BROWSER_SESSION_CHANNEL);
    for (const status of [429, 503, 0]) {
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      other.postMessage('signed-out');
      const request = await next(BOOTSTRAP);
      if (status === 0) request.error(new ProgressEvent('error'));
      else request.flush({ error: 'limited' }, { status, statusText: 'Refused' });
      await vi.waitFor(() => expect(auth.signedIn()).toBe(false), { timeout: 2000 });
    }
    // After a sign-in notice, a refused bootstrap keeps the tab: nothing says this browser's session ended.
    auth.setBrowserSession('owner@example.invalid', 'session-csrf');
    other.postMessage('signed-in');
    (await next(BOOTSTRAP)).flush({ error: 'limited' }, { status: 429, statusText: 'Too Many Requests' });
    await new Promise(resolve => setTimeout(resolve, 20));
    expect(auth.signedIn()).toBe(true);
    other.close();
  });

  it('clears cookies with the browser header only and reports the status, without signing out', async () => {
    configure();
    auth.setBrowserSession('owner@example.invalid', 'session-csrf');
    for (const [answer, expected] of [[204, 204], [409, 409], [0, 0]]) {
      const done = sessions.clearCookies();
      const request = await next('/api/v1/browser/clear');
      control(request, null);
      expect(request.request.body).toEqual({});
      if (answer) request.flush(null, { status: answer, statusText: 'Answer' });
      else request.error(new ProgressEvent('error'), { status: 0, statusText: 'Offline' });
      expect(await done).toBe(expected);
    }
    expect(auth.signedIn()).toBe(true);
  });

  it('refuses sign-in and discovery without Web Locks', async () => {
    configure();
    const locks = Object.getOwnPropertyDescriptor(Navigator.prototype, 'locks');
    Object.defineProperty(navigator, 'locks', { value: undefined, configurable: true });
    try {
      expect(sessions.supported()).toBe(false);
      expect(await sessions.signIn('owner@example.invalid', PASSWORD)).toEqual({ outcome: 'unsupported' });
      expect(await sessions.discover()).toBe(false);
      http.expectNone(BOOTSTRAP);
    } finally {
      delete (navigator as unknown as Record<string, unknown>)['locks'];
      if (locks) expect(typeof navigator.locks.request).toBe('function');
    }
  });

  /** #413 slice 8c: owner operations on the browser session. */
  describe('confirming saved AI keys (ADR-0041 §5)', () => {
    const CONFIRM = '/api/v1/account/ai-keys/confirm';
    const confirmation = { until: '2026-12-31T22:00:00Z', usesLeft: 50, saveUntil: null };

    it('takes the new CSRF value, keeps the session marker that forms watch, and tells other tabs', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf', true);
      const marker = auth.token();
      const told: unknown[] = [];const channel = new BroadcastChannel(BROWSER_SESSION_CHANNEL);channel.onmessage = event => told.push(event.data);
      const result = sessions.confirmAiKeys({ password: PASSWORD, code: '123456' });
      const request = await next(CONFIRM);
      control(request, 'session-csrf');
      expect(request.request.body).toEqual({ password: PASSWORD, code: '123456' });
      request.flush({ csrf: 'new-csrf', expiresAt: '2027-01-01T00:00:00Z', confirmation });
      expect(await result).toEqual({ outcome: 'done', confirmation });
      expect(auth.token()).toBe(marker);expect(auth.emailVerified()).toBe(true);
      expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('new-csrf');
      await heard(() => expect(told).toEqual(['signed-in']));
      // And only once.
      await new Promise(resolve => setTimeout(resolve, 20));expect(told).toEqual(['signed-in']);channel.close();
    });

    it('changes nothing on a wrong answer', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const result = sessions.confirmAiKeys({ code: '000000' });
      (await next(CONFIRM)).flush({ error: 'AI_KEY_CODE_INCORRECT' }, { status: 403, statusText: 'Forbidden' });
      expect(await result).toEqual({ outcome: 'refused', status: 403, error: 'AI_KEY_CODE_INCORRECT' });
      expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    });

    it('checks the session once when the answer is lost, and signs the tab out only if the server did', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const kept = sessions.confirmAiKeys({ code: '123456' });
      (await next(CONFIRM)).error(new ProgressEvent('error'));
      (await next(BOOTSTRAP)).flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'fresh-csrf' });
      expect(await kept).toEqual({ outcome: 'uncertain' });
      expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('fresh-csrf');

      const ended = sessions.confirmAiKeys({ code: '123456' });
      (await next(CONFIRM)).flush({ error: 'AI_KEY_FAILED' }, { status: 503, statusText: 'Service Unavailable' });
      (await next(BOOTSTRAP)).flush(null, { status: 401, statusText: 'Unauthorized' });
      expect(await ended).toEqual({ outcome: 'refused', status: 503, error: 'AI_KEY_FAILED' });
      expect(auth.signedIn()).toBe(false);
    });

    it('waits for a confirmation under way before it says whether a refused request’s session is over', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const confirmed = sessions.confirmAiKeys({ code: '123456' });
      const request = await next(CONFIRM);
      const live = sessions.stillSignedIn();
      await new Promise(resolve => setTimeout(resolve, 20));
      http.expectNone(BOOTSTRAP);
      request.flush({ csrf: 'new-csrf', confirmation });
      expect((await confirmed).outcome).toBe('done');
      (await next(BOOTSTRAP)).flush({ authenticated: true, email: 'owner@example.invalid', csrf: 'newer-csrf' });
      expect(await live).toBe(true);
      expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('newer-csrf');
    });

    it('asks for a passkey by the step it is for', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const check = sessions.passkeyCheck('ai-key-use');
      const request = await next('/api/v1/browser/passkey-check');
      expect(request.request.body).toEqual({ purpose: 'ai-key-use' });
      request.flush({ error: 'browser_passkey_none' }, { status: 409, statusText: 'Conflict' });
      expect((await check).outcome).toBe('refused');
    });
  });

  describe('owner operations', () => {
    const LOGOUT_ALL = '/api/v1/browser/logout-all';
    const CHANGE = '/api/v1/browser/password';

    it('signs out everywhere with CSRF and the password, then clears the tab and tells other tabs', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const told: unknown[] = [];const channel = new BroadcastChannel(BROWSER_SESSION_CHANNEL);channel.onmessage = event => told.push(event.data);
      const result = sessions.signOutEverywhere(PASSWORD);
      const request = await next(LOGOUT_ALL);
      control(request, 'session-csrf');
      expect(request.request.body).toEqual({ currentPassword: PASSWORD });
      request.flush(null, { status: 204, statusText: 'No Content' });
      expect(await result).toEqual({ outcome: 'done' });
      expect(auth.signedIn()).toBe(false);
      await heard(() => expect(told.length).toBe(1));
      await new Promise(resolve => setTimeout(resolve, 20));expect(told.length).toBe(1);channel.close();
    });

    it('keeps the tab signed in on a wrong password and reports the fixed error', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const result = sessions.signOutEverywhere('wrong');
      (await next(LOGOUT_ALL)).flush({ error: 'browser_password_incorrect' }, { status: 403, statusText: 'Forbidden' });
      expect(await result).toEqual({ outcome: 'refused', status: 403, error: 'browser_password_incorrect' });
      expect(auth.signedIn()).toBe(true);
    });

    it('clears the tab when the session is already gone (401) and reports a lost answer as uncertain', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      let result = sessions.signOutEverywhere(PASSWORD);
      (await next(LOGOUT_ALL)).flush({}, { status: 401, statusText: 'Unauthorized' });
      expect(await result).toEqual({ outcome: 'refused', status: 401, error: undefined });
      expect(auth.signedIn()).toBe(false);
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      result = sessions.signOutEverywhere(PASSWORD);
      (await next(LOGOUT_ALL)).error(new ProgressEvent('error'));
      expect(await result).toEqual({ outcome: 'uncertain' });
      expect(auth.signedIn()).toBe(true);
    });

    it('changes the password and adopts the fresh session and CSRF value as a new session', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf', true);
      const before = auth.token();
      const result = sessions.changePassword(PASSWORD, 'Synthetic replacement passphrase!43');
      const request = await next(CHANGE);
      control(request, 'session-csrf');
      expect(request.request.body).toEqual({ currentPassword: PASSWORD, newPassword: 'Synthetic replacement passphrase!43' });
      request.flush({ authenticated: true, email: 'owner@example.invalid', emailVerified: true, csrf: 'fresh-csrf' });
      expect(await result).toEqual({ outcome: 'done' });
      expect(auth.token()).not.toBe(before);
      expect(auth.authHeaders().get(BROWSER_CSRF_HEADER)).toBe('fresh-csrf');
      expect(auth.emailVerified()).toBe(true);
    });

    it('treats a malformed success as uncertain and does not run once another lifecycle change took over', async () => {
      configure();
      auth.setBrowserSession('owner@example.invalid', 'session-csrf');
      const result = sessions.changePassword(PASSWORD, 'Synthetic replacement passphrase!43');
      (await next(CHANGE)).flush({ authenticated: true, email: 'owner@example.invalid' });
      expect(await result).toEqual({ outcome: 'uncertain' });
      auth.clearSession();
      expect(await sessions.changePassword(PASSWORD, 'x')).toEqual({ outcome: 'refused', status: 401 });
      http.expectNone(CHANGE);
    });
  });
});
