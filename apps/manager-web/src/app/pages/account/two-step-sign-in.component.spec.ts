import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys } from '../../auth/passkey';
import { API_BASE_URL } from '../../injectionTokens';
import { TwoStepSignInComponent } from './two-step-sign-in.component';
import { giveRunTokens, runTokensStub } from '../../../testing/run-tokens';
import { RunTokens } from '../run-tokens/run-tokens';

const URL = '/api/v1/account/second-factor';
const AI_KEYS = '/api/v1/account/ai-keys';
const OFF = { enabled: false, enabledAt: null, recoveryCodesLeft: 0, setupAvailable: true };
const ON = { enabled: true, enabledAt: '2026-12-16T10:00:00Z', recoveryCodesLeft: 10, setupAvailable: true };
const CODES = ['AAAA-BBBB-CCCC-DDDD', 'EEEE-FFFF-GGGG-HHHH', 'JJJJ-KKKK-LLLL-MMMM', 'NNNN-PPPP-QQQQ-RRRR', 'SSSS-TTTT-UUUU-VVVV',
  'WWWW-XXXX-YYYY-ZZZZ', '2222-3333-4444-5555', '6666-7777-8888-9999', 'ABCD-EFGH-JKMN-PQRS', 'TUVW-XYZ2-3456-789A'];

