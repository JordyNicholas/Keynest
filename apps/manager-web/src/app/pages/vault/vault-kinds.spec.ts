import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { By } from '@angular/platform-browser';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from '../../app.routes';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { PASSPHRASE_CHECK_LIMITED } from './credential-kinds';
import { VaultCreatePageComponent } from './vault-create.component';
import { VaultItem } from './vault-item';
import { VaultItemDetailsComponent } from './vault-item-details.component';
import { VaultPage } from './vault-metadata';
import { VaultUpdatePageComponent } from './vault-update.component';
import { VaultPageComponent } from './vault.component';

/** ADR-0031 build step 3: Vault item kinds in Manager Web. All secrets are synthetic. */
const loginId = '00000000-0000-0000-0000-0000000000a1';
const codesId = '00000000-0000-0000-0000-0000000000a2';
const items = '/api/v1/vault/items';
const search = '/api/v1/vault/items/search';
const siteRules = '/api/v1/vault/site-rules';

function providers() {
  return [provideHttpClient(), provideHttpClientTesting(), { provide: API_BASE_URL, useValue: '/api/v1' }];
}

function page(list: VaultItem[]): VaultPage {
  return { asOf: '2026-12-19T12:00:00Z', items: list, totalMatches: list.length, page: 0, size: 10, totalPages: list.length ? 1 : 0,
    counts: { total: list.length, expired: 0, soon: 0, upcoming: 0, later: 0, unset: list.length } };
}

function input(value: string): HTMLInputElement {
  const element = document.createElement('input');element.value = value;return element;
}

describe('Adding an item of another kind', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), ...providers()] });
    TestBed.inject(AuthService).setSession('test-session', 'demo@example.test');
    vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => { http.match(siteRules);http.match(search);http.verify();TestBed.inject(AuthService).clearSession(); });

  function create() {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);fixture.detectChanges();
    const component = fixture.componentInstance;component.label.set('Synthetic item');
    return { fixture, component };
  }

  it('checks a token in the browser first and sends the kind without any site rules', () => {
    const { fixture, component } = create();
    component.selectKind('api-token');fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('The token exactly as the service issued it');
    const refused = input('token with spaces');component.save(new Event('submit'), refused);
    http.expectNone(items);
    expect(component.error()).toContain('doesn’t meet the rules');
    expect(component.details()).toEqual(['Remove whitespace.']);
    expect(refused.value).toBe('token with spaces');

    component.save(new Event('submit'), input('ghp_SyntheticToken1234567890'));
    const request = http.expectOne(items);
    expect(request.request.body).toEqual(expect.objectContaining({ kind: 'api-token', generate: false, password: 'ghp_SyntheticToken1234567890' }));
    expect(request.request.body.policyId).toBeUndefined();
    expect(request.request.body.forItem).toBeUndefined();
    request.flush({});
  });

  it('asks the server to generate a backup passphrase and sends no secret', () => {
    const { component } = create();
    component.selectKind('backup-passphrase');component.mode.set('generate');
    component.save(new Event('submit'), input(''));
    const request = http.expectOne(items);
    expect(request.request.body).toEqual(expect.objectContaining({ kind: 'backup-passphrase', generate: true }));
    expect('password' in request.request.body).toBe(false);
    request.flush({});
  });

  it('explains the account-password comparison limit', () => {
    const { component } = create();
    component.selectKind('backup-passphrase');
    component.save(new Event('submit'), input('a long synthetic backup passphrase'));
    http.expectOne(items).flush({ code: 'VAULT_PASSWORD_CHECK_LIMITED' }, { status: 429, statusText: 'Too Many Requests' });
    expect(component.error()).toBe(PASSPHRASE_CHECK_LIMITED);
  });

  it('keeps a second factor apart, links it to a login and clears the expiry', () => {
    const { fixture, component } = create();
    component.selectKind('recovery-codes');fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('Keep this apart from the password.');
    const field: HTMLTextAreaElement = fixture.nativeElement.querySelector('textarea[name=codes]');
    expect(field.getAttribute('autocomplete')).toBe('off'); // or browsers write the codes to their session files
    // A form of their own: Edge saves the text areas of the form that is sent.
    expect(field.form!.id).toBe('recovery-codes-only');expect(field.form!.getAttribute('autocomplete')).toBe('off');
    expect(field.form!.elements.length).toBe(1);
    fixture.nativeElement.querySelector('form.panel').dispatchEvent(new Event('submit', { cancelable: true }));http.expectNone(items);
    expect(component.error()).toBe('Enter the recovery codes.'); // the browser no longer checks it
    expect(component.expiryDate()).toBeNull();
    component.forItem.set(loginId);
    const codes = document.createElement('textarea');codes.value = 'abcd-1111\nabcd-2222\nABCD-2222';
    component.save(new Event('submit'), codes);
    http.expectNone(items);
    expect(component.details()).toEqual(['Remove the code that appears twice.']);
    codes.value = 'abcd-1111\nabcd-2222';component.save(new Event('submit'), codes);
    const request = http.expectOne(items);
    expect(request.request.body).toEqual(expect.objectContaining({ kind: 'recovery-codes', forItem: loginId, password: 'abcd-1111\nabcd-2222', expiresAt: null }));
    request.flush({ code: 'VAULT_ITEM_DUPLICATE' }, { status: 409, statusText: 'Conflict' });
    expect(component.error()).toBe('These recovery codes are already saved in your Vault.');
  });
});

