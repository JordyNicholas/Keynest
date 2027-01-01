import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { PasswordHealthComponent } from './password-health.component';
import { VaultHealthReport } from './password-health';

/** Synthetic report: labels, IDs, codes and dates only, as the API returns. */
function sampleReport(): VaultHealthReport {
  const id = (n: number) => `00000000-0000-0000-0000-00000000000${n}`;
  return {
    asOf: '2026-12-16T08:00:00Z', policyId: 'keynest.default.v1', checkedCount: 5, attentionCount: 4,
    failsCurrentRules: [{ id: id(1), label: 'Weak mail', savedUnderPolicyId: 'keynest.account.custom', violations: ['password.too_short', 'password.require_symbol'] }],
    reused: [{ items: [{ id: id(1), label: 'Weak mail' }, { id: id(2), label: 'Weak forum' }] }],
    expired: [{ id: id(3), label: 'Old portal', at: '2026-12-01T00:00:00Z' }],
    expiresSoon: [{ id: id(4), label: 'Bank', at: '2026-12-20T00:00:00Z' }],
    notChangedInOverAYear: [{ id: id(5), label: 'Library', at: '2025-06-01T00:00:00Z' }],
    unchecked: [{ id: id(6), label: null, reason: 'VAULT_ITEM_UNAVAILABLE' }, { id: id(7), label: 'Legacy item', reason: 'VAULT_ITEM_UNREADABLE' }],
  };
}

