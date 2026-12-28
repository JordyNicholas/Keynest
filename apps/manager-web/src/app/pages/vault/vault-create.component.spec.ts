import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { expiryInstant } from '../../ui/expiry-date';
import { VaultCreatePageComponent } from './vault-create.component';
import { SiteRulesLookup } from './site-rules';

const defaultRules = { minLength: 16, maxLength: 128, requireLower: true, requireUpper: true,
  requireDigit: true, requireSymbol: true, minCategories: 3, excludeAmbiguous: true, forbidWhitespace: false,
  forbidUsernameSubstring: true, bannedSubstrings: [] };

function lookup(overrides: Partial<SiteRulesLookup> = {}): SiteRulesLookup {
  return { host: null, site: null, status: 'NOT_LISTED', policy: { id: 'keynest.default.v1', rules: defaultRules },
    accountPolicy: { id: 'keynest.default.v1', rules: defaultRules }, notKept: [], changePasswordUrl: null, ...overrides };
}

describe('VaultCreatePageComponent', () => {
  const endpoint = '/api/v1/vault/items';
  const siteRules = '/api/v1/vault/site-rules';

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: API_BASE_URL, useValue: '/api/v1' },
      ],
    });
    TestBed.inject(AuthService).setSession('test-session', 'demo@example.test');
  });

  afterEach(() => {
    // Site rules lookups follow the URL field; tests that do not look at them leave them unanswered.
    TestBed.inject(HttpTestingController).match(siteRules);
    // Opening an item's own rules reads whether rule suggestions are offered (ADR-0039 §2).
    TestBed.inject(HttpTestingController).match('/api/v1/account/password-policy');
    TestBed.inject(HttpTestingController).verify();
    TestBed.inject(AuthService).clearSession();
  });

  it('submits the chosen local calendar day as an exact expiry instant', () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);fixture.detectChanges();
    const component = fixture.componentInstance;component.label.set('Calendar example');
    const date = new Date(2032, 4, 20);component.expiryDate.set(date);
    const password = document.createElement('input');password.value = 'Synthetic password';
    component.save(new Event('submit'), password);
    const request = TestBed.inject(HttpTestingController).expectOne(endpoint);
    expect(request.request.body.expiresAt).toBe(expiryInstant(date));expect(request.request.body.expiresInDays).toBeUndefined();request.flush({});
  });

  it('blocks saving invalid date input before sending or clearing the password', async () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);fixture.detectChanges();await fixture.whenStable();
    fixture.componentInstance.label.set('Calendar example');
    const date = fixture.nativeElement.querySelector('kn-expiry-date-picker input') as HTMLInputElement;
    date.value = 'invalid date';date.dispatchEvent(new Event('input'));fixture.detectChanges();await fixture.whenStable();
    const password = document.createElement('input');password.value = 'Synthetic password';
    fixture.componentInstance.save(new Event('submit'), password);
    TestBed.inject(HttpTestingController).expectNone(endpoint);expect(password.value).toBe('Synthetic password');
  });

  it('clears the entered password on submit and shows policy feedback', () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const component = fixture.componentInstance;
    const input = document.createElement('input');
    const http = TestBed.inject(HttpTestingController);
    component.label.set('Example login');
    component.save(new Event('submit', { cancelable: true }), input);
    http.expectNone(endpoint);

    input.value = 'test-password';
    component.save(new Event('submit', { cancelable: true }), input);
    const request = http.expectOne(endpoint);
    expect(request.request.method).toBe('POST');
    expect(request.request.headers.get('Authorization')).toBe('Bearer test-session');
    expect(request.request.body).toEqual(expect.objectContaining({
      label: 'Example login', generate: false, password: 'test-password',
    }));
    expect(input.value).toBe('');
    request.flush({ code: 'VAULT_PASSWORD_POLICY', violations: ['password.too_short'] },
      { status: 400, statusText: 'Bad Request' });
    expect(component.details()).toEqual(['Use a longer password.']);
    expect(component.saving()).toBe(false);
  });

  it('uses the selected options to generate locally and sends only the resulting password on save', async () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const http = TestBed.inject(HttpTestingController);
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    fixture.componentInstance.label.set('Example login');
    fixture.detectChanges();
    await fixture.whenStable();

    const form: HTMLFormElement = fixture.nativeElement.querySelector('form');
    const mode = form.querySelector<HTMLSelectElement>('select[name=mode]')!;
    mode.value = 'generate';
    mode.dispatchEvent(new Event('change'));
    const rules = await vi.waitFor(() => http.expectOne(siteRules));
    expect(rules.request.body).toEqual({ url: '' });
    rules.flush(lookup());
    fixture.detectChanges();
    await fixture.whenStable();

    const length = form.querySelector<HTMLInputElement>('input[name=length]')!;
    expect(length.min).toBe('16');
    const categories = Array.from(form.querySelectorAll<HTMLInputElement>('input[type=checkbox]'));
    expect(categories.length).toBe(4);
    expect(categories.every((category) => category.checked && category.disabled)).toBe(true);
    const keyword = form.querySelector<HTMLInputElement>('#generator-keyword')!;
    keyword.value = 'mango';
    length.value = '22';
    length.dispatchEvent(new Event('input'));
    form.dispatchEvent(new Event('submit', { cancelable: true }));

    const request = http.expectOne(endpoint);
    const { password, ...fields } = request.request.body;
    expect(fields).toEqual({
      label: 'Example login', policyId: 'keynest.default.v1', username: '', url: '', expiresAt: expect.any(String), notifyBeforeDays: 14, generate: false, kind: 'login',
    });
    expect(password.length).toBe(22);
    expect(password).toMatch(/m[@a4]ngo/i);
    expect(password).toMatch(/[a-z]/);
    expect(password).toMatch(/[A-Z]/);
    expect(password).toMatch(/[2-9]/);
    expect(password).toMatch(/[^a-z0-9]/i);
    expect(password).not.toMatch(/[0OIl1]/);
    expect(navigate).not.toHaveBeenCalled();
    request.flush({});
    expect(navigate).toHaveBeenCalledWith('/vault');
  });

  it('keeps the form open and shows a dedicated error when the login is already saved', () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const component = fixture.componentInstance;
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    component.label.set('Another label');
    component.username.set('saved-login');
    component.url.set('https://example.test');
    const input = document.createElement('input');
    input.value = 'Synthetic password';

    component.save(new Event('submit'), input);
    TestBed.inject(HttpTestingController).expectOne(endpoint).flush({ code: 'VAULT_ITEM_DUPLICATE' },
      { status: 409, statusText: 'Conflict' });

    expect(component.error()).toBe('This login is already saved in your Vault.');
    expect(component.label()).toBe('Another label');
    expect(component.username()).toBe('saved-login');
    expect(component.url()).toBe('https://example.test');
    expect(component.saving()).toBe(false);
    expect(input.value).toBe('');
    expect(navigate).not.toHaveBeenCalled();
  });

  it('uses the site rules the server finds for the URL, shows them and sends their policy ID', async () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const http = TestBed.inject(HttpTestingController);
    vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    const component = fixture.componentInstance;
    component.label.set('Store');
    fixture.detectChanges();
    component.url.set('https://shop.example.test/login');
    fixture.detectChanges();
    const request = await vi.waitFor(() => http.expectOne(siteRules));
    expect(request.request.body).toEqual({ url: 'https://shop.example.test/login' });
    request.flush(lookup({
      host: 'shop.example.test', status: 'APPLIED',
      site: { domain: 'example.test', rules: 'minlength: 6; maxlength: 12;', dataset: '2026-12-15' },
      policy: { id: 'keynest.site.example.test.2026-12-15', rules: { ...defaultRules, minLength: 12, maxLength: 12 } },
      notKept: ['minLength'],
    }));
    fixture.detectChanges();
    const note: HTMLElement = fixture.nativeElement.querySelector('kn-site-rules-note');
    expect(note.textContent).toContain('example.test publishes its own password rules');
    expect(note.textContent).toContain('Minimum length: 16 → 12');
    expect(note.textContent).toContain('Maximum length: 128 → 12');
    expect(note.textContent).toContain('weaker than your account rules');

    const mode = fixture.nativeElement.querySelector('select[name=mode]') as HTMLSelectElement;
    mode.value = 'generate';
    mode.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    await fixture.whenStable();
    const length = fixture.nativeElement.querySelector('input[name=length]') as HTMLInputElement;
    expect(length.min).toBe('12');
    expect(length.max).toBe('12');
    (fixture.nativeElement.querySelector('form') as HTMLFormElement).dispatchEvent(new Event('submit', { cancelable: true }));
    const save = http.expectOne(endpoint);
    expect(save.request.body.policyId).toBe('keynest.site.example.test.2026-12-15');
    expect(save.request.body.password.length).toBe(12);
    save.flush({});
  });

  it('does not generate for sites that allow fewer than 8 characters', async () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const http = TestBed.inject(HttpTestingController);
    const component = fixture.componentInstance;
    fixture.detectChanges();
    component.url.set('https://pin.example.test');
    component.mode.set('generate');
    fixture.detectChanges();
    (await vi.waitFor(() => http.expectOne(siteRules))).flush(lookup({
      status: 'APPLIED', site: { domain: 'pin.example.test', rules: 'minlength: 4; maxlength: 4;', dataset: '2026-12-15' },
      policy: { id: 'keynest.site.pin.example.test.2026-12-15', rules: { ...defaultRules, minLength: 4, maxLength: 4 } },
    }));
    fixture.detectChanges();
    expect(component.policyRules()).toBeNull();
    expect(fixture.nativeElement.textContent).toContain('shorter than Keynest generates');
    expect((fixture.nativeElement.querySelector('button[type=submit]') as HTMLButtonElement).disabled).toBe(true);
  });

  it('offers a retry when the rules cannot be loaded', async () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const http = TestBed.inject(HttpTestingController);
    const component = fixture.componentInstance;
    component.mode.set('generate');
    fixture.detectChanges();
    (await vi.waitFor(() => http.expectOne(siteRules))).flush({}, { status: 503, statusText: 'Unavailable' });
    fixture.detectChanges();
    expect(component.lookupFailed()).toBe(true);
    expect(fixture.nativeElement.textContent).toContain('Could not load the Vault password rules.');
    component.loadPolicy();
    http.expectOne(siteRules).flush(lookup());
    fixture.detectChanges();
    expect(component.policyRules()?.minLength).toBe(16);
  });
  it('announces it is ready, fills the form from a page reading and applies the rules only after confirmation', async () => {
    const post = vi.spyOn(window, 'postMessage');
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const http = TestBed.inject(HttpTestingController);
    vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    const component = fixture.componentInstance;
    component.label.set('Shop');
    fixture.detectChanges();
    expect(post).toHaveBeenCalledWith({ type: 'keynest-companion-ready', version: 1 }, window.location.origin);
    const rules = 'minlength: 8; maxlength: 12; allowed: ascii-printable;';
    const data = { type: 'keynest-companion-reading', version: 1, origin: 'https://shop.example.test', readAt: Date.now(),
      fields: [{ form: null, rules }] };
    // A message from another origin is ignored.
    window.dispatchEvent(new MessageEvent('message', { data, origin: 'https://other.example.test', source: window }));
    fixture.detectChanges();
    expect(component.url()).toBe('');
    window.dispatchEvent(new MessageEvent('message', { data, origin: window.location.origin, source: window }));
    fixture.detectChanges();
    expect(component.url()).toBe('https://shop.example.test');
    expect((fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement).value).toBe(rules);
    expect(component.itemRules()).toBeNull();
    const first = await vi.waitFor(() => http.expectOne(siteRules));
    expect(first.request.body).toEqual({ url: 'https://shop.example.test' });
    first.flush(lookup({ host: 'shop.example.test' }));
    fixture.detectChanges();

    const use = Array.from(fixture.nativeElement.querySelectorAll('kn-item-rules-editor button') as NodeListOf<HTMLButtonElement>)
      .find((button) => button.textContent?.includes('Use these rules'))!;
    use.click();
    fixture.detectChanges();
    expect(component.itemRules()).toBe(rules);
    const pageId = 'keynest.page.0123456789abcdef0123456789abcdef';
    const second = await vi.waitFor(() => http.expectOne(siteRules));
    expect(second.request.body).toEqual({ url: 'https://shop.example.test', itemRules: rules });
    second.flush(lookup({ host: 'shop.example.test', status: 'ITEM_RULES', notKept: ['minLength'],
      policy: { id: pageId, rules: { ...defaultRules, minLength: 12, maxLength: 12 } } }));
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('kn-item-rules-editor').textContent).toContain('Keynest uses these rules for this item');
    expect(fixture.nativeElement.querySelector('kn-item-rules-editor').textContent).toContain('weaker than your account rules');

    const password = document.createElement('input');password.value = 'Kq7#Zt9!mW2$';
    component.save(new Event('submit'), password);
    const save = http.expectOne(endpoint);
    expect(save.request.body).toEqual(expect.objectContaining({ itemRules: rules, policyId: pageId, url: 'https://shop.example.test' }));
    save.flush({});
  });

  it('shows why the server cannot use the rules and does not send them', async () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const http = TestBed.inject(HttpTestingController);
    const component = fixture.componentInstance;
    fixture.detectChanges();
    component.url.set('https://shop.example.test');
    component.itemRules.set('minlength 8');
    fixture.detectChanges();
    (await vi.waitFor(() => http.expectOne(siteRules))).flush({ code: 'VAULT_ITEM_RULES', violations: ['rules.expected_colon'] },
      { status: 400, statusText: 'Bad Request' });
    fixture.detectChanges();
    expect(component.itemRules()).toBeNull();
    expect(fixture.nativeElement.querySelector('kn-item-rules-editor').textContent).toContain('could not read these rules');
    // The lookup that follows, without the refused rules, keeps the message shown.
    (await vi.waitFor(() => http.expectOne(siteRules))).flush(lookup({ host: 'shop.example.test' }));
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('kn-item-rules-editor').textContent).toContain('could not read these rules');
  });

  it('ignores a late refusal of rules the owner no longer uses', async () => {
    const fixture = TestBed.createComponent(VaultCreatePageComponent);
    const http = TestBed.inject(HttpTestingController);
    const component = fixture.componentInstance;
    fixture.detectChanges();
    component.url.set('https://shop.example.test');
    component.itemRulesChanged('minlength 8');
    fixture.detectChanges();
    const late = await vi.waitFor(() => http.expectOne(siteRules));
    component.itemRulesChanged(null);
    late.flush({ code: 'VAULT_ITEM_RULES', violations: ['rules.expected_colon'] }, { status: 400, statusText: 'Bad Request' });
    fixture.detectChanges();
    expect(component.itemRulesRefused()).toBeNull();
  });
});