describe('Changing an item of another kind', () => {
  const tokenItem: VaultItem = { id: 'item-1', label: 'CI token', policyId: 'keynest.kind.api-token.v1', kind: 'api-token', notifyBeforeDays: 14 };
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter(routes), ...providers()] });
    TestBed.inject(AuthService).setSession('test-session', 'demo@example.test');
  });
  afterEach(() => { const http = TestBed.inject(HttpTestingController);http.match(search);http.verify();TestBed.inject(AuthService).clearSession(); });

  async function open(path: string, stored: VaultItem) {
    const harness = await RouterTestingHarness.create(path);
    const http = TestBed.inject(HttpTestingController);
    http.expectOne(`${items}/item-1`).flush(stored);
    http.expectNone(siteRules);
    harness.detectChanges();
    const component = harness.fixture.debugElement.query(By.directive(VaultUpdatePageComponent)).componentInstance as VaultUpdatePageComponent;
    return { harness, http, component, content: harness.routeNativeElement! };
  }

  it('replaces a token under its kind rules, without site rules or a policy ID', async () => {
    const { http, content } = await open('/vault/rotate/item-1', tokenItem);
    expect(content.querySelector('h1')?.textContent).toContain('Replace token');
    const secret = content.querySelector<HTMLInputElement>('#rotation-secret')!;
    expect(secret.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write a revealed secret to their session files
    secret.value = 'ghp_SyntheticReplacement123';
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    content.querySelector('#replace-form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = http.expectOne(`${items}/item-1`);
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ password: 'ghp_SyntheticReplacement123', expiresAt: null, notifyBeforeDays: 14 });
    request.flush({});
  });

  it('keeps replacement recovery codes out of what the browser stores', async () => {
    const { content, component, http } = await open('/vault/rotate/item-1', { ...tokenItem, policyId: 'keynest.kind.recovery-codes.v1', kind: 'recovery-codes' });
    const field = content.querySelector<HTMLTextAreaElement>('#rotation-codes')!;
    expect(field.getAttribute('autocomplete')).toBe('off'); // or browsers write the codes to their session files
    // A form of their own: Edge saves the text areas of the form that is sent.
    expect(field.form!.id).toBe('recovery-codes-only');expect(field.form!.getAttribute('autocomplete')).toBe('off');
    expect(field.form!.elements.length).toBe(1);
    content.querySelector('#replace-form')!.dispatchEvent(new Event('submit', { cancelable: true }));http.expectNone(`${items}/item-1`);
    expect(component.error()).toBe('Enter the new recovery codes.');
  });

  it('generates a replacement backup passphrase in the browser', async () => {
    const { component, content } = await open('/vault/rotate/item-1', { ...tokenItem, kind: 'backup-passphrase', policyId: 'keynest.kind.backup-passphrase.v1' });
    const secret = content.querySelector<HTMLInputElement>('#rotation-secret')!;
    component.generatePassphrase(secret);
    expect(secret.value).toMatch(/^[A-HJ-NP-Za-km-z2-9]{24}$/);
  });

  const key: VaultItem = { ...tokenItem, label: 'Mail key', kind: 'authenticator-key', policyId: 'keynest.kind.authenticator-key.v1', forItem: loginId };

  it('keeps the For link when the owner leaves it alone', async () => {
    const { harness, http, component, content } = await open('/vault/edit/item-1', key);
    component.label.set('Mail key, new phone');harness.detectChanges();
    content.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = http.expectOne(`${items}/item-1`);
    expect(request.request.body).toEqual(expect.objectContaining({ label: 'Mail key, new phone' }));
    expect(request.request.body.forItem).toBeUndefined();request.flush({});
  });

  it('clears the For link with an empty string', async () => {
    const { http, component, content } = await open('/vault/edit/item-1', key);
    component.forItem.set(null);
    content.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const request = http.expectOne(`${items}/item-1`);
    expect(request.request.body.forItem).toBe('');request.flush({});
  });
});