describe('Password health card (ADR-0028)', () => {
  const endpoint = '/api/v1/vault/health';
  let fixture: ComponentFixture<PasswordHealthComponent>;
  let http: HttpTestingController;
  let auth: AuthService;
  let host: HTMLElement;
  const button = () => host.querySelector<HTMLButtonElement>('button.health-check')!;
  const check = () => { button().click();fixture.detectChanges();return http.expectOne(endpoint); };

  beforeEach(() => {
    sessionStorage.clear();sessionStorage.setItem('keynest.token', 'session-token');
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([]), { provide: API_BASE_URL, useValue: '/api/v1' }] });
    fixture = TestBed.createComponent(PasswordHealthComponent);http = TestBed.inject(HttpTestingController);auth = TestBed.inject(AuthService);
    fixture.detectChanges();host = fixture.nativeElement;
  });
  afterEach(() => { fixture.destroy();http.verify();auth.clearSession(); });

  it('lists recovery codes running low, tokens without an expiry and items whose kind disagrees (ADR-0031)', () => {
    const id = (n: number) => `00000000-0000-0000-0000-00000000001${n}`;
    const request = check();
    request.flush({ ...sampleReport(),
      failsCurrentRules: [{ id: id(0), label: 'CI token', savedUnderPolicyId: 'keynest.kind.api-token.v1', checkedAgainstPolicyId: 'keynest.kind.api-token.v1', violations: ['password.whitespace_forbidden'] }],
      unchecked: [{ id: id(1), label: null, reason: 'VAULT_ITEM_KIND_MISMATCH' }],
      fewRecoveryCodesLeft: [{ id: id(2), label: 'Mail codes', codesLeft: 1 }],
      tokensWithoutExpiry: [{ id: id(3), label: 'Deploy token' }] });
    fixture.detectChanges();
    expect(host.querySelector('[data-finding="rules"]')?.textContent).toContain('Checked against the rules for its kind of item.');
    expect(host.querySelector('[data-finding="rules"]')?.textContent).not.toContain('Saved under');
    expect(host.querySelector('[data-finding="codes"]')?.textContent).toContain('1 code left');
    expect(host.querySelector('[data-finding="codes"] a')?.getAttribute('href')).toBe(`/vault/rotate/${id(2)}`);
    expect(host.querySelector('[data-finding="tokens"] a')?.getAttribute('href')).toBe(`/vault/edit/${id(3)}`);
    expect(host.querySelector('[data-finding="unchecked"]')?.textContent).toContain('kind doesn\'t match the rules it was saved under');
  });

  it('checks only when asked, then lists each finding with a link to its guided rotation', () => {
    http.expectNone(endpoint);
    expect(button().textContent).toContain('Check my passwords');
    expect(host.querySelector('a[href="/breach"]')?.textContent).toContain('which logins it affects');
    const request = check();
    expect(request.request.method).toBe('POST');expect(request.request.body).toEqual({});
    expect(request.request.headers.get('Authorization')).toBe('Bearer session-token');
    expect(host.textContent).toContain('Checking your passwords');expect(button().disabled).toBe(true);
    request.flush(sampleReport());fixture.detectChanges();

    expect(host.querySelector('[role="status"]')?.textContent).toContain('4 items need attention');
    expect(host.textContent).toContain('Checked 5 items');
    const links = (finding: string) => Array.from(host.querySelectorAll(`[data-finding="${finding}"] a`), a => a.getAttribute('href'));
    expect(links('rules')).toEqual(['/vault/rotate/00000000-0000-0000-0000-000000000001']);
    expect(links('reused')).toEqual(['/vault/rotate/00000000-0000-0000-0000-000000000001', '/vault/rotate/00000000-0000-0000-0000-000000000002']);
    expect(links('expired')).toEqual(['/vault/rotate/00000000-0000-0000-0000-000000000003']);
    expect(links('soon')).toEqual(['/vault/rotate/00000000-0000-0000-0000-000000000004']);
    expect(links('age')).toEqual(['/vault/rotate/00000000-0000-0000-0000-000000000005']);
    expect(host.querySelector('[data-finding="rules"]')?.textContent).toContain('Use a longer password. Add a symbol.');
    expect(host.querySelector('[data-finding="rules"]')?.textContent).toContain('Saved under an earlier custom account policy.');
    expect(host.querySelector('[data-finding="rules"] a')?.textContent?.replace(/\s+/g, ' ')).toContain('Weak mail');
    expect(host.textContent).toContain('These 2 items share one password or secret.');
    expect(host.textContent).toContain('For your information only');
    // Unchecked items are named without a link; an anchor difference keeps its label withheld.
    expect(host.querySelectorAll('[data-finding="unchecked"] a').length).toBe(0);
    expect(host.querySelector('[data-finding="unchecked"]')?.textContent).toContain('Unavailable item');
    expect(host.querySelector('[data-finding="unchecked"]')?.textContent).toContain('Legacy item');
    expect(host.textContent).toContain('doesn’t check whether a password has appeared in a breach');
    expect(button().textContent).toContain('Check again');
  });

  it('says plainly when nothing needs attention and leaves out empty groups', () => {
    check().flush({ ...sampleReport(), attentionCount: 0, checkedCount: 1, failsCurrentRules: [], reused: [], expired: [], expiresSoon: [], notChangedInOverAYear: [], unchecked: [] });
    fixture.detectChanges();
    expect(host.textContent).toContain('No checked item needs attention.');expect(host.textContent).toContain('Checked 1 item ');
    expect(host.querySelectorAll('[data-finding]').length).toBe(0);
  });

  it('drops the result when the session changes or ends', () => {
    check().flush(sampleReport());fixture.detectChanges();
    expect(host.querySelectorAll('[data-finding]').length).toBeGreaterThan(0);
    auth.setSession('another-token', 'other@example.test');fixture.detectChanges();
    expect(host.querySelectorAll('[data-finding]').length).toBe(0);expect(fixture.componentInstance.report()).toBeNull();
    check().flush(sampleReport());fixture.detectChanges();
    auth.clearSession();fixture.detectChanges();
    expect(fixture.componentInstance.report()).toBeNull();
  });

  it('cancels the check when the session changes', () => {
    const request = check();
    auth.setSession('another-token', 'other@example.test');fixture.detectChanges();
    expect(request.cancelled).toBe(true);
    expect(fixture.componentInstance.report()).toBeNull();expect(fixture.componentInstance.checking()).toBe(false);
  });

  it('discards an answer that arrives after the session changed, before the page noticed', () => {
    const request = check();
    auth.setSession('another-token', 'other@example.test');
    request.flush(sampleReport());
    expect(fixture.componentInstance.report()).toBeNull();
  });

  it('names the current policy only when an item was saved under another one', () => {
    const report = sampleReport();report.failsCurrentRules[0].savedUnderPolicyId = report.policyId;
    check().flush(report);fixture.detectChanges();
    expect(host.querySelector('[data-finding="rules"]')?.textContent).not.toContain('Saved under');
  });

  it('says when a site’s own rules were used and links to its change-password page beside the row', () => {
    const report = sampleReport();
    report.failsCurrentRules[0] = {
      ...report.failsCurrentRules[0], savedUnderPolicyId: report.policyId,
      checkedAgainstPolicyId: 'keynest.site.devstore.cn.2026-12-15', changePasswordUrl: 'https://devstore.cn/.well-known/change-password',
    };
    check().flush(report);fixture.detectChanges();
    const row = host.querySelector('[data-finding="rules"] li')!;
    expect(row.textContent).toContain('Checked against the rules the site publishes.');
    expect(row.textContent).toContain('Saved under your current account rules.');
    const link = row.querySelector<HTMLAnchorElement>('.change-password-link')!;
    expect(link.href).toBe('https://devstore.cn/.well-known/change-password');
    expect(link.closest('.item-link')).toBeNull();
    expect(host.querySelectorAll('.change-password-link').length).toBe(1);
  });

  it('drops the result when the page goes away', () => {
    check().flush(sampleReport());fixture.detectChanges();
    const component = fixture.componentInstance;fixture.destroy();
    expect(component.report()).toBeNull();
  });

  it('shows local messages for a busy check, an anchor fault and an ended session, never the server text', () => {
    check().flush({ code: 'VAULT_HEALTH_BUSY', detail: 'server words' }, { status: 429, statusText: 'Too Many Requests' });fixture.detectChanges();
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('A password check is already running');
    expect(host.textContent).not.toContain('server words');
    check().flush({ code: 'VAULT_ANCHOR_UNAVAILABLE' }, { status: 503, statusText: 'Service Unavailable' });fixture.detectChanges();
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('could not confirm your vault');
    check().flush({}, { status: 429, statusText: 'Too Many Requests' });fixture.detectChanges();
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('Too many requests');
    check().flush({}, { status: 401, statusText: 'Unauthorized' });fixture.detectChanges();
    expect(auth.token()).toBe('');
  });
});
