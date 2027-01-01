import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { routes } from '../../app.routes';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys } from '../../auth/passkey';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { PAGE_ADDRESS, returnTarget } from './agents';
import { ConnectPageComponent, approvalRefusal } from './connect.component';

const PASSWORD = 'Synthetic current credential';
const QUERY = 'response_type=code&client_id=https%3A%2F%2Fagent.example%2Fid&state=a%2Bb&state=c';
const READY = { status: 'ready', agent: 'Claude Code', known: true, returnsTo: 'localhost', onThisComputer: true,
  alreadyConnected: 0, days: [1, 7, 30], cancel: 'http://localhost:4100/callback?error=access_denied&state=x' };
const METADATA = '/api/v1/mcp/metadata', CHECK = '/api/v1/account/agents/check', APPROVE = '/api/v1/account/agents/approve';
const TWO_STEP = '/api/v1/account/second-factor';

describe('Approval page for an AI agent (ADR-0044)', () => {
  let replace: ReturnType<typeof vi.fn>;
  let discover: ReturnType<typeof vi.fn>;
  let check: ReturnType<typeof vi.fn>;
  let refresh: ReturnType<typeof vi.fn>;
  let prompt: ReturnType<typeof vi.fn>;
  let http: HttpTestingController;
  let fixture: ComponentFixture<ConnectPageComponent>;
  let host: HTMLElement;

  function open({ query = QUERY, signedIn = true, cookie = true } = {}) {
    replace = vi.fn();
    refresh = vi.fn(() => Promise.resolve());
    check = vi.fn(() => Promise.resolve({ outcome: 'ready', options: { challenge: 'c3ludGhldGlj' } }));
    prompt = vi.fn(() => Promise.resolve({ outcome: 'done', credential: '{"id":"synthetic"}' }));
    discover = vi.fn(async () => { if (signedIn) TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'synthetic-csrf'); });
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' },
      { provide: SESSION_TRANSPORT, useValue: cookie ? 'browser-cookie' : 'bearer' },
      { provide: PAGE_ADDRESS, useValue: { search: query ? '?' + query : '', replace } },
      { provide: Passkeys, useValue: { supported: () => true, get: prompt } },
      { provide: BrowserSessionService, useValue: { enabled: cookie, supported: () => true, discover, passkeyCheck: check,
        refreshPresentation: refresh, cancelCodeStep: vi.fn(), hasCodeStep: () => false } }] });
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(ConnectPageComponent);
    host = fixture.nativeElement;
    fixture.detectChanges();
  }
  async function settle() { await fixture.whenStable();fixture.detectChanges(); }
  /** For a step that ends with a request still open, which whenStable() would wait for. */
  async function turn() { fixture.detectChanges();await new Promise((done) => setTimeout(done));fixture.detectChanges(); }
  async function offered(options = {}) { open(options);http.expectOne(METADATA).flush({ resource: 'x' });await settle(); }
  async function ready(answer: object = READY, twoStep = false, passkeyRequired = false) {
    await offered();
    http.expectOne(CHECK).flush(answer);
    http.expectOne(TWO_STEP).flush({ enabled: twoStep, passkeyRequired });
    await settle();
  }
  const field = (id: string) => host.querySelector<HTMLInputElement>('#' + id)!;
  const press = (id: string) => { field(id).click();fixture.detectChanges(); };
  const text = () => host.textContent!.replace(/\s+/g, ' ');
  async function refusedWith(status: number, error: string) {
    http.expectOne(APPROVE).flush({ error }, { status, statusText: 'Refused' });await settle();
  }
  afterEach(() => { http.verify();TestBed.inject(AuthService).clearSession(); });

  it('asks for nothing while this Keynest doesn’t offer agent connections', async () => {
    for (const status of [401, 404]) { // 401: a server from before agent connections
      open({ signedIn: false });
      http.expectOne(METADATA).flush({ error: 'x' }, { status, statusText: 'Refused' });await settle();
      expect(host.querySelector('#connect-off')).not.toBeNull();
      expect(host.querySelector('input')).toBeNull();expect(discover).not.toHaveBeenCalled();
      if (status === 401) TestBed.resetTestingModule();
    }
  });

  it('sends nothing at all from a build with bearer sessions', () => {
    open({ cookie: false });
    expect(host.querySelector('#connect-bearer')).not.toBeNull();expect(host.querySelector('input')).toBeNull();
  });

  it('asks nobody to sign in for a page opened by hand or with too much in its address', async () => {
    for (const query of ['', 'a='.padEnd(4097, 'x')]) {
      await offered({ query, signedIn: false });
      expect(host.querySelector('#connect-refused')!.textContent).toContain('couldn’t read');
      expect(discover).not.toHaveBeenCalled();
      TestBed.resetTestingModule();open();http.expectOne(METADATA);TestBed.resetTestingModule();
    }
    open();http.expectOne(METADATA).flush({});await settle();http.expectOne(CHECK);
  });

  it('signs in on the page itself, names no agent before that, and then checks the same request', async () => {
    await offered({ signedIn: false });
    expect(host.querySelector('kn-auth-form')).not.toBeNull();expect(text()).not.toContain('Claude');expect(text()).not.toContain('Create an account');
    http.expectNone(CHECK);
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'synthetic-csrf');await settle();
    const request = http.expectOne(CHECK);
    expect(request.request.body).toEqual({ query: QUERY }); // the repeated parameter stays, for the API to refuse
    expect(request.request.headers.get('X-Keynest-CSRF')).toBe('synthetic-csrf');
  });

  it('shows who asks, what they get, and the address to return to', async () => {
    await ready();
    expect(host.querySelector('h1')!.textContent).toBe('Connect Claude Code to Keynest?');
    expect(text()).toContain('An app on this computer says it is Claude Code. Keynest can’t prove that.');
    expect(text()).toContain('It can’t see your Vault');
    expect(text()).toContain('goes to the company that runs its AI model');
    expect(host.querySelector('#connect-returns-to')!.textContent).toBe('localhost');
    expect(host.querySelector('#connect-account')!.textContent).toContain('owner@example.invalid');
    expect(host.querySelector('#connect-already')).toBeNull();
    expect(host.querySelector<HTMLInputElement>('input[name=connectDays]:checked')!.value).toBe('7');
    expect(host.querySelector('#connect-code')).toBeNull();
  });

  it('names the website for a hosted agent, and shows a typed name as text', async () => {
    await ready({ ...READY, agent: '<img src=x onerror=alert(1)>', known: false, onThisComputer: false, returnsTo: 'agent.example', alreadyConnected: 2 });
    expect(host.querySelector('#connect-who')!.textContent).toContain('agent.example will be connected, as <img src=x');
    expect(host.querySelector('img')).toBeNull();
    expect(host.querySelector('#connect-already')!.textContent).toContain('already has 2 connections');
  });

  it('approves with the password and the chosen days, then leaves for the address the API built', async () => {
    await ready();
    host.querySelector<HTMLInputElement>('input[name=connectDays][value="30"]')!.click();
    field('connect-password').value = PASSWORD;press('connect-approve');
    expect(field('connect-password').value).toBe('');
    const request = http.expectOne(APPROVE);
    expect(request.request.body).toEqual({ query: QUERY, days: '30', password: PASSWORD });
    request.flush({ status: 'approved', location: 'http://localhost:4100/callback?code=synthetic&iss=x' });await settle();
    expect(replace).toHaveBeenCalledExactlyOnceWith('http://localhost:4100/callback?code=synthetic&iss=x');
    expect(host.querySelector('#connect-leaving')).not.toBeNull();expect(host.querySelector('input')).toBeNull();
    expect(text()).not.toContain('synthetic&');
    // A sign-out in another tab now must not bring the sign-in form up.
    TestBed.inject(AuthService).clearSession();await settle();
    expect(host.querySelector('#connect-leaving')).not.toBeNull();
  });

  it('asks for a code when two-step sign-in is on, and never sends one of the wrong shape', async () => {
    await ready(READY, true);
    expect(field('connect-code').form!.getAttribute('autocomplete')).toBe('off'); // or browsers write the code to disk
    field('connect-password').value = PASSWORD;field('connect-code').value = '12ab';press('connect-approve');
    http.expectNone(APPROVE);expect(text()).toContain('six-digit code');
    field('connect-password').value = PASSWORD;field('connect-code').value = '123 456';press('connect-approve');
    expect(http.expectOne(APPROVE).request.body).toEqual({ query: QUERY, days: '7', password: PASSWORD, code: '123456' });
  });

  it('asks for the second step when the API needs one that the page didn’t know about', async () => {
    await offered();http.expectOne(CHECK).flush(READY);
    http.expectOne(TWO_STEP).flush({}, { status: 503, statusText: 'Busy' });await settle();
    expect(host.querySelector('#connect-code')).toBeNull();
    field('connect-password').value = PASSWORD;press('connect-approve');
    await refusedWith(403, 'AGENT_SECOND_STEP_NEEDED');
    expect(host.querySelector('#connect-code')).not.toBeNull();expect(text()).toContain('Two-step sign-in is on');
  });

  it('uses a passkey made for this step only', async () => {
    await ready(READY, true);
    press('connect-passkey');expect(check).not.toHaveBeenCalled();expect(text()).toContain('Enter your Keynest password');
    field('connect-password').value = PASSWORD;press('connect-passkey');
    expect(field('connect-password').value).toBe('');await turn();
    expect(check).toHaveBeenCalledExactlyOnceWith('agent-approve');
    expect(http.expectOne(APPROVE).request.body).toEqual({ query: QUERY, days: '7', password: PASSWORD, passkey: '{"id":"synthetic"}' });
  });

  it('sends nothing when the passkey is not used', async () => {
    await ready(READY, true);prompt.mockResolvedValueOnce({ outcome: 'cancelled' });
    field('connect-password').value = PASSWORD;press('connect-passkey');await settle();await settle();
    http.expectNone(APPROVE);expect(text()).toContain('The passkey was not used');
    expect(field('connect-approve').disabled).toBe(false);
  });

  it('asks for no code where only a passkey is accepted', async () => {
    await ready(READY, true, true);
    expect(host.querySelector('#connect-code')).toBeNull();expect(host.querySelector('#connect-passkey-only')).not.toBeNull();
    field('connect-password').value = PASSWORD;press('connect-approve');await turn();
    expect(check).toHaveBeenCalledExactlyOnceWith('agent-approve');
    expect(http.expectOne(APPROVE).request.body).toEqual({ query: QUERY, days: '7', password: PASSWORD, passkey: '{"id":"synthetic"}' });
  });

  it('tells the agent when the owner cancels', async () => {
    await ready();press('connect-cancel');
    expect(replace).toHaveBeenCalledExactlyOnceWith(READY.cancel);http.expectNone(APPROVE);
  });

  it('keeps a request it can’t trust on the page, and passes on an error the agent may hear', async () => {
    for (const [problem, words] of [['UNKNOWN_AGENT', 'doesn’t know this agent'], ['RETURN_ADDRESS', 'isn’t listed for this agent'],
      ['UNREADABLE', 'couldn’t read'], ['toString', 'couldn’t read']]) {
      await offered();http.expectOne(CHECK).flush({ status: 'refused', problem, location: 'https://evil.example/' });await settle();
      expect(host.querySelector('#connect-refused')!.textContent).toContain(words);
      expect(replace).not.toHaveBeenCalled();expect(host.querySelector('input')).toBeNull();TestBed.resetTestingModule();
    }
    await offered();
    http.expectOne(CHECK).flush({ status: 'return', location: 'https://agent.example/callback?error=invalid_scope' });await settle();
    expect(replace).toHaveBeenCalledExactlyOnceWith('https://agent.example/callback?error=invalid_scope');
  });

  it('never leaves for an address no agent can have', async () => {
    await ready();field('connect-password').value = PASSWORD;press('connect-approve');
    http.expectOne(APPROVE).flush({ status: 'approved', location: 'javascript:alert(1)' });await settle();
    expect(replace).not.toHaveBeenCalled();expect(host.querySelector('#connect-trouble')).not.toBeNull();
    for (const address of ['javascript:alert(1)', 'data:text/html,x', 'http://evil.example/', 'http://localhost.evil.example/',
      'http://127.0.0.1@evil.example/', 'https://user:pass@agent.example/', '/vault', '//evil.example', '', null, 7])
      expect(returnTarget(address), String(address)).toBeNull();
    for (const address of ['https://agent.example/callback?code=1', 'http://localhost:1/', 'http://127.0.0.1:65535/a', 'http://[::1]:80/a?b'])
      expect(returnTarget(address), address).toBe(new URL(address).href);
  });

  it('says what went wrong, clears what was typed and lets the owner try again', async () => {
    await ready();
    for (const [status, code, words] of [[403, 'AGENT_PASSWORD_INCORRECT', 'password is not right'],
      [403, 'AGENT_APPROVAL_CLOSED', 'Sign out, sign in again'], [409, 'AGENT_TOO_MANY_CONNECTIONS', 'Disconnect one'],
      [503, 'AGENT_PASSWORD_BUSY', 'busy'], [429, 'rate_limited', 'Wait a minute'], [500, 'x', 'could not connect']] as const) {
      field('connect-password').value = PASSWORD;press('connect-approve');await refusedWith(status, code);
      expect(text()).toContain(words);expect(field('connect-password').value).toBe('');
      expect(field('connect-approve').disabled).toBe(false);
    }
    field('connect-password').value = PASSWORD;press('connect-approve');
    http.expectOne(APPROVE).error(new ProgressEvent('error'));await settle();
    expect(text()).toContain('did not answer');expect(replace).not.toHaveBeenCalled();
    expect(approvalRefusal(403, 'AGENT_CODE_ALREADY_USED')).toContain('next one');
    expect(approvalRefusal(403, 'AGENT_PASSKEY_REQUIRED')).toContain('use a passkey');
  });

  it('refreshes a stale page without sending the password twice', async () => {
    await ready();field('connect-password').value = PASSWORD;press('connect-approve');
    await refusedWith(403, 'browser_csrf_invalid');
    expect(refresh).toHaveBeenCalledOnce();http.expectNone(APPROVE);expect(text()).toContain('out of date');
  });

  it('goes back to signing in when the session ends, and drops what was typed and any late answer', async () => {
    await ready();field('connect-password').value = PASSWORD;press('connect-approve');
    const late = http.expectOne(APPROVE);
    TestBed.inject(AuthService).clearSession();await turn();
    expect(late.cancelled).toBe(true);expect(host.querySelector('kn-auth-form')).not.toBeNull();
    expect(host.querySelector('#connect-password')).toBeNull();expect(text()).not.toContain('Claude');
  });

  it('clears the password when the page is hidden', async () => {
    await ready();field('connect-password').value = PASSWORD;
    document.dispatchEvent(new Event('visibilitychange'));expect(field('connect-password').value).toBe('');
  });

  it('can be tried again after no answer', async () => {
    open();http.expectOne(METADATA).error(new ProgressEvent('error'));await settle();
    expect(host.querySelector('#connect-trouble')).not.toBeNull();
    press('connect-retry');http.expectOne(METADATA).flush({});await settle();http.expectOne(CHECK);
  });

  it('opens without a guard that could send people elsewhere', () => {
    open();http.expectOne(METADATA);
    const route = routes.find(({ path }) => path === 'connect')!;
    expect(route.canActivate).toBeUndefined();expect(route.redirectTo).toBeUndefined();
  });
});
