import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { CharacterSets } from '../tools/character-rules';
import { PasswordPolicySettingsComponent, ruleChanges } from './password-policy-settings.component';
import { MatDialog, MatDialogRef } from '@angular/material/dialog';
import { of } from 'rxjs';
import { UnlockRevealsDialogComponent } from '../vault/unlock-reveals-dialog.component';

describe('Account password policy settings', () => {
  it('loads and saves authenticated rules and can restore the default selection', () => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }] });
    const auth = TestBed.inject(AuthService);
    auth.setSession('test-session', 'synthetic@example.test');
    const fixture = TestBed.createComponent(PasswordPolicySettingsComponent);
    const component = fixture.componentInstance;
    const http = TestBed.inject(HttpTestingController);
    const rules = { minLength: 16, maxLength: 128, minCategories: 3, requireLower: true,
      requireUpper: true, requireDigit: true, requireSymbol: true, excludeAmbiguous: true,
      forbidWhitespace: true, forbidUsernameSubstring: true, bannedSubstrings: ['password'],
      bannedRegexes: ['(.)\\1{3,}'] };
    const read = http.expectOne('/api/v1/account/password-policy');
    expect(read.request.headers.get('Authorization')).toBe('Bearer test-session');
    read.flush({ id: 'keynest.default.v1', rules });
    component.mode = 'custom';
    component.rules!.minLength = 8;
    component.rules!.excludeAmbiguous = false;
    component.blocked = 'word, another';
    component.save();
    const save = http.expectOne('/api/v1/account/password-policy');
    expect(save.request.method).toBe('PUT');
    expect(save.request.body.mode).toBe('custom');
    expect(save.request.body.rules.bannedSubstrings).toEqual(['word', 'another']);
    expect(save.request.body.rules.minLength).toBe(8);
    expect(save.request.body.rules.excludeAmbiguous).toBe(false);
    save.flush({ id: 'keynest.account.synthetic.v1', rules: save.request.body.rules });
    expect(component.mode).toBe('custom');
    component.mode = 'default';
    component.save();
    const reset = http.expectOne('/api/v1/account/password-policy');
    expect(reset.request.body.mode).toBe('default');
    reset.flush({ id: 'keynest.default.v1', rules });
    expect(component.rules!.excludeAmbiguous).toBe(true);
    http.verify();
    fixture.destroy();
    auth.clearSession();
  });

  /** #437 review: one cookie is shared by all tabs, so another tab switching accounts must not leak or overwrite rules. */
  describe('in browser-cookie builds', () => {
    const rules = { minLength: 16, maxLength: 128, minCategories: 3, requireLower: true, requireUpper: true,
      requireDigit: true, requireSymbol: true, excludeAmbiguous: true, forbidWhitespace: true,
      forbidUsernameSubstring: true, bannedSubstrings: ['owner-a-secret-word'], bannedRegexes: [] };
    beforeEach(() => {
      TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
        { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }] });
      TestBed.inject(AuthService).setBrowserSession('owner-a@example.test', 'csrf-a');
    });
    afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

    it('loads and saves with the CSRF header and no bearer', () => {
      const fixture = TestBed.createComponent(PasswordPolicySettingsComponent);
      const http = TestBed.inject(HttpTestingController);
      const read = http.expectOne('/api/v1/account/password-policy');
      expect(read.request.headers.get(BROWSER_CSRF_HEADER)).toBe('csrf-a');
      expect(read.request.headers.has('Authorization')).toBe(false);
      read.flush({ id: 'owner-a.custom', rules });
      fixture.componentInstance.save();
      const save = http.expectOne(request => request.method === 'PUT');
      expect(save.request.headers.get(BROWSER_CSRF_HEADER)).toBe('csrf-a');
      expect(save.request.headers.has('Authorization')).toBe(false);
      save.flush({ id: 'owner-a.custom', rules });
    });

    it('asks for the password when impact checks used up the reveal budget, then checks again (ADR-0039 §1)', () => {
      const fixture = TestBed.createComponent(PasswordPolicySettingsComponent);
      const component = fixture.componentInstance, http = TestBed.inject(HttpTestingController);
      http.expectOne('/api/v1/account/password-policy').flush({ id: 'owner-a.custom', rules });
      const opened = vi.spyOn(TestBed.inject(MatDialog), 'open')
        .mockReturnValue({ afterClosed: () => of(true) } as unknown as MatDialogRef<unknown>);
      component.checkImpact();
      http.expectOne('/api/v1/account/password-policy/preview').flush({ error: 'reveal_unlock_required' },
        { status: 403, statusText: 'Forbidden' });
      expect(opened).toHaveBeenCalledWith(UnlockRevealsDialogComponent, expect.objectContaining({ data: { reason: 'impact' } }));
      const again = http.expectOne('/api/v1/account/password-policy/preview');
      expect(again.request.headers.get(BROWSER_CSRF_HEADER)).toBe('csrf-a');
      again.flush({ checkedCount: 2, failingNowCount: 0, wouldFailCount: 0, byReason: {}, notAffectedCount: 2, uncheckedCount: 0 });
      expect(component.impact()).toBe('All of your 2 checked items would meet these rules.');
      expect(component.error()).toBe('');
    });

    it('drops a late response and clears loaded rules when another tab switches accounts', () => {
      const fixture = TestBed.createComponent(PasswordPolicySettingsComponent);
      const component = fixture.componentInstance, http = TestBed.inject(HttpTestingController), auth = TestBed.inject(AuthService);
      http.expectOne('/api/v1/account/password-policy').flush({ id: 'owner-a.custom', rules });
      expect(component.blocked).toContain('owner-a-secret-word');
      auth.setBrowserSession('owner-b@example.test', 'csrf-b');TestBed.tick();
      expect(component.rules).toBeNull();expect(component.blocked).toBe('');
      expect(component.error()).toContain('session changed');
      component.save();
      http.expectNone(request => request.method === 'PUT');
    });

    it('cancels an in-flight load under the old session', () => {
      const fixture = TestBed.createComponent(PasswordPolicySettingsComponent);
      const component = fixture.componentInstance, http = TestBed.inject(HttpTestingController);
      const pending = http.expectOne('/api/v1/account/password-policy');
      TestBed.inject(AuthService).setBrowserSession('owner-b@example.test', 'csrf-b');TestBed.tick();
      expect(pending.cancelled).toBe(true);
      expect(component.rules).toBeNull();
    });
  });

  describe('presets, character sets and policy files (ADR-0030)', () => {
    const rules = { minLength: 16, maxLength: 128, minCategories: 3, requireLower: true, requireUpper: true,
      requireDigit: true, requireSymbol: true, excludeAmbiguous: true, forbidWhitespace: true,
      forbidUsernameSubstring: true, bannedSubstrings: ['keynest'], bannedRegexes: [] };
    const sets: CharacterSets = { allowed: ['lower', 'digit', { custom: '-_' }], required: [['digit']] };
    const converted = (overrides: object = {}) => ({ rules: { ...rules, minLength: 20, characterSets: sets, maxConsecutive: 3 },
      siteRules: 'minlength: 20; maxlength: 128; allowed: lower, digit, [-_]; required: digit; max-consecutive: 3;',
      notCarried: ['bannedSubstrings'], policyFile: '{"id":"keynest.account.x"}', notes: [], fromAccount: [],
      notKept: [], accountProblems: [], ...overrides });
    let http: HttpTestingController;
    beforeEach(() => {
      TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
        { provide: API_BASE_URL, useValue: '/api/v1' }] });
      TestBed.inject(AuthService).setSession('test-session', 'synthetic@example.test');
      http = TestBed.inject(HttpTestingController);
    });
    afterEach(() => { http.verify();TestBed.inject(AuthService).clearSession(); });

    function open(policy: object = { id: 'keynest.default.v1', mode: 'default', rules }) {
      const fixture = TestBed.createComponent(PasswordPolicySettingsComponent);
      http.expectOne('/api/v1/account/password-policy').flush(policy);
      return fixture.componentInstance;
    }

    it('checks the impact of the rules in the form without saving them (ADR-0039 §1)', () => {
      const component = open();
      component.mode = 'length-blocklist';
      component.blocked = 'keynest';
      component.checkImpact();
      expect(component.impact()).toBe('Still counting…');
      const preview = http.expectOne('/api/v1/account/password-policy/preview');
      expect(preview.request.method).toBe('POST');
      expect(preview.request.body).toEqual({ mode: 'length-blocklist', bannedSubstrings: ['keynest'] });
      http.expectNone(request => request.method === 'PUT');
      preview.flush({ checkedCount: 120, failingNowCount: 11, wouldFailCount: 14,
        byReason: { 'password.too_short': 9, 'password.require_digit': 6 }, notAffectedCount: 31, uncheckedCount: 0 });
      expect(component.impact()).toBe(
        '14 of your 120 checked items wouldn’t meet these rules, 3 more than today (9 too short, 6 missing a number).');
      expect(component.checking()).toBe(false);
      component.checkImpact();
      http.expectOne('/api/v1/account/password-policy/preview').flush({ code: 'VAULT_HEALTH_BUSY' },
        { status: 429, statusText: 'Too Many Requests' });
      expect(component.impact()).toBe('');
      expect(component.error()).toContain('already checking');
    });

    it('saves the length and blocklist preset with only the blocked strings', () => {
      const component = open();
      component.mode = 'length-blocklist';
      component.blocked = 'acme, keynest';
      component.save();
      const save = http.expectOne(request => request.method === 'PUT');
      expect(save.request.body).toEqual({ mode: 'length-blocklist', bannedSubstrings: ['acme', 'keynest'] });
      save.flush({ id: 'keynest.length-blocklist.v1.x', mode: 'length-blocklist',
        rules: { ...rules, minLength: 15, minCategories: 0, maxConsecutive: 4 } });
      expect(component.mode).toBe('length-blocklist');
    });

    it('reads stored character sets into the form and saves them back', () => {
      const component = open({ id: 'keynest.account.x', mode: 'custom', rules: { ...rules, characterSets: sets, maxConsecutive: 3 } });
      expect(component.limitCharacters).toBe(true);
      expect(component.allowedClasses).toEqual({ lower: true, upper: false, digit: true, special: false });
      expect(component.customCharacters).toBe('-_');
      expect(component.requiredGroups).toEqual([['digit']]);
      component.allowedClasses.upper = true;
      component.save();
      const save = http.expectOne(request => request.method === 'PUT');
      expect(save.request.body.rules.characterSets).toEqual({ allowed: ['lower', 'upper', 'digit', { custom: '-_' }],
        required: [['digit']] });
      expect(save.request.body.rules.maxConsecutive).toBe(3);
      save.flush({ id: 'keynest.account.x', mode: 'custom', rules: save.request.body.rules });
    });

    it('sends no character sets when any character is allowed, and refuses an empty allowed list', () => {
      const component = open({ id: 'keynest.account.x', mode: 'custom', rules });
      component.save();
      const save = http.expectOne(request => request.method === 'PUT');
      expect(save.request.body.rules.characterSets).toBeNull();
      expect(save.request.body.rules.maxConsecutive).toBeNull();
      save.flush({ id: 'keynest.account.x', mode: 'custom', rules });
      component.limitCharacters = true;
      component.allowedClasses = { lower: false, upper: false, digit: false, special: false };
      component.save();
      http.expectNone(request => request.method === 'PUT');
      expect(component.error()).toContain('allowed character');
    });

    it('loads a policy file, shows the changes and puts the rules in the form without saving', async () => {
      const component = open();
      const input = document.createElement('input');
      const file = new File(['{"id":"site"}'], 'policy.json', { type: 'application/json' });
      Object.defineProperty(input, 'files', { value: [file] });
      component.loadFile({ target: input } as unknown as Event);
      // Reading the file is asynchronous and can take more than one task in a real browser.
      const convert = await vi.waitFor(() => http.expectOne('/api/v1/account/password-policy/convert'));
      expect(convert.request.method).toBe('POST');
      expect(convert.request.body).toEqual({ policyFile: '{"id":"site"}' });
      convert.flush(converted());
      expect(component.loadedChanges()).toContain('Minimum length: 16 → 20');
      expect(component.loadedChanges().some((line) => line.startsWith('Character sets: none →'))).toBe(true);
      component.useLoaded();
      expect(component.mode).toBe('custom');
      expect(component.rules!.minLength).toBe(20);
      expect(component.limitCharacters).toBe(true);
      http.expectNone(request => request.method === 'PUT');
    });

    it('keeps a file the account cannot hold out of the form', () => {
      const component = open();
      component.loaded.set(converted({ accountProblems: ['minLength'] }));
      component.useLoaded();
      expect(component.rules!.minLength).toBe(16);
      expect(component.problemsText()).toBe('Minimum length');
    });

    it('refuses files over 16 KB before sending them', () => {
      const component = open();
      const input = document.createElement('input');
      Object.defineProperty(input, 'files', { value: [new File(['x'.repeat(16_385)], 'big.json')] });
      component.loadFile({ target: input } as unknown as Event);
      expect(component.error()).toContain('16 KB');
      http.expectNone('/api/v1/account/password-policy/convert');
    });

    it('copies the saved rules as site rules and names what they cannot say', async () => {
      const component = open();
      // Spy on the real clipboard and restore it, so later spec files see a clean writeText.
      const writeText = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined);
      try {
        component.copySiteRules();
        const convert = http.expectOne('/api/v1/account/password-policy/convert');
        expect(convert.request.body).toEqual({});
        convert.flush(converted());
        expect(writeText).toHaveBeenCalledExactlyOnceWith(converted().siteRules);
        expect(component.notCarriedText()).toBe('Blocked strings');
        await Promise.resolve();
        expect(component.status()).toBe('Site rules copied.');
      } finally {
        writeText.mockRestore();
      }
    });

    it('turns websites’ own rules off and on without touching unsaved rule edits', () => {
      const component = open({ id: 'keynest.default.v1', mode: 'default', rules, siteRules: true });
      expect(component.siteRulesOn()).toBe(true);
      component.mode = 'length-blocklist';
      component.switchSiteRules(false);
      const off = http.expectOne(request => request.method === 'PUT');
      expect(off.request.body).toEqual({ siteRules: false });
      off.flush({ id: 'keynest.default.v1', mode: 'default', rules, siteRules: false });
      expect(component.siteRulesOn()).toBe(false);
      expect(component.mode).toBe('length-blocklist');
      expect(component.switchStatus()).toContain('off');
      component.switchSiteRules(true);
      http.expectOne(request => request.method === 'PUT').flush({}, { status: 500, statusText: 'Server Error' });
      expect(component.siteRulesOn()).toBe(false);
      expect(component.error()).toContain('Could not change this setting');
    });

    it('shows the switch off when the account turned site rules off', () => {
      expect(open({ id: 'keynest.default.v1', mode: 'default', rules, siteRules: false }).siteRulesOn()).toBe(false);
    });

    it('explains when the rules have no policy file form', () => {
      const component = open();
      component.download();
      http.expectOne('/api/v1/account/password-policy/convert').flush(converted({ policyFile: null }));
      expect(component.error()).toContain('3650 days');
    });
  });

  it('lists rule changes in words', () => {
    const base = { minLength: 16, maxLength: 128, minCategories: 3, requireLower: true, requireUpper: true,
      requireDigit: true, requireSymbol: true, excludeAmbiguous: true, forbidWhitespace: true,
      forbidUsernameSubstring: true, bannedSubstrings: [] as string[], bannedRegexes: [] as string[] };
    expect(ruleChanges(base, { ...base })).toEqual([]);
    expect(ruleChanges(base, { ...base, requireSymbol: false, maxConsecutive: 2, bannedSubstrings: ['a', 'b'] }))
      .toEqual(['Require symbols: yes → no', 'Blocked strings: none → a, b', 'Longest run of one character: none → 2']);
  });
});
