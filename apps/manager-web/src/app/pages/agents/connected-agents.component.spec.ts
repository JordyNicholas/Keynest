import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { endedBecause, utcDay } from './agents';
import { ConnectedAgentsComponent } from './connected-agents.component';

const URL_ = '/api/v1/account/agents';
const LIVE = { id: 'a1', name: 'Claude Code', known: true, approvedAt: '2026-12-31T12:00:00Z', expiresAt: '2027-01-07T12:00:00Z',
  waiting: false, lastUsedOn: '2026-12-31' };
const ENDED = { ...LIVE, id: 'a2', endedAt: '2026-12-31T13:00:00Z', endReason: 'CODE_REUSED' };
const ADDED = { id: 'b1', clientId: 'keynest-agent-b1', name: 'My <b>agent</b>', returnAddress: 'https://agent.example/callback', addedAt: LIVE.approvedAt };
const LISTING = { address: 'https://keynest.example/api/v1/mcp', connections: [LIVE], past: [ENDED], added: [ADDED] };

describe('Connected agents on the Account page (ADR-0044)', () => {
  let http: HttpTestingController;
  let refresh: ReturnType<typeof vi.fn>;
  let fixture: ComponentFixture<ConnectedAgentsComponent>;
  let host: HTMLElement;

  function create(cookie = true) {
    refresh = vi.fn(() => Promise.resolve());
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: cookie ? 'browser-cookie' : 'bearer' },
      { provide: BrowserSessionService, useValue: { refreshPresentation: refresh } }] });
    const auth = TestBed.inject(AuthService);
    if (cookie) auth.setBrowserSession('owner@example.invalid', 'synthetic-csrf'); else auth.setSession('synthetic-session', 'owner@example.invalid');
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(ConnectedAgentsComponent);
    host = fixture.nativeElement;
    fixture.detectChanges();
  }
  function list(body: object = LISTING) { http.expectOne(URL_).flush(body);fixture.detectChanges(); }
  function open(body: object = LISTING, cookie = true) {
    create(cookie);list(body);fixture.componentInstance.open.set(true);fixture.detectChanges();
  }
  const press = (selector: string) => { host.querySelector<HTMLElement>(selector)!.click();fixture.detectChanges(); };
  const text = () => host.textContent!.replace(/\s+/g, ' ');
  afterEach(() => { http.verify();TestBed.inject(AuthService).clearSession(); });

  it('shows nothing while this Keynest doesn’t offer agent connections', () => {
    for (const status of [404, 401]) { // 401: a server from before agent connections
      create();http.expectOne(URL_).flush({ error: 'x' }, { status, statusText: 'Refused' });fixture.detectChanges();
      expect(text().trim()).toBe('');TestBed.resetTestingModule();
    }
    create();list();
  });

  it('lists live and past connections and added agents, with names as text', () => {
    open();
    expect(host.querySelector('#agents-address')!.textContent).toBe(LISTING.address);
    expect(host.querySelector('#agents-list')!.textContent).toContain('Claude Code');
    expect(host.querySelector('#agents-list')!.textContent).toContain('Last used on ' + utcDay('2026-12-31'));
    expect(host.querySelector('#agents-past')!.textContent).toContain('used twice');
    expect(host.querySelector('.agent-client-id')!.textContent).toBe('keynest-agent-b1');
    expect(host.querySelector('#agents-added')!.textContent).toContain('My <b>agent</b>');expect(host.querySelector('b')).toBeNull();
  });

  it('drops malformed rows and says when nothing is connected', () => {
    open({ address: 7, connections: [null, { id: 'x' }, 'y'], past: 'no', added: [{ id: 'z' }] });
    expect(host.querySelector('#agents-none')).not.toBeNull();expect(host.querySelector('li')).toBeNull();
  });

  it('disconnects after one question, then reads the list again', () => {
    open();press('.agent-disconnect');
    expect(host.querySelector('#agent-disconnect-question')!.textContent).toContain('Disconnect Claude Code?');
    http.expectNone(`${URL_}/a1/disconnect`);press('#agent-disconnect-confirm');
    const request = http.expectOne(`${URL_}/a1/disconnect`);
    expect(request.request.headers.get('X-Keynest-CSRF')).toBe('synthetic-csrf');expect(request.request.body).toEqual({});
    request.flush({ disconnected: true });list({ ...LISTING, connections: [] });
    expect(host.querySelector('#agents-notice')!.textContent).toContain('is disconnected');
    expect(host.querySelector('#agents-none')).not.toBeNull();
  });

  it('adds an agent with a name and a return address, and explains a refusal', () => {
    open();press('#agent-add');
    const name = host.querySelector<HTMLInputElement>('#agent-name')!, address = host.querySelector<HTMLInputElement>('#agent-return-address')!;
    name.value = ' Other agent ';address.value = 'https://other.example/callback';press('#agent-add-submit');
    const refused = http.expectOne(`${URL_}/added`);
    expect(refused.request.body).toEqual({ name: 'Other agent', returnAddress: 'https://other.example/callback' });
    refused.flush({ error: 'AGENT_RETURN_ADDRESS' }, { status: 400, statusText: 'Bad Request' });fixture.detectChanges();
    expect(text()).toContain('exactly as the agent gives it');expect(name.value).toBe(' Other agent ');
    press('#agent-add-submit');http.expectOne(`${URL_}/added`).flush(ADDED);list();
    expect(host.querySelector('#agents-notice')!.textContent).toContain('Other agent is added');
    expect(host.querySelector('#agent-add-form')).toBeNull();
  });

  it('removes an added agent after one question', () => {
    open();press('.agent-remove');
    expect(host.querySelector('#agent-remove-question')!.textContent).toContain('ends its connections');
    press('#agent-remove-confirm');http.expectOne(`${URL_}/added/b1/remove`).flush({ removed: true });list({ ...LISTING, added: [] });
    expect(host.querySelector('#agents-notice')!.textContent).toContain('is removed');
  });

  it('lets a bearer session disconnect, and nothing else', () => {
    open(LISTING, false);
    expect(host.querySelector('#agents-bearer')).not.toBeNull();expect(host.querySelector('#agent-add')).toBeNull();
    expect(host.querySelector('.agent-remove')).toBeNull();expect(host.querySelector('.agent-disconnect')).not.toBeNull();
  });

  it('reads the list again when no answer came, and refreshes a stale page', () => {
    open();press('.agent-disconnect');press('#agent-disconnect-confirm');
    http.expectOne(`${URL_}/a1/disconnect`).error(new ProgressEvent('error'));list();
    expect(text()).toContain('Check the list');
    press('#agent-disconnect-confirm');
    http.expectOne(`${URL_}/a1/disconnect`).flush({ error: 'browser_csrf_invalid' }, { status: 403, statusText: 'Forbidden' });fixture.detectChanges();
    expect(refresh).toHaveBeenCalledOnce();expect(text()).toContain('out of date');
  });

  it('offers to try again when the list can’t be read', () => {
    create();http.expectOne(URL_).flush({}, { status: 503, statusText: 'Busy' });fixture.componentInstance.open.set(true);fixture.detectChanges();
    press('#agents-reload');list();expect(host.querySelector('#agents-list')).not.toBeNull();
  });

  it('has words for every way a connection ends', () => {
    const reasons = ['DISCONNECTED', 'SIGNED_OUT', 'EXPIRED', 'NEVER_USED', 'CODE_REUSED', 'OWNER_SIGNED_OUT', 'AGENT_REMOVED', 'ADDRESS_CHANGED', 'SWITCHED_OFF'];
    expect(new Set(reasons.map(endedBecause)).size).toBe(reasons.length);expect(reasons.map(endedBecause)).not.toContain('It ended');
    expect(endedBecause('NEW_ONE')).toBe('It ended');
  });
});
