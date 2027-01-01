import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { Passkeys } from '../../auth/passkey';
import { API_BASE_URL } from '../../injectionTokens';
import { PasskeysComponent } from './passkeys.component';
import { giveRunTokens, runTokensStub } from '../../../testing/run-tokens';
import { RunTokens } from '../run-tokens/run-tokens';

const URL = '/api/v1/account/passkeys';
const PASSWORD = 'Synthetic account passphrase!42';
const LAPTOP = { id: '00000000-0000-4000-8000-000000000001', name: 'Work laptop', createdAt: '2026-12-21T10:00:00Z',
  lastUsedAt: null, backedUp: false };
const OPTIONS = { challenge: 'c3ludGhldGlj', rpId: 'localhost' };
const RESPONSE = '{"id":"synthetic","type":"public-key"}';

describe('Account passkeys (ADR-0034 §7)', () => {
  let http: HttpTestingController;
  let auth: AuthService;
  let prompt: { supported: ReturnType<typeof vi.fn>; get: ReturnType<typeof vi.fn>; create: ReturnType<typeof vi.fn> };
  let check: ReturnType<typeof vi.spyOn>;

  beforeEach(() => {
    sessionStorage.clear();
    prompt = { supported: vi.fn(() => true), get: vi.fn(), create: vi.fn() };
    TestBed.configureTestingModule({ providers: [runTokensStub(), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: Passkeys, useValue: prompt }] });
    http = TestBed.inject(HttpTestingController);
    auth = TestBed.inject(AuthService);
    auth.setSession('tab-session', 'owner@example.invalid');
    check = vi.spyOn(TestBed.inject(BrowserSessionService), 'passkeyCheck').mockResolvedValue({ outcome: 'ready', options: OPTIONS });
  });
  afterEach(() => { http.verify();auth.clearSession(); });

  const settle = () => new Promise(resolve => setTimeout(resolve));

  async function open(listing: object) {
    const fixture = TestBed.createComponent(PasskeysComponent);
    const changed = vi.fn();fixture.componentInstance.changed.subscribe(changed);
    http.expectOne(URL).flush(listing);await settle();fixture.detectChanges();
    return { fixture, component: fixture.componentInstance, host: fixture.nativeElement as HTMLElement, changed };
  }

  it('adds a passkey with the password and a code, then the browser prompt, and lists it', async () => {
    const { fixture, component, host, changed } = await open({ required: false, passkeys: [] });
    expect(host.querySelector('#passkeys-none')).not.toBeNull();
    expect(host.querySelector('#passkey-required-needs')?.textContent).toContain('Add a passkey first');
    (host.querySelector('#passkeys-add') as HTMLButtonElement).click();fixture.detectChanges();
    expect(component.name()).toBe('My passkey');
    expect(host.querySelector<HTMLInputElement>('#passkey-code')!.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files
    component.name.set('Work laptop');component.password.set(PASSWORD);component.code.set('123 456');
    prompt.create.mockResolvedValue({ outcome: 'done', credential: RESPONSE });
    const adding = component.add();
    expect(component.password()).toBe('');expect(component.code()).toBe('');
    const options = http.expectOne(`${URL}/options`);
    expect(options.request.body).toEqual({ password: PASSWORD, code: '123456' });
    options.flush({ options: OPTIONS });await settle();
    expect(prompt.create).toHaveBeenCalledWith(OPTIONS, expect.anything());
    const add = http.expectOne(URL);
    expect(add.request.method).toBe('POST');
    expect(add.request.body).toEqual({ name: 'Work laptop', credential: RESPONSE });
    add.flush(LAPTOP);await adding;
    expect(component.notice()).toContain('Work laptop');expect(changed).toHaveBeenCalled();expect(component.busy()).toBe(false);
    http.expectOne(URL).flush({ required: false, passkeys: [LAPTOP] });await settle();fixture.detectChanges();
    expect(host.querySelector('#passkeys-list')?.textContent).toContain('Work laptop');
    expect(host.querySelector('#passkeys-list')?.textContent).toContain('Not used yet');
    expect(host.querySelector('#passkey-required-on')).not.toBeNull();
    expect(check).not.toHaveBeenCalled();
  });

  it('sends nothing more when the browser prompt is closed', async () => {
    const { component } = await open({ required: false, passkeys: [] });
    component.begin('add');component.password.set(PASSWORD);component.code.set('123456');
    prompt.create.mockResolvedValue({ outcome: 'cancelled' });
    const adding = component.add();
    http.expectOne(`${URL}/options`).flush({ options: OPTIONS });await adding;
    expect(component.error()).toContain('prompt was closed');expect(component.stage()).toBe('add');
    http.expectNone(URL);
  });

  it('turns Passkey required on with a passkey and off with a recovery code', async () => {
    const { fixture, component, host } = await open({ required: false, passkeys: [LAPTOP] });
    giveRunTokens(2);component.begin('required-on');fixture.detectChanges();
    expect(host.textContent).toContain('ends your 2 run tokens');
    const again = vi.mocked(TestBed.inject(RunTokens).load);again.mockClear();
    component.password.set(PASSWORD);
    prompt.get.mockResolvedValue({ outcome: 'done', credential: RESPONSE });
    const on = component.requireOn();await settle();
    expect(check).toHaveBeenCalledWith('required');expect(prompt.get).toHaveBeenCalledWith(OPTIONS, expect.anything());
    const request = http.expectOne(`${URL}/required`);
    expect(request.request.body).toEqual({ required: true, password: PASSWORD, passkey: RESPONSE });
    request.flush({ required: true });await on;
    expect(component.notice()).toContain('Passkey required is on');expect(component.busy()).toBe(false);
    expect(again).toHaveBeenCalledTimes(1);
    http.expectOne(URL).flush({ required: true, passkeys: [LAPTOP] });await settle();fixture.detectChanges();
    expect(host.querySelector('#passkey-required-state')?.textContent).toContain('On');

    component.begin('required-off');component.toggleRecoveryCode();
    component.password.set(PASSWORD);component.code.set('not a code');await component.requireOff();
    expect(component.error()).toContain('recovery codes');http.expectNone(`${URL}/required`);
    component.password.set(PASSWORD);component.code.set('abcd-efgh-jkmn-pqrs');
    const off = component.requireOff();
    const offRequest = http.expectOne(`${URL}/required`);
    expect(offRequest.request.body).toEqual({ required: false, password: PASSWORD, recoveryCode: 'abcd-efgh-jkmn-pqrs' });
    offRequest.flush({ required: false });await off;
    expect(component.notice()).toContain('Passkey required is off');
    http.expectOne(URL).flush({ required: false, passkeys: [LAPTOP] });await settle();
  });

  it('adds with a passkey instead of a code while Passkey required is on', async () => {
    const { fixture, component, host } = await open({ required: true, passkeys: [LAPTOP] });
    component.begin('add');fixture.detectChanges();
    expect(host.querySelector('#passkey-code')).toBeNull();
    component.name.set('Phone');component.password.set(PASSWORD);
    prompt.get.mockResolvedValue({ outcome: 'done', credential: RESPONSE });
    prompt.create.mockResolvedValue({ outcome: 'done', credential: RESPONSE });
    const adding = component.add();await settle();
    expect(check).toHaveBeenCalledWith('add');
    const options = http.expectOne(`${URL}/options`);
    expect(options.request.body).toEqual({ password: PASSWORD, passkey: RESPONSE });
    options.flush({ options: OPTIONS });await settle();
    http.expectOne(URL).flush({ ...LAPTOP, name: 'Phone' });await adding;
    http.expectOne(URL).flush({ required: true, passkeys: [LAPTOP] });await settle();
  });

  it('renames and removes, and explains why the last passkey stays while Passkey required is on', async () => {
    const { component } = await open({ required: true, passkeys: [LAPTOP] });
    component.begin('rename', LAPTOP);expect(component.name()).toBe('Work laptop');
    component.name.set('Home laptop');
    const renaming = component.rename();
    const rename = http.expectOne(`${URL}/${LAPTOP.id}/rename`);
    expect(rename.request.body).toEqual({ name: 'Home laptop' });
    rename.flush({ ...LAPTOP, name: 'Home laptop' });await renaming;
    http.expectOne(URL).flush({ required: true, passkeys: [{ ...LAPTOP, name: 'Home laptop' }] });await settle();

    component.begin('remove', LAPTOP);component.password.set(PASSWORD);
    const removing = component.remove();
    const remove = http.expectOne(`${URL}/${LAPTOP.id}/remove`);
    expect(remove.request.body).toEqual({ password: PASSWORD });
    remove.flush({ code: 'PASSKEY_LAST_REQUIRED' }, { status: 409, statusText: 'Conflict' });await removing;
    expect(component.error()).toBe('Turn off Passkey required before removing your last passkey.');
    expect(component.stage()).toBe('remove');
  });

  it('offers no new passkey in a browser without passkeys, and turns the switch off with a recovery code there', async () => {
    prompt.supported.mockReturnValue(false);
    const { fixture, component, host } = await open({ required: true, passkeys: [LAPTOP] });
    expect(host.querySelector('#passkeys-unsupported')).not.toBeNull();
    expect(host.querySelector('#passkeys-add')).toBeNull();
    component.begin('required-off');fixture.detectChanges();
    const field = host.querySelector<HTMLInputElement>('#passkey-recovery-code')!;
    expect(field.getAttribute('autocomplete')).toBe('one-time-code'); // or Edge keeps the code in its form data
    expect(field.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the code to their session files
    component.password.set(PASSWORD);component.code.set('ABCD-EFGH-JKMN-PQRS');
    const off = component.requireOff();
    const request = http.expectOne(`${URL}/required`);
    expect(request.request.body).toEqual({ required: false, password: PASSWORD, recoveryCode: 'ABCD-EFGH-JKMN-PQRS' });
    expect(check).not.toHaveBeenCalled();
    request.flush({ required: false });
    await off;
    http.expectOne(URL).flush({ required: false, passkeys: [LAPTOP] });await settle();
  });
});