describe('Account two-step sign-in (ADR-0029 §7)', () => {
  let http: HttpTestingController;
  let auth: AuthService;

  beforeEach(() => {
    sessionStorage.clear();
    TestBed.configureTestingModule({ providers: [runTokensStub(), provideHttpClient(), provideHttpClientTesting(), { provide: API_BASE_URL, useValue: '/api/v1' }] });
    http = TestBed.inject(HttpTestingController);
    auth = TestBed.inject(AuthService);
    auth.setSession('tab-session', 'owner@example.invalid');
  });
  afterEach(() => { http.verify();auth.clearSession(); });

  function open(status: object) {
    const fixture = TestBed.createComponent(TwoStepSignInComponent);
    const request = http.expectOne(URL);
    expect(request.request.method).toBe('GET');
    expect(request.request.headers.get('Authorization')).toBe('Bearer tab-session');
    request.flush(status);fixture.detectChanges();
    return { fixture, component: fixture.componentInstance, host: fixture.nativeElement as HTMLElement };
  }

  it('says that turning it on ends the run tokens too, and has them read again', () => {
    giveRunTokens(2);
    const { fixture, component, host } = open(OFF);
    component.begin('password');fixture.detectChanges();
    expect(host.textContent).toContain('ends your 2 run tokens');
    const again = vi.mocked(TestBed.inject(RunTokens).load);again.mockClear();
    component.stage.set('scan');component.code.set('123456');component.confirmSetup();
    http.expectOne(`${URL}/confirm`).flush({ recoveryCodes: CODES });
    expect(again).toHaveBeenCalledTimes(1);
  });

  it('turns it on: password, QR code and key, a code, then recovery codes the owner confirms saving', () => {
    const { fixture, component, host } = open(OFF);
    expect(host.querySelector('#two-step-state')?.textContent).toContain('Off');
    (host.querySelector('#two-step-enable') as HTMLButtonElement).click();fixture.detectChanges();
    component.startSetup();expect(component.error()).toContain('password');http.expectNone(`${URL}/setup`);
    component.password.set('Synthetic account passphrase!42');component.startSetup();
    expect(component.password()).toBe('');
    const setup = http.expectOne(`${URL}/setup`);
    expect(setup.request.body).toEqual({ password: 'Synthetic account passphrase!42' });
    setup.flush({ otpauthUri: 'otpauth://totp/Keynest:owner%40example.invalid?secret=JBSWY3DPEHPK3PXP&issuer=Keynest',
      secret: 'JBSWY3DPEHPK3PXP', expiresAt: '2026-12-16T10:10:00Z' });
    fixture.detectChanges();
    expect(host.querySelector('svg.two-step-qr path')?.getAttribute('d')).toMatch(/^M\d+ \d+h1v1h-1z/);
    expect(host.querySelector('#two-step-secret')?.textContent).toBe('JBSW Y3DP EHPK 3PXP');
    expect(host.innerHTML).not.toContain('otpauth://');
    expect(host.querySelector<HTMLInputElement>('#two-step-confirm-code')!.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files

    component.code.set('12345');component.confirmSetup();expect(component.error()).toContain('6-digit');
    component.code.set('123 456');component.confirmSetup();
    const confirm = http.expectOne(`${URL}/confirm`);
    expect(confirm.request.body).toEqual({ code: '123456' });
    confirm.flush({ recoveryCodes: CODES });fixture.detectChanges();
    expect(component.secret()).toBe('');expect(component.qr()).toBeNull();
    expect(host.querySelectorAll('#two-step-recovery-codes li')).toHaveLength(10);
    const done = host.querySelector('#two-step-done') as HTMLButtonElement;
    expect(done.disabled).toBe(true);
    component.finishCodes();expect(component.stage()).toBe('codes');
    (host.querySelector('#two-step-saved') as HTMLInputElement).click();fixture.detectChanges();
    expect(done.disabled).toBe(false);
    done.click();fixture.detectChanges();
    expect(component.recoveryCodes()).toEqual([]);
    expect(component.notice()).toContain('is on');
    http.expectOne(URL).flush(ON);fixture.detectChanges();
    expect(host.querySelector('#two-step-state')?.textContent).toContain('On');
    expect(host.querySelector('#two-step-codes-left')?.textContent).toContain('10 of 10');
    expect(host.querySelector('#two-step-low-codes')).toBeNull();
  });

  it('warns when few recovery codes are left and makes new ones with the password and a code', () => {
    const { fixture, component, host } = open({ ...ON, recoveryCodesLeft: 2 });
    expect(host.querySelector('#two-step-low-codes')?.textContent).toContain('only 2 recovery codes');
    component.begin('regenerate');fixture.detectChanges();
    expect(host.querySelector<HTMLInputElement>('#two-step-code')!.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files
    component.password.set('Synthetic account passphrase!42');component.code.set('654321');component.regenerate();
    const request = http.expectOne(`${URL}/recovery-codes`);
    expect(request.request.body).toEqual({ password: 'Synthetic account passphrase!42', code: '654321' });
    request.flush({ recoveryCodes: CODES });fixture.detectChanges();
    expect(host.textContent).toContain('The old ones no longer work');
    component.saved.set(true);component.finishCodes();
    expect(component.notice()).toContain('New recovery codes');
    http.expectOne(URL).flush(ON);
  });

  it('turns it off with a recovery code and reports a wrong code without leaving the step', () => {
    const { fixture, component, host } = open(ON);
    component.begin('disable');fixture.detectChanges();
    expect(host.querySelector('#two-step-saved-keys')?.textContent).toContain('deletes any AI provider keys');
    // ADR-0041 §4: turning it off deletes the saved AI keys, so this step says so first when there are any.
    http.expectOne(AI_KEYS).flush({ available: true, secondFactor: true, providers: [], keys: [{ providerId: 'gemini',
      providerName: 'Google Gemini', savedAt: '2026-12-31T10:00:00Z', lastUsedAt: null, refusedAt: null }] });
    fixture.detectChanges();
    expect(host.querySelector('#two-step-saved-keys')?.textContent).toContain('deletes the AI provider keys');
    component.password.set('Synthetic account passphrase!42');component.code.set('000000');component.disable();
    http.expectOne(`${URL}/disable`).flush({ code: 'SECOND_FACTOR_CODE_INVALID' }, { status: 403, statusText: 'Forbidden' });
    expect(component.stage()).toBe('disable');expect(component.error()).toContain('not accepted');
    component.toggleRecoveryCode();fixture.detectChanges();
    const field = host.querySelector<HTMLInputElement>('#two-step-code')!;
    expect(field.getAttribute('autocomplete')).toBe('one-time-code'); // or Edge keeps the code in its form data
    expect(field.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files
    component.password.set('Synthetic account passphrase!42');component.code.set('abcd-efgh-jkmn-pqrs');
    const again = vi.mocked(TestBed.inject(RunTokens).load);again.mockClear();component.disable();
    const request = http.expectOne(`${URL}/disable`);
    expect(request.request.body).toEqual({ password: 'Synthetic account passphrase!42', recoveryCode: 'abcd-efgh-jkmn-pqrs' });
    request.flush({ enabled: false });
    expect(component.stage()).toBe('status');expect(component.notice()).toContain('off');expect(again).toHaveBeenCalledTimes(1);
    http.expectOne(URL).flush(OFF);
    http.expectOne(AI_KEYS).flush({ available: true, secondFactor: false, providers: [], keys: [] });
  });

  it('says when the server keeps setup closed, and drops secrets when the session changes', () => {
    const closed = open({ ...OFF, setupAvailable: false });
    expect(closed.host.querySelector('#two-step-enable')).toBeNull();
    expect(closed.host.querySelector('#two-step-unavailable')).not.toBeNull();
    closed.fixture.destroy();

    const { fixture, component } = open(OFF);
    component.begin('password');component.password.set('Synthetic account passphrase!42');component.startSetup();
    http.expectOne(`${URL}/setup`).flush({ otpauthUri: 'otpauth://totp/Keynest:x?secret=JBSWY3DPEHPK3PXP', secret: 'JBSWY3DPEHPK3PXP', expiresAt: '' });
    expect(component.secret()).toBe('JBSWY3DPEHPK3PXP');
    auth.setSession('other-session', 'other@example.invalid');fixture.detectChanges();
    expect(component.secret()).toBe('');expect(component.qr()).toBeNull();expect(component.status()).toBeNull();
    expect(component.error()).toContain('session changed');
  });

  it('maps refusals to plain messages', () => {
    const { component } = open(ON);
    component.begin('regenerate');
    component.password.set('wrong');component.code.set('123456');component.regenerate();
    http.expectOne(`${URL}/recovery-codes`).flush({ code: 'SECOND_FACTOR_REAUTH_FAILED' }, { status: 403, statusText: 'Forbidden' });
    expect(component.error()).toBe('Account password verification failed. Try again.');
    component.password.set('right');component.code.set('123456');component.regenerate();
    http.expectOne(`${URL}/recovery-codes`).flush({ code: 'RATE_LIMITED' }, { status: 429, statusText: 'Too Many Requests' });
    expect(component.error()).toContain('Too many attempts');
  });
  it('shows the passkeys section once it is on, and makes new codes with a passkey while Passkey required is on (ADR-0034)', async () => {
    const prompt = TestBed.inject(Passkeys);
    vi.spyOn(prompt, 'supported').mockReturnValue(true);
    vi.spyOn(prompt, 'get').mockResolvedValue({ outcome: 'done', credential: '{"id":"synthetic"}' });
    const check = vi.spyOn(TestBed.inject(BrowserSessionService), 'passkeyCheck').mockResolvedValue({ outcome: 'ready', options: { challenge: 'c3ludGhldGlj' } });
    const { fixture, component, host } = open({ ...ON, passkeysAvailable: true, passkeys: 1, passkeyRequired: true });
    http.expectOne('/api/v1/account/passkeys').flush({ required: true, passkeys: [] });
    expect(host.querySelector('#passkeys-heading')?.textContent).toBe('Passkeys');
    component.begin('regenerate');fixture.detectChanges();
    expect(host.querySelector('#two-step-code')).toBeNull();
    component.password.set('Synthetic account passphrase!42');
    const regenerating = component.regenerate();await regenerating;
    expect(check).toHaveBeenCalledWith('recovery-codes');
    const request = http.expectOne(`${URL}/recovery-codes`);
    expect(request.request.body).toEqual({ password: 'Synthetic account passphrase!42', passkey: '{"id":"synthetic"}' });
    request.flush({ recoveryCodes: CODES });
    expect(component.stage()).toBe('codes');
  });

  it('hides the passkeys section when the server has passkeys off', () => {
    const { host } = open({ ...ON, passkeysAvailable: false, passkeys: 0, passkeyRequired: false });
    expect(host.querySelector('#passkeys')).toBeNull();
  });
});
