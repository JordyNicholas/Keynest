import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { routes } from '../../app.routes';
import { By } from '@angular/platform-browser';
import { VaultUpdatePageComponent } from './vault-update.component';
import { expiryInstant } from '../../ui/expiry-date';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';

describe('Vault update routes', () => {
  const endpoint = '/api/v1/vault/items/item-1';
  const policyId = 'keynest.strict.v1';
  const item = { id: 'item-1', policyId, label: 'Example login', username: 'demo', notifyBeforeDays: 14 };
  const siteRules = '/api/v1/vault/site-rules';
  const strictRules = {
    minLength: 22, maxLength: 40, requireUpper: true, requireLower: true,
    requireDigit: true, requireSymbol: false, minCategories: 3, excludeAmbiguous: true,
  };
  const notListed = {
    host: null, site: null, status: 'NOT_LISTED', policy: { id: policyId, rules: strictRules },
    accountPolicy: { id: policyId, rules: strictRules }, notKept: [], changePasswordUrl: null,
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideRouter(routes),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: API_BASE_URL, useValue: '/api/v1' },
      ],
    });
    TestBed.inject(AuthService).setSession('test-session', 'demo@example.test');
  });

  afterEach(() => {
    // Opening an item's own rules reads whether rule suggestions are offered (ADR-0039 §2).
    TestBed.inject(HttpTestingController).match('/api/v1/account/password-policy');
    TestBed.inject(HttpTestingController).verify();
    TestBed.inject(AuthService).clearSession();
  });

  async function open(path: string, stored: object = item, lookup: object = notListed) {
    const harness = await RouterTestingHarness.create(path);
    const http = TestBed.inject(HttpTestingController);
    const request = http.expectOne(endpoint);
    expect(request.request.method).toBe('GET');
    expect(request.request.headers.get('Authorization')).toBe('Bearer test-session');
    request.flush(stored);
    if (path.startsWith('/vault/rotate/')) {
      // Rotation looks up the item's site rules and change-password link as soon as the item loads.
      const rules = http.expectOne(siteRules);
      expect(rules.request.method).toBe('POST');
      expect(rules.request.body).toEqual({ url: (stored as { url?: string }).url ?? '' });
      rules.flush(lookup);
    } else {
      http.expectNone(siteRules);
    }
    harness.detectChanges();
    const content = harness.routeNativeElement!;
    const form = content.querySelector('form')!;
    const submit = () => form.dispatchEvent(new Event('submit', { cancelable: true }));
    return { harness, content, http, submit };
  }

  it('saves the selected expiry date in edit without rounding it to days', async () => {
    const { harness, http, submit } = await open('/vault/edit/item-1');
    const component = harness.fixture.debugElement.query(By.directive(VaultUpdatePageComponent)).componentInstance as VaultUpdatePageComponent;
    const date = new Date(2032, 4, 20);component.expiryDate.set(date);submit();
    const request = http.expectOne(endpoint);expect(request.request.body.expiresAt).toBe(expiryInstant(date));
    expect(request.request.body.expiresInDays).toBeUndefined();request.flush({});
  });

  it('saves a selected expiry date during password rotation', async () => {
    const { harness, content, http, submit } = await open('/vault/rotate/item-1');
    const component = harness.fixture.debugElement.query(By.directive(VaultUpdatePageComponent)).componentInstance as VaultUpdatePageComponent;
    const date = new Date(2032, 4, 21);component.expiryDate.set(date);
    content.querySelector<HTMLInputElement>('input[autocomplete=new-password]')!.value = 'Synthetic replacement';
    vi.spyOn(window, 'confirm').mockReturnValue(true);submit();
    const request = http.expectOne(endpoint);expect(request.request.body.expiresAt).toBe(expiryInstant(date));
    expect(request.request.body.password).toBe('Synthetic replacement');request.flush({});
  });

  it('edits details without including a password or asking for replacement confirmation', async () => {
    const { content, http, submit } = await open('/vault/edit/item-1');
    expect(content.querySelector('h1')?.textContent).toContain('Edit vault item');
    expect(content.querySelector('input[autocomplete=new-password]')).toBeNull();
    const label = content.querySelector<HTMLInputElement>('input[name=label]')!;
    const username = content.querySelector<HTMLInputElement>('input[name=username]')!;
    label.value = 'Updated label';
    label.dispatchEvent(new Event('input'));
    username.value = '';
    username.dispatchEvent(new Event('input'));
    const confirm = vi.spyOn(window, 'confirm').mockImplementation(() => undefined as never);
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    submit();

    expect(confirm).not.toHaveBeenCalled();
    const request = http.expectOne(endpoint);
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({
      label: 'Updated label', username: '', expiresAt: null, notifyBeforeDays: 14,
    });
    request.flush({});
    expect(navigate).toHaveBeenCalledWith('/vault');
  });

  it('aligns replacement actions at phone width and stacks them on narrower layouts', async () => {
    const { content } = await open('/vault/rotate/item-1');
    const actions = content.querySelector<HTMLElement>('.replacement-actions')!;
    const [show, copy] = actions.querySelectorAll('button');

    content.style.inlineSize = '320px';
    const showBounds = show.getBoundingClientRect();
    const copyBounds = copy.getBoundingClientRect();
    expect(showBounds.top).toBe(copyBounds.top);
    expect(showBounds.width).toBeCloseTo(copyBounds.width, 1);
    expect(showBounds.height).toBeGreaterThanOrEqual(44);
    expect(copyBounds.height).toBeGreaterThanOrEqual(44);
    expect(showBounds.right).toBeLessThan(copyBounds.left);
    expect(copyBounds.right).toBeLessThanOrEqual(actions.getBoundingClientRect().right);

    content.style.inlineSize = '240px';
    expect(show.getBoundingClientRect().bottom).toBeLessThan(copy.getBoundingClientRect().top);
  });

  it('opens rotation directly and only changes the password after confirmation', async () => {
    const { harness, content, http, submit } = await open('/vault/rotate/item-1');
    expect(content.querySelector('h1')?.textContent).toContain('Rotate password');
    expect(content.querySelector('input[name=label]')).toBeNull();
    const input = content.querySelector<HTMLInputElement>('input[autocomplete=new-password]')!;
    expect(input.type).toBe('password');
    expect(input.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write a revealed password to their session files
    const copy = Array.from(content.querySelectorAll('button'))
      .find((button) => button.textContent?.includes('Copy replacement'))!;
    expect(copy.disabled).toBe(true);
    const button = (text: string) => Array.from(content.querySelectorAll('button'))
      .find((action) => action.textContent?.trim() === text)!;
    const visibility = button('Show password');
    expect(visibility.disabled).toBe(true);
    input.value = 'manually-typed-sample';
    input.dispatchEvent(new Event('input'));
    harness.detectChanges();
    visibility.click();
    harness.detectChanges();
    expect(visibility.textContent?.trim()).toBe('Hide password');
    expect(input.type).toBe('text');
    expect(input.value).toBe('manually-typed-sample');

    const generator = content.querySelector<HTMLDetailsElement>('details.rotation-generator')!;
    const toggleGenerator = (open: boolean) => {
      generator.open = open;
      generator.dispatchEvent(new Event('toggle'));
      harness.detectChanges();
    };
    expect(generator.open).toBe(false);
    expect(content.querySelector('select[name=generationMode]')).toBeNull();
    toggleGenerator(true);
    http.expectNone(siteRules);
    harness.detectChanges();
    await harness.fixture.whenStable();
    const generationMode = content.querySelector<HTMLSelectElement>('select[name=generationMode]')!;
    expect(generationMode.value).toBe('policy');
    expect(content.querySelector('input[name=length]')).toBeNull();
    button('Generate replacement').click();
    expect(input.value.length).toBe(22);
    expect(input.value).not.toMatch(/[0OIl1]/);
    harness.detectChanges();
    expect(input.type).toBe('password');
    expect(visibility.textContent?.trim()).toBe('Show password');

    generationMode.value = 'custom';
    generationMode.dispatchEvent(new Event('change'));
    harness.detectChanges();
    await harness.fixture.whenStable();
    const length = content.querySelector<HTMLInputElement>('input[name=length]')!;
    expect(length.min).toBe('22');
    expect(length.max).toBe('40');
    expect(input.form?.id).toBe('rotation-form');
    expect(length.form).toBeNull();
    const categories = Array.from(content.querySelectorAll<HTMLInputElement>('input[type=checkbox]'));
    expect(categories.map((category) => category.disabled)).toEqual([true, true, true, false]);
    categories[3].click();
    length.value = '24';
    length.dispatchEvent(new Event('input'));
    content.querySelector<HTMLInputElement>('#generator-keyword')!.value = 'mango';

    button('Generate replacement').click();
    const replacement = input.value;
    expect(replacement.length).toBe(24);
    expect(replacement).toMatch(/^\w+$/);
    expect(replacement).toMatch(/m[a4]ngo/i);
    expect(replacement).not.toMatch(/[0OIl1]/);
    http.expectNone('/api/v1/tools/generate');
    TestBed.tick();
    expect(copy.disabled).toBe(false);
    visibility.click();
    harness.detectChanges();
    expect(input.type).toBe('text');
    expect(input.value).toBe(replacement);
    visibility.click();
    harness.detectChanges();
    expect(input.type).toBe('password');
    const writeText = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined);
    copy.click();
    expect(writeText).toHaveBeenCalledExactlyOnceWith(replacement);
    expect(input.type).toBe('password');
    http.expectNone(endpoint);

    toggleGenerator(false);
    expect(generator.querySelector('input')).toBeNull();
    toggleGenerator(true);
    await harness.fixture.whenStable();
    expect(content.querySelector<HTMLSelectElement>('select[name=generationMode]')?.value).toBe('policy');
    expect(content.querySelector('#generator-keyword')).toBeNull();
    expect(input.value).toBe(replacement);

    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
    submit();
    http.expectNone(endpoint);
    confirm.mockReturnValue(true);
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
    visibility.click();
    harness.detectChanges();
    expect(input.type).toBe('text');
    submit();
    harness.detectChanges();
    expect(input.type).toBe('password');

    const request = http.expectOne(endpoint);
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({
      password: replacement, policyId, expiresAt: null, notifyBeforeDays: 14,
    });
    expect(input.value).toBe('');
    request.flush({});
    expect(navigate).toHaveBeenCalledWith('/vault');
  });

  it('shows the site’s rules and its change-password link while rotating', async () => {
    const siteItem = { ...item, url: 'https://devstore.cn/login', policyId: 'keynest.site.devstore.cn.2026-12-15' };
    const siteRulesForItem = {
      minLength: 12, maxLength: 12, requireUpper: false, requireLower: false,
      requireDigit: false, requireSymbol: false, minCategories: 1, excludeAmbiguous: false,
    };
    const { content } = await open('/vault/rotate/item-1', siteItem, {
      host: 'devstore.cn', site: { domain: 'devstore.cn', rules: 'minlength: 6; maxlength: 12;', dataset: '2026-12-15' },
      status: 'APPLIED', policy: { id: siteItem.policyId, rules: siteRulesForItem },
      accountPolicy: { id: policyId, rules: strictRules }, notKept: ['minLength'],
      changePasswordUrl: 'https://devstore.cn/.well-known/change-password',
    });
    expect(content.textContent).toContain('devstore.cn publishes its own password rules');
    const link = content.querySelector<HTMLAnchorElement>('.change-password-link')!;
    expect(link.href).toBe('https://devstore.cn/.well-known/change-password');
    expect(link.rel).toBe('noopener noreferrer');
  });

  it('asks for the site’s own password when its rules are shorter than Keynest generates', async () => {
    const shortRules = { ...strictRules, minLength: 4, maxLength: 6 };
    const { harness, content } = await open('/vault/rotate/item-1', item, {
      ...notListed, policy: { id: policyId, rules: shortRules },
    });
    const generator = content.querySelector<HTMLDetailsElement>('details.rotation-generator')!;
    generator.open = true;
    generator.dispatchEvent(new Event('toggle'));
    harness.detectChanges();
    await harness.fixture.whenStable();
    expect(content.textContent).toContain('shorter than Keynest generates');
    expect(content.querySelector('select[name=generationMode]')).toBeNull();
  });
  it('keeps an item’s own rules, removes them only after Stop and blocks a save while new rules are unconfirmed', async () => {
    const rules = 'minlength: 8; maxlength: 12; allowed: ascii-printable;';
    const pageId = 'keynest.page.0123456789abcdef0123456789abcdef';
    const stored = { ...item, url: 'https://shop.example.test', policyId: pageId, itemRules: rules };
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    const harness = await RouterTestingHarness.create('/vault/rotate/item-1');
    const http = TestBed.inject(HttpTestingController);
    http.expectOne(endpoint).flush(stored);
    const first = http.expectOne(siteRules);
    expect(first.request.body).toEqual({ url: 'https://shop.example.test', itemRules: rules });
    first.flush({ ...notListed, status: 'ITEM_RULES', policy: { id: pageId, rules: { ...strictRules, minLength: 12, maxLength: 12 } } });
    harness.detectChanges();
    const content = harness.routeNativeElement!;
    const editorInput = content.querySelector<HTMLInputElement>('input[name=itemRules]')!;
    expect(editorInput.value).toBe(rules);
    const password = content.querySelector<HTMLInputElement>('input[autocomplete=new-password]')!;
    const form = content.querySelector<HTMLFormElement>('#rotation-form')!;
    const save = () => form.dispatchEvent(new Event('submit', { cancelable: true }));

    // Unchanged rules: the save names the item's rules by policy ID and sends no rules.
    password.value = 'Kq7#Zt9!mW2$';
    save();
    const kept = http.expectOne(endpoint);
    expect(kept.request.body.policyId).toBe(pageId);
    expect(kept.request.body.itemRules).toBeUndefined();
    // A failed save keeps the form open for the next steps.
    kept.flush({}, { status: 503, statusText: 'Unavailable' });
    harness.detectChanges();

    // Edited but not confirmed: nothing is sent, and the form says what to do.
    editorInput.value = rules + ' required: digit;';
    editorInput.dispatchEvent(new Event('input'));
    harness.detectChanges();
    http.match(siteRules).forEach((request) => request.flush({ ...notListed }));
    password.value = 'Kq7#Zt9!mW2$';
    save();
    http.expectNone(endpoint);
    harness.detectChanges();
    expect(content.textContent).toContain('Stop using these rules before saving');

    // Confirm the stored rules again, then stop them: only then does the save remove them.
    const editorButton = (text: string) => Array.from(content.querySelectorAll<HTMLButtonElement>('kn-item-rules-editor button'))
      .find((button) => button.textContent?.includes(text))!;
    editorInput.value = rules;
    editorInput.dispatchEvent(new Event('input'));
    harness.detectChanges();
    editorButton('Use these rules').click();
    harness.detectChanges();
    http.expectOne(siteRules).flush({ ...notListed, status: 'ITEM_RULES', policy: { id: pageId, rules: strictRules } });
    harness.detectChanges();
    editorButton('Stop using these rules').click();
    harness.detectChanges();
    http.expectOne(siteRules).flush({ ...notListed });
    harness.detectChanges();
    expect(content.textContent).toContain('Saving removes this item’s own rules');
    password.value = 'Kq7#Zt9!mW2$Hn4@Vb8%xP3&';
    save();
    const removed = http.expectOne(endpoint);
    expect(removed.request.body.itemRules).toBe('');
    expect(removed.request.body.policyId).toBe(policyId);
    removed.flush({}, { status: 503, statusText: 'Unavailable' });
    harness.detectChanges();

    // Nothing was saved, so the owner can take the stop back: the next save leaves the item's rules alone.
    editorButton('Keep the saved rules').click();
    harness.detectChanges();
    http.expectOne(siteRules).flush({ ...notListed, status: 'ITEM_RULES', policy: { id: pageId, rules: { ...strictRules, minLength: 12, maxLength: 12 } } });
    harness.detectChanges();
    expect(content.textContent).not.toContain('Saving removes this item’s own rules');
    password.value = 'Kq7#Zt9!mW2$';
    save();
    const again = http.expectOne(endpoint);
    expect(again.request.body.itemRules).toBeUndefined();
    expect(again.request.body.policyId).toBe(pageId);
    again.flush({}, { status: 503, statusText: 'Unavailable' });
  });
  it('opens Fix the rules from the new password, uses the corrected rules and saves them with a new password (ADR-0046 §2)', async () => {
    const corrected = 'allowed: ascii-printable; maxlength: 18;';
    const pageId = 'keynest.page.0123456789abcdef0123456789abcdef';
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    const { harness, content, http } = await open('/vault/rotate/item-1', { ...item, url: 'https://shop.example.test' },
      { ...notListed, host: 'shop.example.test' });
    const button = (text: string) => Array.from(content.querySelectorAll<HTMLButtonElement>('button')).find((candidate) => candidate.textContent?.includes(text))!;
    const password = content.querySelector<HTMLInputElement>('input[autocomplete=new-password]')!;
    password.value = 'Kq7#Zt9!mW2$';
    button('Did the website refuse it?').click();
    harness.detectChanges();
    const fix = content.querySelector('kn-fix-rules')!;
    expect(fix.querySelector('details')!.open).toBe(true);
    const longest = fix.querySelector<HTMLInputElement>('input[name=fixMax]')!;
    longest.value = '18';
    longest.dispatchEvent(new Event('input'));
    button('Correct the rules').click();
    const request = http.expectOne('/api/v1/vault/item-rules/correct');
    expect(request.request.body).toEqual({ stated: { maxLength: 18 } });
    const shape = { minLength: null, maxLength: 18, characterSets: { allowed: ['upper', 'lower', 'digit', 'special'], required: [] }, maxConsecutive: null };
    request.flush({ rules: corrected, changed: true, gaveWay: [], item: shape, before: { ...shape, maxLength: 40 }, after: shape, notKept: [] });
    harness.detectChanges();
    expect(fix.textContent).toContain('Longest length: 40 → 18');
    expect(fix.textContent).toContain('still fits these rules');
    button('Use these rules for this item').click();
    harness.detectChanges();
    const lookup = http.expectOne(siteRules);
    expect(lookup.request.body).toEqual({ url: 'https://shop.example.test', itemRules: corrected });
    lookup.flush({ ...notListed, host: 'shop.example.test', status: 'ITEM_RULES', policy: { id: pageId, rules: { ...strictRules, minLength: 18, maxLength: 18 } } });
    harness.detectChanges();
    password.value = 'Kq7#Zt9!mW2$Hn4@Vb';
    content.querySelector<HTMLFormElement>('#rotation-form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    const save = http.expectOne(endpoint);
    expect(save.request.body.itemRules).toBe(corrected);
    expect(save.request.body.policyId).toBe(pageId);
    save.flush({});
  });
});
