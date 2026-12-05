import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { PasswordPolicySettingsComponent } from './password-policy-settings.component';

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
    expect(save.request.body.rules.excludeAmbiguous).toBeFalse();
    save.flush({ id: 'keynest.account.synthetic.v1', rules: save.request.body.rules });
    expect(component.mode).toBe('custom');
    component.mode = 'default';
    component.save();
    const reset = http.expectOne('/api/v1/account/password-policy');
    expect(reset.request.body.mode).toBe('default');
    reset.flush({ id: 'keynest.default.v1', rules });
    expect(component.rules!.excludeAmbiguous).toBeTrue();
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
      expect(read.request.headers.has('Authorization')).toBeFalse();
      read.flush({ id: 'owner-a.custom', rules });
      fixture.componentInstance.save();
      const save = http.expectOne(request => request.method === 'PUT');
      expect(save.request.headers.get(BROWSER_CSRF_HEADER)).toBe('csrf-a');
      expect(save.request.headers.has('Authorization')).toBeFalse();
      save.flush({ id: 'owner-a.custom', rules });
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
      expect(pending.cancelled).toBeTrue();
      expect(component.rules).toBeNull();
    });
  });
});
