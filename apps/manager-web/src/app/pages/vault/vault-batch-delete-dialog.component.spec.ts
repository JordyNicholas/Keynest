import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { VaultBatchDeleteDialogComponent } from './vault-batch-delete-dialog.component';

const ids = ['00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002'];

describe('Vault batch delete dialog', () => {
  let closing: Subject<void>;
  let ref: { beforeClosed: () => Subject<void>; close: jasmine.Spy; disableClose: boolean };
  beforeEach(() => {
    sessionStorage.clear();closing = new Subject<void>();
    ref = { beforeClosed: () => closing, close: jasmine.createSpy('close'), disableClose: false };
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: MAT_DIALOG_DATA, useValue: { ids } },
      { provide: MatDialogRef, useValue: ref },
    ] });
    TestBed.inject(AuthService).setSession('synthetic-session', 'sample@example.test');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  function open() {
    const fixture = TestBed.createComponent(VaultBatchDeleteDialogComponent);fixture.detectChanges();
    const host: HTMLElement = fixture.nativeElement;
    const fill = (count: string, password: string) => {
      const countField = host.querySelector<HTMLInputElement>('#batch-delete-count')!;
      const account = host.querySelector<HTMLInputElement>('#batch-delete-account-password')!;
      countField.value = count;account.value = password;return { countField, account };
    };
    return { fixture, component: fixture.componentInstance, http: TestBed.inject(HttpTestingController), host, fill };
  }

  it('names the count and sends the exact ids, the confirmed count and the password once', () => {
    const { fixture, component, http, host, fill } = open();
    expect(host.querySelector('h2')!.textContent).toContain('Delete 2 items?');
    expect(host.textContent).toContain('Keynest cannot undo this');
    const { account } = fill('2', 'Synthetic current credential');
    component.confirm(new Event('submit'));
    expect(account.value).toBe('');expect(ref.disableClose).toBeTrue();
    const request = http.expectOne('/api/v1/vault/items/batch-delete');
    expect(request.request.method).toBe('POST');
    expect(request.request.headers.get('Authorization')).toBe('Bearer synthetic-session');
    expect(request.request.body).toEqual({ itemIds: ids, confirmCount: 2, accountPassword: 'Synthetic current credential' });
    component.confirm(new Event('submit'));http.expectNone('/api/v1/vault/items/batch-delete');
    request.flush({ deletedCount: 2 });fixture.detectChanges();
    expect(ref.close).toHaveBeenCalledWith({ deletedCount: 2 });expect(ref.disableClose).toBeFalse();
  });

  it('refuses a wrong count or a missing password without any request', () => {
    const { component, http, fill } = open();
    const fields = fill('3', 'Synthetic current credential');component.confirm(new Event('submit'));
    expect(component.error()).toContain('Type 2');expect(fields.account.value).toBe('');
    fill('2', '');component.confirm(new Event('submit'));
    expect(component.error()).toContain('account password');
    http.expectNone('/api/v1/vault/items/batch-delete');expect(ref.close).not.toHaveBeenCalled();
  });

  it('keeps the dialog open with a plain message for each documented refusal, and closes as stale on 404', () => {
    const { fixture, component, http, fill } = open();
    const refusals = [[403, 'DELETE_REAUTH_FAILED', 'verification failed'], [413, 'DELETE_REQUEST_TOO_LARGE', 'at most 500'],
      [413, 'DELETE_LIMIT_EXCEEDED', 'at most 500'], [429, undefined, 'busy'], [503, 'DELETE_FAILED', 'busy'],
      [400, 'DELETE_INVALID_REQUEST', 'could not be checked']] as const;
    for (const [status, code, text] of refusals) {
      fill('2', 'Synthetic current credential');component.confirm(new Event('submit'));
      http.expectOne('/api/v1/vault/items/batch-delete').flush(code ? { code } : null, { status, statusText: 'Refused' });
      fixture.detectChanges();
      expect(component.error()).withContext(String(code)).toContain(text);
      expect(component.error()).toContain('Nothing was deleted');
      expect(component.busy()).toBeFalse();expect(ref.disableClose).toBeFalse();
    }
    expect(ref.close).not.toHaveBeenCalled();
    fill('2', 'Synthetic current credential');component.confirm(new Event('submit'));
    http.expectOne('/api/v1/vault/items/batch-delete').flush({ code: 'DELETE_SELECTION_UNAVAILABLE' }, { status: 404, statusText: 'Not Found' });
    expect(ref.close).toHaveBeenCalledWith({ stale: true });
  });

  it('never claims nothing was deleted when the outcome is unknown', () => {
    const { component, http, fill } = open();
    const send = () => { fill('2', 'Synthetic current credential');component.confirm(new Event('submit'));return http.expectOne('/api/v1/vault/items/batch-delete'); };
    send().error(new ProgressEvent('error'), { status: 0, statusText: '' });
    send().flush('Bad gateway', { status: 502, statusText: 'Bad Gateway' });
    send().flush({ code: 'SOMETHING_ELSE' }, { status: 400, statusText: 'Bad Request' });
    send().flush({ code: 'DELETE_REAUTH_FAILED' }, { status: 503, statusText: 'Unavailable' });
    send().flush({ code: 'DELETE_SELECTION_UNAVAILABLE' }, { status: 400, statusText: 'Bad Request' });
    send().flush({ deletedCount: 1 });
    send().flush(null);
    expect(ref.close.calls.allArgs()).toEqual(Array(7).fill([{ uncertain: true }]));
    expect(component.error()).toBe('');
  });

  it('signs out and closes on 401, and closes when the session changes', () => {
    const { fixture, component, http, fill } = open();const auth = TestBed.inject(AuthService);
    fill('2', 'Synthetic current credential');component.confirm(new Event('submit'));
    http.expectOne('/api/v1/vault/items/batch-delete').flush({ code: 'DELETE_SESSION_REQUIRED' }, { status: 401, statusText: 'Unauthorized' });
    expect(auth.token()).toBe('');expect(ref.close).toHaveBeenCalledWith();
    ref.close.calls.reset();auth.setSession('another-synthetic-session', 'sample@example.test');fixture.detectChanges();
    expect(ref.close).toHaveBeenCalled();
  });
});
