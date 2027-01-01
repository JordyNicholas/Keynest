import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys } from '../../auth/passkey';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { ConfirmRunTokenDialogComponent, proofRefusal } from './confirm-run-token-dialog.component';
import { RunTokens } from './run-tokens';

const URL = '/api/v1/account/run-tokens';
const TOKEN = `keynest_run_${'s'.repeat(43)}`;
const REQUEST = { name: 'Deploy', expiresInDays: 30, variables: [{ name: 'A', itemId: 'item-1' }] };
const MADE = { token: TOKEN, details: { id: 'token-1', readable: true, name: 'Deploy', variables: [], createdAt: '2026-12-31T10:00:00Z',
  expiresAt: '2027-01-30T10:00:00Z', lastUsedAt: null, uses: 0 } };

describe('Confirming a run token (ADR-0043 §5)', () => {
  let http: HttpTestingController;
  let close: ReturnType<typeof vi.fn>;
  let check: ReturnType<typeof vi.fn>;
  let get: ReturnType<typeof vi.fn>;
  let dialog: { close: unknown; beforeClosed: () => Subject<void>; disableClose: boolean };
  beforeEach(() => {
    close = vi.fn();check = vi.fn();get = vi.fn();
    dialog = { close, beforeClosed: () => new Subject<void>(), disableClose: false };
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: MatDialogRef, useValue: dialog }, { provide: MAT_DIALOG_DATA, useValue: REQUEST },
      { provide: BrowserSessionService, useValue: { passkeyCheck: check, refreshPresentation: vi.fn() } },
      { provide: Passkeys, useValue: { supported: () => true, get } }] });
    http = TestBed.inject(HttpTestingController);
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
  });
  afterEach(() => { http.verify();TestBed.inject(AuthService).clearSession(); });

  function open(twoStep: boolean) {
    TestBed.inject(RunTokens).secondFactor.set(twoStep);
    const fixture = TestBed.createComponent(ConfirmRunTokenDialogComponent);fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    const field = (id: string) => host.querySelector<HTMLInputElement>(`#confirm-run-token-${id}`)!;
    const submit = (password: string, code?: string) => {
      field('password').value = password;if (code !== undefined) field('code').value = code;
      host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));fixture.detectChanges();
    };
    const sent = () => http.expectOne({ url: URL, method: 'POST' });
    return { fixture, host, field, submit, sent };
  }
  const listedAgain = () => http.expectOne({ url: URL, method: 'GET' }).flush({ available: true, secondFactor: true, limit: 20, tokens: [] });

  it('sends the password alone without two-step sign-in, and closes with the token', () => {
    const { host, field, submit, sent } = open(false);
    expect(field('code')).toBeNull();expect(host.querySelector('#confirm-run-token-passkey')).toBeNull();
    submit('');expect(host.textContent).toContain('Enter your current Keynest password');
    submit('synthetic password');
    expect(field('password').value).toBe('');expect(dialog.disableClose).toBe(true);
    const request = sent();
    expect(request.request.body).toEqual({ ...REQUEST, password: 'synthetic password' });
    request.flush(MADE);listedAgain();
    expect(close).toHaveBeenCalledWith({ made: { token: TOKEN, name: 'Deploy', expiresAt: '2027-01-30T10:00:00Z' } });
  });

  it('needs a code with two-step sign-in, and asks again after a wrong one', () => {
    const { fixture, host, submit, sent } = open(true);
    submit('synthetic password', '12');expect(host.textContent).toContain('six-digit code');
    submit('synthetic password', '123 456');
    const request = sent();expect(request.request.body.code).toBe('123456');
    request.flush({ error: 'RUN_TOKEN_CODE_INCORRECT' }, { status: 403, statusText: 'Forbidden' });fixture.detectChanges();
    expect(host.textContent).toContain('That code is not right');expect(close).not.toHaveBeenCalled();expect(dialog.disableClose).toBe(false);
  });

  it('uses a passkey made for a run token', async () => {
    check.mockResolvedValue({ outcome: 'ready', options: { challenge: 'x' } });
    get.mockResolvedValue({ outcome: 'done', credential: '{"id":"key"}' });
    const { fixture, host, field, sent } = open(true);
    field('password').value = 'synthetic password';
    host.querySelector<HTMLButtonElement>('#confirm-run-token-passkey')!.click();
    // Not whenStable: the request it sends keeps the app busy until it is answered below.
    await vi.waitFor(() => expect(fixture.componentInstance.sending()).toBe(true));
    expect(get).toHaveBeenCalledWith({ challenge: 'x' }, expect.anything());
    expect(check).toHaveBeenCalledWith('run-token');
    const request = sent();
    expect(request.request.body).toEqual({ ...REQUEST, password: 'synthetic password', passkey: '{"id":"key"}' });
    request.flush(MADE);listedAgain();
    expect(close).toHaveBeenCalled();
  });

  it('goes back to the form when the token itself is refused', () => {
    const { submit, sent } = open(false);
    submit('synthetic password');
    sent().flush({ error: 'RUN_TOKEN_ITEMS_REFUSED', items: ['item-1'] }, { status: 409, statusText: 'Conflict' });
    listedAgain();
    expect(close).toHaveBeenCalledWith({ refused: expect.stringContaining('marked items'), items: ['item-1'] });
  });

  it('says that a token may exist when no answer came', () => {
    const { submit, sent } = open(false);
    submit('synthetic password');sent().error(new ProgressEvent('error'));listedAgain();
    expect(close).toHaveBeenCalledWith({ unsure: expect.stringContaining('revoke it') });
  });

  it('says the same when a proxy answers instead of Keynest', () => {
    const { submit, sent } = open(false);
    submit('synthetic password');sent().flush('<html>', { status: 504, statusText: 'Gateway Timeout' });listedAgain();
    expect(close).toHaveBeenCalledWith({ unsure: expect.stringContaining('revoke it') });
  });

  it('asks for a code next time when two-step sign-in was just turned on', () => {
    const { fixture, field, submit, sent } = open(false);
    submit('synthetic password');
    sent().flush({ error: 'RUN_TOKEN_CODE_REQUIRED' }, { status: 403, statusText: 'Forbidden' });listedAgain();
    expect(close).toHaveBeenCalledWith({ refused: expect.stringContaining('needs a code'), items: [] });
    expect(field('code')).toBeNull();fixture.destroy();
    const next = TestBed.createComponent(ConfirmRunTokenDialogComponent);next.detectChanges();
    expect((next.nativeElement as HTMLElement).querySelector('#confirm-run-token-code')).not.toBeNull();
  });

  it('closes and sends nothing more when the session ends', () => {
    const { fixture, submit, sent } = open(false);
    submit('synthetic password');const request = sent();
    TestBed.inject(AuthService).clearSession();fixture.detectChanges();
    expect(request.cancelled).toBe(true);expect(close).toHaveBeenCalledWith();
  });

  it('explains each refusal', () => {
    expect(proofRefusal(403, 'RUN_TOKEN_CONFIRMATION_CLOSED')).toContain('sign in again');
    expect(proofRefusal(403, 'RUN_TOKEN_PASSKEY_REQUIRED')).toContain('passkey');
    expect(proofRefusal(429, 'RATE_LIMITED')).toContain('Wait a minute');expect(proofRefusal(503, 'RUN_TOKEN_FAILED')).toContain('could not make');
  });
});
