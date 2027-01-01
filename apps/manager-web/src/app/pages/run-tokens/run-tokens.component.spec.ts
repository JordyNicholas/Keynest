import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MatDialog } from '@angular/material/dialog';
import { of } from 'rxjs';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { ConfirmRunTokenDialogComponent } from './confirm-run-token-dialog.component';
import { RunTokensEndingComponent } from './run-tokens-ending.component';
import { RunTokensComponent } from './run-tokens.component';

const URL = '/api/v1/account/run-tokens';
const TOKEN = `keynest_run_${'s'.repeat(43)}`;
const LISTED = { id: 'token-1', readable: true, name: 'Website deploy', variables: [{ name: 'DATABASE_PASSWORD', itemId: 'item-1' },
  { name: 'GONE', itemId: 'item-9' }], createdAt: '2026-12-31T10:00:00Z', expiresAt: '2027-01-30T10:00:00Z', lastUsedAt: '2026-12-31T11:00:00Z', uses: 3 };
const NONE = { available: true, secondFactor: true, limit: 20, tokens: [] as object[] };
const PAGE = { items: [{ id: 'item-1', label: 'Database', kind: 'login', url: 'https://db.example' }, { id: 'item-2', label: 'Stripe live key', kind: 'api-token' },
  { id: 'item-3', label: 'Codes', kind: 'recovery-codes' }, { id: 'item-4', label: 'Key', kind: 'authenticator-key' }, { id: 'item-5', label: '', unavailable: true }] };

