import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { ItemRulesEditorComponent } from './item-rules-editor.component';

const settings = '/api/v1/account/password-policy';
const suggest = '/api/v1/ai/rules/suggest';
const rules = { minLength: 10, maxLength: 20, minCategories: 0, requireLower: true, requireUpper: false,
  requireDigit: true, requireSymbol: false, excludeAmbiguous: false, forbidWhitespace: false,
  forbidUsernameSubstring: true, bannedSubstrings: [], bannedRegexes: [] };

describe('Item rules editor: rules suggested from a site’s text (ADR-0039 §2)', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }] });
    TestBed.inject(AuthService).setSession('test-session', 'synthetic@example.test');
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => { http.verify();TestBed.inject(AuthService).clearSession(); });

  function open(offered: boolean, secrets: string[] = []) {
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    fixture.componentRef.setInput('secrets', () => secrets);
    fixture.detectChanges();
    http.expectNone(settings);
    const details = fixture.nativeElement.querySelector('details') as HTMLDetailsElement;
    details.open = true;
    details.dispatchEvent(new Event('toggle'));
    fixture.detectChanges();
    http.expectOne(settings).flush({ id: 'keynest.default.v1', rules, aiRulesSuggest: offered });
    fixture.detectChanges();
    return fixture;
  }

  function fill(fixture: ReturnType<typeof open>, text: string, key = 'synthetic-provider-key') {
    const area = fixture.nativeElement.querySelector('textarea[name=siteText]') as HTMLTextAreaElement;
    area.value = text;
    area.dispatchEvent(new Event('input'));
    (fixture.nativeElement.querySelector('input[name=aiKey]') as HTMLInputElement).value = key;
    const button = Array.from(fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>)
      .find((candidate) => candidate.textContent?.includes('Suggest rules'))!;
    button.click();
    fixture.detectChanges();
  }

  it('hides the area when the server doesn’t offer suggestions', () => {
    const fixture = open(false);
    expect(fixture.nativeElement.querySelector('textarea[name=siteText]')).toBeNull();
    expect(fixture.nativeElement.textContent).not.toContain('Suggest from the site’s text');
  });

  it('says what leaves Keynest, sends only the text with the key, and fills the field without applying it', () => {
    const fixture = open(true);
    expect(fixture.nativeElement.textContent).toContain('Only the text above goes to OpenAI, with your key');
    expect(fixture.nativeElement.textContent).toContain('Not this item’s name, address, username or password.');
    fill(fixture, 'Use 10 to 20 lowercase letters and numbers, with at least one number.');
    const request = http.expectOne(suggest);
    expect(request.request.body).toEqual({ providerId: 'openai',
      text: 'Use 10 to 20 lowercase letters and numbers, with at least one number.' });
    expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('synthetic-provider-key');
    expect((fixture.nativeElement.querySelector('input[name=aiKey]') as HTMLInputElement).value).toBe('');
    const canonical = 'minlength: 10; maxlength: 20; required: digit; allowed: lower, digit;';
    request.flush({ found: true, rules: canonical, converted: { rules, siteRules: canonical, notCarried: [], policyFile: null,
      notes: [], fromAccount: [], notKept: ['minLength'], accountProblems: [] } });
    fixture.detectChanges();
    expect((fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement).value).toBe(canonical);
    expect(fixture.componentInstance.confirmed()).toBeNull();
    expect(fixture.nativeElement.textContent).toContain('Weaker than your account rules: Minimum length.');
    expect(fixture.nativeElement.textContent).toContain('Nothing applies until you choose');
  });

  it('refuses text that contains the form’s password or username before sending anything', () => {
    const fixture = open(true, ['Synthetic-Pass-42', 'owner-name']);
    fill(fixture, 'my password is synthetic-pass-42, rules: 8 characters');
    http.expectNone(suggest);
    expect(fixture.nativeElement.textContent).toContain('contains the password or username from this form');
    fill(fixture, 'Rules for OWNER-NAME: 8 characters');
    http.expectNone(suggest);
  });

  it('says plainly when the text gave no rules, and keeps the field as it was', () => {
    const fixture = open(true);
    fill(fixture, 'Welcome to our store!');
    http.expectOne(suggest).flush({ found: false });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('couldn’t turn this text into rules. You can type them instead.');
    expect((fixture.nativeElement.querySelector('input[name=itemRules]') as HTMLInputElement).value).toBe('');
  });
});
