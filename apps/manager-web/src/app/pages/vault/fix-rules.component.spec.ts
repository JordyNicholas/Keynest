import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { ItemRulesEditorComponent } from './item-rules-editor.component';

const correct = '/api/v1/vault/item-rules/correct';
const shape = (maxLength: number) => ({ minLength: 16, maxLength,
  characterSets: { allowed: ['upper', 'lower', 'digit', 'special'], required: [] }, maxConsecutive: null });
const answer = { rules: 'allowed: ascii-printable; maxlength: 18;', changed: true, gaveWay: [], item: { ...shape(18), minLength: null },
  before: shape(128), after: shape(18), notKept: [] };

describe('Fix the rules in the item rules editor (ADR-0046 §2)', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }] });
    TestBed.inject(AuthService).setSession('test-session', 'synthetic@example.test');
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => {
    http.match('/api/v1/account/password-policy');
    http.verify();
    TestBed.inject(AuthService).clearSession();
  });

  type Editor = ComponentFixture<ItemRulesEditorComponent>;
  function open(inputs: Record<string, unknown> = {}): Editor {
    const fixture = TestBed.createComponent(ItemRulesEditorComponent);
    for (const [name, value] of Object.entries({ url: 'https://shop.example.test', ...inputs })) fixture.componentRef.setInput(name, value);
    fixture.detectChanges();
    fixture.componentInstance.openFix();
    fixture.detectChanges();
    return fixture;
  }
  const part = (fixture: Editor) => fixture.nativeElement.querySelector('kn-fix-rules') as HTMLElement;
  const field = (fixture: Editor, name: string) => part(fixture).querySelector(`input[name="${name}"]`) as HTMLInputElement;
  function type(fixture: Editor, name: string, value: string) {
    field(fixture, name).value = value;
    field(fixture, name).dispatchEvent(new Event('input'));
    fixture.detectChanges();
  }
  function press(fixture: Editor, label: string) {
    Array.from(part(fixture).querySelectorAll('button')).find((button) => button.textContent?.includes(label))!.click();
    fixture.detectChanges();
  }

  it('sends what the owner filled in with the rules in use, and never the password or the username', () => {
    const fixture = open({ confirmed: 'minlength: 8;', secrets: () => ['synthetic-password', 'synthetic-name'] });
    type(fixture, 'fixMax', '18');
    field(fixture, 'fixNeeds-digit').click();
    field(fixture, 'fixRefuses-space').click();
    press(fixture, 'Correct the rules');
    const request = http.expectOne(correct);
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({ itemRules: 'minlength: 8;', stated: { maxLength: 18, digit: 'REQUIRED', spaces: 'NOT_ALLOWED' } });
    request.flush(answer);
  });

  it('shows what changes, and applies it only when the owner chooses to', () => {
    const fixture = open();
    type(fixture, 'fixMax', '18');
    press(fixture, 'Correct the rules');
    const request = http.expectOne(correct);
    expect(request.request.body).toEqual({ stated: { maxLength: 18 } });
    request.flush(answer);
    fixture.detectChanges();
    expect(part(fixture).textContent).toContain('Longest length: 128 → 18');
    expect(part(fixture).textContent).toContain('Nothing applies until you choose');
    expect(fixture.componentInstance.confirmed()).toBeNull();
    press(fixture, 'Use these rules for this item');
    expect(fixture.componentInstance.confirmed()).toBe(answer.rules);
    expect(fixture.nativeElement.textContent).toContain('This item’s own rules');
    expect(field(fixture, 'fixMax').value).toBe('');
    expect(part(fixture).querySelector('.result')).toBeNull();
  });

  it('starts from the saved rules while an edit of them waits, and from nothing once they are stopped', () => {
    const fixture = open({ confirmed: 'minlength: 8;', saved: 'minlength: 8;' });
    fixture.componentInstance.edited('minlength: 9;');
    fixture.detectChanges();
    type(fixture, 'fixMax', '18');
    press(fixture, 'Correct the rules');
    expect(http.expectOne(correct).request.body.itemRules).toBe('minlength: 8;');
    fixture.componentInstance.stop();
    fixture.detectChanges();
    press(fixture, 'Correct the rules');
    const requests = http.match(correct);
    expect(requests[requests.length - 1].request.body.itemRules).toBeUndefined();
  });

  it('drops a result, or an answer on its way, when the form changes', () => {
    const fixture = open();
    type(fixture, 'fixMax', '18');
    press(fixture, 'Correct the rules');
    const late = http.expectOne(correct);
    type(fixture, 'fixMax', '20');
    expect(late.cancelled).toBe(true);
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush(answer);
    fixture.detectChanges();
    expect(part(fixture).querySelector('.result')).not.toBeNull();
    type(fixture, 'fixMax', '21');
    expect(part(fixture).querySelector('.result')).toBeNull();
  });

  it('says when the password in the form still fits, tested in the browser only', () => {
    const passwords = ['short-Enough1', 'username'];
    const fixture = open({ secrets: () => passwords });
    type(fixture, 'fixMax', '18');
    press(fixture, 'Correct the rules');
    const request = http.expectOne(correct);
    expect(JSON.stringify(request.request.body)).not.toContain('short-Enough1');
    request.flush(answer);
    fixture.detectChanges();
    expect(part(fixture).textContent).toContain('still fits these rules');
    passwords[0] = 'much-longer-than-eighteen-1';
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush(answer);
    fixture.detectChanges();
    expect(part(fixture).textContent).not.toContain('still fits these rules');
  });

  it('warns about what had to go, weaker rules and very short passwords', () => {
    const fixture = open();
    type(fixture, 'fixMax', '6');
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush({ ...answer, gaveWay: ['LENGTH'], after: { ...shape(6), minLength: 1 }, notKept: ['minLength', 'maxLength', 'characterSets'] });
    fixture.detectChanges();
    const text = part(fixture).textContent!;
    expect(text).toContain('The old length limits contradict the website’s');
    expect(text).toContain('Weaker than your account rules: Minimum length, Maximum length.');
    expect(text).toContain('shorter than 8 characters');
  });

  it('offers nothing to use when nothing changes', () => {
    const fixture = open();
    type(fixture, 'fixMax', '200');
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush({ ...answer, changed: false, after: shape(128) });
    fixture.detectChanges();
    expect(part(fixture).textContent).toContain('already cover this');
    expect(part(fixture).textContent).not.toContain('Use these rules for this item');
  });

  it('keeps the form after a refusal and says why', () => {
    const fixture = open();
    type(fixture, 'fixMin', '20');
    type(fixture, 'fixMax', '10');
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush({ code: 'VAULT_ITEM_RULES', violations: ['item_rules.contradicts'] }, { status: 400, statusText: 'Bad Request' });
    fixture.detectChanges();
    expect(part(fixture).querySelector('[role=alert]')?.textContent).toContain('contradict each other');
    expect(field(fixture, 'fixMin').value).toBe('20');
  });

  it('asks for something to correct before sending, also with Enter, which never saves the item’s form', () => {
    const fixture = open();
    const enter = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
    field(fixture, 'fixMax').dispatchEvent(enter);
    fixture.detectChanges();
    expect(enter.defaultPrevented).toBe(true);
    http.expectNone(correct);
    expect(part(fixture).querySelector('[role=alert]')?.textContent).toContain('Say what the website complained about');
  });

  it('explains instead of asking where an item’s own rules can’t apply', () => {
    const policy = { id: 'keynest.default.v1', rules: { minLength: 16, maxLength: 128, minCategories: 0, bannedSubstrings: [] } };
    const lookup = { host: 'shop.example.test', site: { domain: 'example.test', rules: '', dataset: '' }, status: 'APPLIED',
      policy, accountPolicy: policy, notKept: [], changePasswordUrl: null };
    expect(part(open({ lookup })).textContent).toContain('on the shared list of site rules');
    expect(part(open({ lookup: { ...lookup, status: 'SWITCHED_OFF' } })).textContent).toContain('turned off in Account settings');
    // The switch is off or the address has no usable host: without rules of its own, the item's lookup is NOT_LISTED.
    const nowhere = { ...lookup, host: null, site: null, status: 'NOT_LISTED' };
    expect(part(open({ url: 'https://192.168.1.1', lookup: nowhere })).textContent).toContain('need an https website address');
    const plain = open({ url: 'http://shop.example.test' });
    expect(part(plain).textContent).toContain('need an https website address');
    expect(part(plain).querySelector('input')).toBeNull();
  });

  it('opens with the focus on it', async () => {
    const fixture = open();
    fixture.componentInstance.openFix();
    fixture.detectChanges();
    await fixture.whenStable();
    expect(document.activeElement).toBe(part(fixture).querySelector('summary'));
    expect((part(fixture).querySelector('details') as HTMLDetailsElement).open).toBe(true);
  });

  it('says that rules the owner hasn’t chosen to use aren’t part of the correction', () => {
    const fixture = open({ confirmed: 'minlength: 8;', saved: 'minlength: 8;' });
    expect(part(fixture).textContent).not.toContain('text that waits in this section');
    fixture.componentInstance.edited('minlength: 9;');
    fixture.detectChanges();
    expect(part(fixture).textContent).toContain('text that waits in this section');
  });

  it('takes the focus to the result, but not from an owner who went on to another field', async () => {
    const fixture = open();
    type(fixture, 'fixMax', '18');
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush(answer);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(document.activeElement).toBe(part(fixture).querySelector('.result'));
    const elsewhere = document.createElement('input');
    document.body.appendChild(elsewhere);
    try {
      press(fixture, 'Correct the rules');
      elsewhere.focus();
      http.expectOne(correct).flush(answer);
      fixture.detectChanges();
      await fixture.whenStable();
      expect(part(fixture).querySelector('.result')).not.toBeNull();
      expect(document.activeElement).toBe(elsewhere);
    } finally {
      elsewhere.remove();
    }
  });

  it('drops an answer that comes after the session changed', () => {
    const fixture = open();
    type(fixture, 'fixMax', '18');
    press(fixture, 'Correct the rules');
    const late = http.expectOne(correct);
    TestBed.inject(AuthService).setSession('another-session', 'other@example.test');
    late.flush(answer);
    fixture.detectChanges();
    expect(part(fixture).querySelector('.result')).toBeNull();
  });

  it('fits a phone, with every field labelled and large enough to press', () => {
    const fixture = open();
    fixture.nativeElement.style.cssText = 'display: block; inline-size: 288px';
    type(fixture, 'fixMax', '18');
    press(fixture, 'Correct the rules');
    http.expectOne(correct).flush({ ...answer, rules: `allowed: lower, upper, digit, [-${'!#$%&()*+,./:;<=>?@^_`{|}~'}]; maxlength: 18;` });
    fixture.detectChanges();
    const host = part(fixture);
    expect(host.scrollWidth).toBeLessThanOrEqual(host.clientWidth + 1);
    const fields = Array.from(host.querySelectorAll('input'));
    expect(fields).toHaveLength(17);
    for (const input of fields) {
      expect(input.labels?.[0]?.textContent?.trim()).toBeTruthy();
      if (input.type === 'checkbox') expect(input.labels![0].getBoundingClientRect().height).toBeGreaterThanOrEqual(44);
    }
  });
});