describe('Run tokens (ADR-0043)', () => {
  let http: HttpTestingController;
  let outcome: unknown;
  let ask: ReturnType<typeof vi.fn>;
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] });
    sessionStorage.clear();localStorage.clear();
    outcome = undefined;
    ask = vi.fn(() => ({ afterClosed: () => of(outcome) }));
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: MatDialog, useValue: { open: ask, getDialogById: () => undefined } }] });
    http = TestBed.inject(HttpTestingController);
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
  });
  afterEach(() => {
    http.verify();TestBed.inject(AuthService).clearSession();vi.useRealTimers();
    expect(JSON.stringify([{ ...localStorage }, { ...sessionStorage }])).not.toContain(TOKEN);
  });

  function open(body: { tokens: object[] }) {
    const fixture = TestBed.createComponent(RunTokensComponent);fixture.detectChanges();
    http.expectOne({ url: URL, method: 'GET' }).flush(body);fixture.detectChanges();
    if (body.tokens.length) http.expectOne('/api/v1/vault/items').flush([{ id: 'item-1', label: 'Database' }]);
    fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    const click = (selector: string) => { host.querySelector<HTMLButtonElement>(selector)!.click();fixture.detectChanges(); };
    const type = (selector: string, value: string) => {
      const field = host.querySelector<HTMLInputElement>(selector)!;field.value = value;field.dispatchEvent(new Event('input'));fixture.detectChanges();
    };
    const searched = (query: string, page: object = PAGE) => {
      vi.advanceTimersByTime(300);fixture.detectChanges();
      const request = http.expectOne('/api/v1/vault/items/search');
      expect(request.request.body.query).toBe(query);
      request.flush(page);fixture.detectChanges();
    };
    const submit = () => { host.querySelector('#run-token-form')!.dispatchEvent(new Event('submit', { cancelable: true }));fixture.detectChanges(); };
    return { fixture, host, click, type, searched, submit };
  }

  it('lists what each token covers and its use, and never a token', () => {
    const { host } = open({ ...NONE, tokens: [LISTED, { ...LISTED, id: 'token-2', readable: false, name: null, variables: [], lastUsedAt: null, uses: 0 }] });
    const text = host.querySelector('#run-tokens-list')!.textContent!;
    expect(text).toContain('Website deploy');expect(text).toContain('DATABASE_PASSWORD from Database');
    expect(text).toContain('GONE from an item Keynest can’t show now');expect(text).toContain('Used 3 times');
    expect(text).toContain('A token Keynest can’t read now');
  });

  it('only lists and revokes when the server has them off', () => {
    const { host } = open({ ...NONE, available: false, tokens: [LISTED] } as typeof NONE);
    expect(host.querySelector('#run-tokens-off')!.textContent).toContain('none of these work now');
    expect(host.querySelector('#run-token-new')).toBeNull();expect(host.querySelector('.run-token-revoke')).not.toBeNull();
  });

  it('asks before it revokes, and treats a token that is gone as revoked', () => {
    const { host, fixture, click } = open({ ...NONE, tokens: [LISTED] });
    click('.run-token-revoke');
    expect(host.querySelector('#run-token-revoke-question')!.textContent).toContain('stop working at once');
    click('#run-token-revoke-confirm');
    const request = http.expectOne(`${URL}/token-1/revoke`);
    expect(request.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    request.flush({ error: 'RUN_TOKEN_MISSING' }, { status: 404, statusText: 'Not Found' });
    http.expectOne({ url: URL, method: 'GET' }).flush(NONE);fixture.detectChanges();
    expect(host.querySelector('#run-tokens-notice')!.textContent).toContain('“Website deploy” is revoked');
    expect(host.querySelector('#run-tokens-list')).toBeNull();
  });

  it('keeps the token in the list when revoking is not confirmed', () => {
    const { host, fixture, click } = open({ ...NONE, tokens: [LISTED] });
    click('.run-token-revoke');click('#run-token-revoke-confirm');
    http.expectOne(`${URL}/token-1/revoke`).flush({ error: 'RUN_TOKEN_FAILED' }, { status: 503, statusText: 'Unavailable' });
    fixture.detectChanges();
    expect(host.textContent).toContain('couldn’t confirm that this token is revoked');
    expect(host.querySelector('#run-tokens-list')).not.toBeNull();
  });

  it('offers only the kinds a token may cover, suggests names, and shows the new token once', () => {
    const { host, fixture, click, type, searched, submit } = open(NONE);
    click('#run-token-new');searched('');
    const offered = [...host.querySelectorAll('#run-token-choices li')].map((entry) => entry.textContent);
    expect(offered).toHaveLength(2);expect(offered[0]).toContain('Database');expect(offered[1]).toContain('API token');
    submit();
    expect(host.textContent).toContain('Give the token a name');expect(ask).not.toHaveBeenCalled();
    type('#run-token-name', '  Website deploy ');submit();
    expect(host.textContent).toContain('Add at least one item');
    click('[aria-label="Add Stripe live key"]');click('[aria-label="Add Database"]');
    expect(host.querySelector('#run-token-choices')).toBeNull();
    expect(host.querySelector<HTMLInputElement>('#run-token-variable-0')!.value).toBe('STRIPE_LIVE_KEY');
    type('#run-token-variable-1', 'STRIPE_LIVE_KEY');submit();
    expect(host.querySelector('#run-token-problem-1')!.textContent).toContain('can’t share');expect(ask).not.toHaveBeenCalled();
    type('#run-token-variable-1', 'LD_PRELOAD');expect(host.querySelector('#run-token-problem-1')!.textContent).toContain('doesn’t allow');
    type('#run-token-variable-1', 'DATABASE_PASSWORD');
    host.querySelector<HTMLSelectElement>('#run-token-days')!.value = '7';
    host.querySelector('#run-token-days')!.dispatchEvent(new Event('change'));

    outcome = { refused: 'Not that one.', items: ['item-1'] };submit();
    expect(ask.mock.calls[0][0]).toBe(ConfirmRunTokenDialogComponent);
    expect(ask.mock.calls[0][1].data).toEqual({ name: 'Website deploy', expiresInDays: 7, variables: [
      { name: 'STRIPE_LIVE_KEY', itemId: 'item-2' }, { name: 'DATABASE_PASSWORD', itemId: 'item-1' }] });
    expect(host.textContent).toContain('Not that one.');expect(host.querySelectorAll('.run-token-refused')).toHaveLength(1);
    outcome = undefined;submit();
    expect(host.querySelector<HTMLInputElement>('#run-token-name')!.value).toContain('Website deploy');

    outcome = { made: { token: TOKEN, name: 'Website deploy', expiresAt: '2027-01-07T10:00:00Z' } };submit();
    expect(host.querySelector('#run-token-value')!.textContent).toBe(TOKEN);
    expect([...host.querySelectorAll('input')].some((field) => field.value.includes(TOKEN))).toBe(false);
    click('#run-token-done');
    expect(host.textContent).not.toContain(TOKEN);expect(host.querySelector('#run-token-new')).not.toBeNull();
    vi.advanceTimersByTime(300);fixture.detectChanges();
  });

  it('says when the search or the list fails, and when the limit is reached', () => {
    const failing = open(NONE);
    failing.click('#run-token-new');vi.advanceTimersByTime(300);
    http.expectOne('/api/v1/vault/items/search').flush({}, { status: 500, statusText: 'Error' });failing.fixture.detectChanges();
    expect(failing.host.textContent).toContain('couldn’t search your Vault');
    failing.fixture.destroy();
    const full = open({ ...NONE, limit: 1, tokens: [LISTED] } as typeof NONE);
    expect(full.host.querySelector('#run-tokens-full')).not.toBeNull();expect(full.host.querySelector('#run-token-new')).toBeNull();
    full.fixture.destroy();
  });

  it('forgets a new token when the session ends', () => {
    const { host, fixture, click, type, searched, submit } = open(NONE);
    click('#run-token-new');searched('');type('#run-token-name', 'Deploy');click('[aria-label="Add Database"]');
    outcome = { made: { token: TOKEN, name: 'Deploy', expiresAt: '2027-01-07T10:00:00Z' } };submit();
    expect(host.textContent).toContain(TOKEN);
    TestBed.inject(AuthService).clearSession();fixture.detectChanges();
    expect(host.textContent).not.toContain(TOKEN);
  });

  it('shows nothing of one owner after another signs in', () => {
    const { host, fixture } = open({ ...NONE, tokens: [LISTED] });
    expect(host.textContent).toContain('Website deploy');
    TestBed.inject(AuthService).setBrowserSession('other@example.invalid', 'other-csrf');fixture.detectChanges();
    expect(host.textContent).not.toContain('Website deploy');expect(host.textContent).not.toContain('Database');
    http.expectOne({ url: URL, method: 'GET' }).flush({ ...NONE, tokens: [{ ...LISTED, name: 'Backup job' }] });fixture.detectChanges();
    http.expectOne('/api/v1/vault/items').flush([{ id: 'item-1', label: 'Mail' }]);fixture.detectChanges();
    expect(host.querySelector('#run-tokens-list')!.textContent).toContain('DATABASE_PASSWORD from Mail');
  });

  it('keeps saying that a token may exist, and says when the search shows only a part', () => {
    const { host, fixture, click, type, searched, submit } = open(NONE);
    click('#run-token-new');searched('', { ...PAGE, totalMatches: 80 });
    expect(host.textContent).toContain('more matches than shown');
    type('#run-token-name', 'Deploy');click('[aria-label="Add Database"]');
    outcome = { unsure: 'It may exist.' };submit();
    vi.advanceTimersByTime(6000);fixture.detectChanges();
    expect(host.querySelector('#run-tokens-notice')!.textContent).toContain('It may exist.');
    expect(host.querySelector<HTMLInputElement>('#run-token-name')!.value).toBe('Deploy');
  });

  it('copies the new token, or says that it could not', async () => {
    const { host, fixture, click, type, searched, submit } = open(NONE);
    click('#run-token-new');searched('');type('#run-token-name', 'Deploy');click('[aria-label="Add Database"]');
    outcome = { made: { token: TOKEN, name: 'Deploy', expiresAt: '2027-01-07T10:00:00Z' } };submit();
    const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('refused'));
    click('#run-token-copy');await fixture.whenStable();await Promise.resolve();fixture.detectChanges();
    expect(write).toHaveBeenCalledWith(TOKEN);expect(host.textContent).toContain('Token copied');
    click('#run-token-copy');await fixture.whenStable();await Promise.resolve();fixture.detectChanges();
    expect(host.textContent).toContain('copy it yourself');
    write.mockRestore();
  });

  it('says how many tokens a sign-out ends', () => {
    let asked = 0;
    const shown = (tokens: object[] | null) => {
      const fixture = TestBed.createComponent(RunTokensEndingComponent);fixture.detectChanges();
      if (!asked++) expect((fixture.nativeElement as HTMLElement).textContent).toContain('if you have any');
      const request = http.expectOne({ url: URL, method: 'GET' });
      if (tokens) request.flush({ ...NONE, tokens });else request.flush({}, { status: 500, statusText: 'Error' });
      fixture.detectChanges();
      return (fixture.nativeElement as HTMLElement).textContent!.trim();
    };
    expect(shown([])).toBe('');
    expect(shown([LISTED])).toContain('ends your run token.');
    expect(shown([LISTED, { ...LISTED, id: 'token-2' }])).toContain('ends your 2 run tokens');
    expect(shown(null)).toContain('if you have any');
  });
});