describe('Recovery codes in the item details', () => {
  beforeEach(() => TestBed.configureTestingModule({ providers: [provideRouter([])] }));

  it('lists each revealed code with Mark used, and none for the last code', () => {
    const fixture = TestBed.createComponent(VaultItemDetailsComponent);
    fixture.componentRef.setInput('item', { id: codesId, label: 'Mail codes', policyId: 'keynest.kind.recovery-codes.v1', kind: 'recovery-codes', codesLeft: 3, forItem: loginId });
    fixture.componentRef.setInput('secret', 'abcd-1111\nabcd-2222\nabcd-3333');
    fixture.componentRef.setInput('generation', 4);
    fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    expect(host.textContent).toContain('Recovery codes');expect(host.textContent).toContain('Replace the list');
    expect(host.querySelector('a[href*="item="]')?.getAttribute('href')).toContain(loginId);
    const used: number[] = [];fixture.componentInstance.useCode.subscribe(index => used.push(index));
    const buttons = host.querySelectorAll<HTMLButtonElement>('button.use-code');
    expect(buttons.length).toBe(3);buttons[1].click();expect(used).toEqual([1]);

    fixture.componentRef.setInput('secret', 'abcd-1111');fixture.detectChanges();
    expect(host.querySelectorAll('button.use-code').length).toBe(0);
    expect(host.textContent).toContain('This is the last code.');
  });
});

describe('Vault list with item kinds', () => {
  let http: HttpTestingController;
  const codes: VaultItem = { id: codesId, label: 'Mail codes', policyId: 'keynest.kind.recovery-codes.v1', kind: 'recovery-codes', codesLeft: 3 };
  beforeEach(() => {
    sessionStorage.clear();localStorage.clear();sessionStorage.setItem('keynest.token', 'session-token');
    TestBed.configureTestingModule({ imports: [VaultPageComponent], providers: [provideRouter([]), ...providers()] });
    vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => { http.match(siteRules);http.verify();TestBed.inject(AuthService).clearSession();localStorage.clear(); });

  function start(list: VaultItem[]) {
    const fixture = TestBed.createComponent(VaultPageComponent);
    http.expectOne(search).flush(page(list));fixture.detectChanges();
    return { fixture, component: fixture.componentInstance, host: fixture.nativeElement as HTMLElement };
  }

  it('filters by kind and shows the kind and codes left on each card', () => {
    const { fixture, component, host } = start([codes]);
    expect(host.querySelector('.kind-badge')?.textContent?.replace(/\s+/g, ' ')).toContain('Recovery codes · 3 left');
    component.setKind('api-token');
    const request = http.expectOne(search);
    expect(request.request.body).toEqual(expect.objectContaining({ kind: 'api-token', page: 0 }));
    request.flush(page([]));fixture.detectChanges();
    component.setKind('everything');
    expect('kind' in http.expectOne(search).request.body).toBe(false);
  });

  it('marks a code used with the position and the generation from the reveal', () => {
    const { fixture, component } = start([codes]);
    component.openItem(codesId);fixture.detectChanges();
    http.expectNone(siteRules);
    component.reveal(codesId);
    http.expectOne(`${items}/${codesId}/reveal`).flush({ password: 'abcd-1111\nabcd-2222\nabcd-3333', generation: 4 });fixture.detectChanges();
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    component.useRecoveryCode(codesId, 1);
    expect(component.revealed()).toEqual({});
    const request = http.expectOne(`${items}/${codesId}/recovery-codes/use`);
    expect(request.request.body).toEqual({ index: 1, generation: 4 });
    request.flush({ ...codes, codesLeft: 2 });fixture.detectChanges();
    expect(component.restoreStatus()).toBe('Marked the code used. 2 codes are left.');
    expect(component.items()[0].codesLeft).toBe(2);
  });

  it('asks for a new reveal when the list changed, and needs a reveal first', () => {
    const { fixture, component } = start([codes]);
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    component.useRecoveryCode(codesId, 0);http.expectNone(`${items}/${codesId}/recovery-codes/use`);
    component.openItem(codesId);component.reveal(codesId);
    http.expectOne(`${items}/${codesId}/reveal`).flush({ password: 'abcd-1111\nabcd-2222', generation: 7 });fixture.detectChanges();
    component.useRecoveryCode(codesId, 0);
    http.expectOne(`${items}/${codesId}/recovery-codes/use`).flush({ code: 'VAULT_ITEM_CHANGED' }, { status: 409, statusText: 'Conflict' });
    expect(component.error()).toContain('Reveal it again');
  });

  it('explains a row whose kind disagrees and lets the owner delete it', () => {
    const { host, component } = start([{ id: codesId, label: '', policyId: '', unavailable: true, unavailableReason: 'kind_mismatch' }]);
    expect(host.querySelector('.unavailable-card')?.textContent).toContain('kind doesn\'t match');
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    host.querySelector<HTMLButtonElement>('.unavailable-card button')!.click();
    const request = http.expectOne(`${items}/${codesId}`);expect(request.request.method).toBe('DELETE');request.flush(null);
    http.expectOne(search).flush(page([]));
    expect(component.items()).toEqual([]);
  });
});
