import type { Mock } from 'vitest';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MatDialogRef } from '@angular/material/dialog';
import { provideRouter, Router } from '@angular/router';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { BrowserOwnerOperation, BrowserSessionService } from '../../auth/browser-session.service';
import { MatSnackBar } from '@angular/material/snack-bar';
import { ChangePasswordDialogComponent } from './change-password-dialog.component';
import { watchStorageWrites } from '../../../testing/storage-writes';
import { giveRunTokens, runTokensStub } from '../../../testing/run-tokens';

describe('Change account password dialog', () => {
  let closing: Subject<void>;
  const oldToken = 'A'.repeat(43), newToken = 'B'.repeat(43);
  const replacement = () => ({ userId: '00000000-0000-0000-0000-000000000001', token: newToken,
    email: 'synthetic@example.invalid', expiresAt: new Date(Date.now() + 86400000).toISOString() });
  beforeEach(() => {
    closing = new Subject<void>();
    TestBed.configureTestingModule({ providers: [runTokensStub(), provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
      { provide: API_BASE_URL, useValue: '/api/v1' },
      { provide: MatDialogRef, useValue: { beforeClosed: () => closing, close: vi.fn(), disableClose: false } },
    ] });
    TestBed.inject(AuthService).setSession(oldToken, 'synthetic@example.invalid');
    vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });
  function open() {
    const fixture = TestBed.createComponent(ChangePasswordDialogComponent);fixture.detectChanges();
    const fields: HTMLInputElement[] = Array.from(fixture.nativeElement.querySelectorAll('input'));
    const fill = () => { fields[0].value = 'legacy';fields[1].value = fields[2].value = 'Synthetic new password!42'; };
    const submit = () => { fill();fixture.componentInstance.submit(new Event('submit')); };
    return { fixture, fields, fill, submit, component: fixture.componentInstance, http: TestBed.inject(HttpTestingController) };
  }

  it('says that it ends the run tokens too', () => {
    giveRunTokens(2);
    expect(open().fixture.nativeElement.textContent).toContain('ends your 2 run tokens');
  });

  it('keeps proof hidden with accessible labels and a Show/Hide choice, and cancels without writing', () => {
    const { fixture, fields, fill, http } = open();fill();
    const labels: HTMLLabelElement[] = Array.from(fixture.nativeElement.querySelectorAll('label'));
    expect(labels.map(label => label.htmlFor)).toEqual(fields.map(field => field.id));
    expect(fields.every(field => field.type === 'password')).toBe(true);
    fixture.nativeElement.querySelector('[aria-controls]').click();fixture.detectChanges();
    expect(fields.every(field => field.type === 'text')).toBe(true);
    expect(fields.every(field => field.form!.getAttribute('autocomplete') === 'off')).toBe(true); // or Chrome and Edge write a revealed password to their session files
    closing.next();expect(fields.every(field => !field.value)).toBe(true);
    expect(TestBed.inject(AuthService).token()).toBe(oldToken);http.expectNone('/api/v1/auth/password');
  });

  it('sends one current/new proof, clears every field and installs only a valid replacement bearer', () => {
    const { component, fields, http, submit } = open();
    const { session: storage, local, write } = watchStorageWrites();
    storage.mockImplementation((key, value) => write(sessionStorage, key, value));
    submit();component.submit(new Event('submit'));expect(fields.every(field => !field.value)).toBe(true);
    const request = http.expectOne('/api/v1/auth/password');
    expect(request.request.body).toEqual({ currentPassword: 'legacy', newPassword: 'Synthetic new password!42' });
    expect(request.request.headers.get('Authorization')).toBe('Bearer ' + oldToken);
    request.flush(replacement());
    expect(TestBed.inject(AuthService).token()).toBe(newToken);expect(TestBed.inject(AuthService).signedIn()).toBe(true);
    expect(storage).toHaveBeenCalledExactlyOnceWith('keynest.token', newToken);expect(local).not.toHaveBeenCalled();
    expect(TestBed.inject(Router).navigateByUrl).not.toHaveBeenCalled();
  });

  it('rejects mismatched confirmation or fewer than fifteen code points without a request', () => {
    const { component, fields, fill, http } = open();fill();fields[2].value = 'Different synthetic phrase';
    component.submit(new Event('submit'));expect(component.error()).toContain('matching');
    expect(fields.every(field => !field.value)).toBe(true);fill();fields[1].value = fields[2].value = '🔑'.repeat(14);
    component.submit(new Event('submit'));http.expectNone('/api/v1/auth/password');
    expect(TestBed.inject(AuthService).token()).toBe(oldToken);
  });

  for (const response of [{ status: 403, code: 'PASSWORD_VERIFICATION_FAILED' }, { status: 429, code: 'PASSWORD_CHANGE_BUSY' },
    { status: 503, code: 'PASSWORD_OPERATIONS_BUSY' }]) {
    it(`retains the old session after definite refusal ${response.status}/${response.code}`, () => {
      const { submit, http, component } = open();submit();
      http.expectOne('/api/v1/auth/password').flush({ code: response.code }, { status: response.status, statusText: 'Refused' });
      expect(component.busy()).toBe(false);expect(component.error()).not.toBe('');expect(TestBed.inject(AuthService).token()).toBe(oldToken);
      submit();http.expectOne('/api/v1/auth/password').flush(replacement());
    });
  }

  for (const response of [0, 401, 503]) {
    it(`requires fresh sign-in without retry on an uncertain or ended response (${response})`, () => {
      const { submit, http } = open();submit();const request = http.expectOne('/api/v1/auth/password');
      if (response === 0) request.error(new ProgressEvent('error'));
      else request.flush({ code: response === 401 ? 'SESSION_REQUIRED' : 'PASSWORD_CHANGE_UNAVAILABLE' }, { status: response, statusText: 'Unavailable' });
      expect(TestBed.inject(AuthService).signedIn()).toBe(false);expect(TestBed.inject(Router).navigateByUrl).toHaveBeenCalled();
      http.expectNone('/api/v1/auth/password');
    });
  }

  it('times out a single attempt and never automatically replays it', async () => {
    vi.useFakeTimers();
    const { submit, http, fixture } = open();submit();const request = http.expectOne('/api/v1/auth/password');
    await vi.advanceTimersByTimeAsync(20000);expect(request.cancelled).toBe(true);expect(TestBed.inject(AuthService).signedIn()).toBe(false);
    await vi.advanceTimersByTimeAsync(20000);http.expectNone('/api/v1/auth/password');fixture.destroy();
  });

  it('clears idle passwords on tab hiding and ends the local session if submitted work is canceled', () => {
    const { component, fields, fill, submit, http } = open();vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
    fill();component.visible.set(true);component.onVisibilityChange();expect(fields.every(field => !field.value)).toBe(true);
    expect(component.visible()).toBe(false);expect(TestBed.inject(AuthService).token()).toBe(oldToken);
    submit();const request = http.expectOne('/api/v1/auth/password');component.onVisibilityChange();
    expect(request.cancelled).toBe(true);expect(TestBed.inject(AuthService).signedIn()).toBe(false);
  });

  it('preserves a replacement account session on a stale result', () => {
    const { submit, http } = open();submit();const request = http.expectOne('/api/v1/auth/password');
    TestBed.inject(AuthService).setSession('other-session', 'other@example.invalid');request.flush(replacement());
    expect(TestBed.inject(AuthService).token()).toBe('other-session');expect(TestBed.inject(Router).navigateByUrl).not.toHaveBeenCalled();
  });

  it('treats malformed success and unavailable browser storage as uncertain', () => {
    const { submit, http } = open();submit();
    http.expectOne('/api/v1/auth/password').flush({ ...replacement(), token: oldToken });
    expect(TestBed.inject(AuthService).signedIn()).toBe(false);
  });

  it('clears a partially installed replacement if browser storage fails', () => {
    const { submit, http } = open();submit();watchStorageWrites().session.mockImplementation(() => { throw new Error('synthetic storage failure'); });
    http.expectOne('/api/v1/auth/password').flush(replacement());
    expect(TestBed.inject(AuthService).signedIn()).toBe(false);expect(TestBed.inject(Router).navigateByUrl).toHaveBeenCalled();
  });

  it('treats a close during submitted work as uncertain and clears both proofs', () => {
    const { submit, http, fields } = open();submit();const request = http.expectOne('/api/v1/auth/password');closing.next();
    expect(request.cancelled).toBe(true);expect(fields.every(field => !field.value)).toBe(true);
    expect(TestBed.inject(AuthService).signedIn()).toBe(false);
  });
});

/** #413 slice 8c: browser-cookie builds go through the browser-session service, never the /auth bearer route. */
describe('ChangePasswordDialogComponent in browser-cookie builds', () => {
  let operation: Mock;
  let answer: (result: BrowserOwnerOperation) => void;
  beforeEach(() => {
    operation = vi.fn().mockImplementation(() => new Promise<BrowserOwnerOperation>(resolve => { answer = resolve; }));
    TestBed.configureTestingModule({ providers: [runTokensStub(), provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: BrowserSessionService, useValue: { changePassword: operation } },
      { provide: MatDialogRef, useValue: { beforeClosed: () => new Subject<void>(), close: vi.fn(), disableClose: false } },
    ] });
    TestBed.inject(AuthService).setBrowserSession('sample@example.invalid', 'session-csrf');
    vi.spyOn(TestBed.inject(Router), 'navigateByUrl').mockResolvedValue(true);
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });
  function submit() {
    const fixture = TestBed.createComponent(ChangePasswordDialogComponent);fixture.detectChanges();
    const fields: HTMLInputElement[] = Array.from(fixture.nativeElement.querySelectorAll('input'));
    fields[0].value = 'Synthetic current credential';fields[1].value = fields[2].value = 'Synthetic new password!42';
    fixture.componentInstance.submit(new Event('submit'));
    return { fixture, fields, component: fixture.componentInstance };
  }

  it('calls the browser-session operation with the typed values and clears the fields', async () => {
    const { fixture, fields, component } = submit();
    expect(operation).toHaveBeenCalledExactlyOnceWith('Synthetic current credential', 'Synthetic new password!42');
    expect(fields.every(field => field.value === '')).toBe(true);
    expect(component.busy()).toBe(true);
    const snack = vi.spyOn(fixture.debugElement.injector.get(MatSnackBar), 'open').mockImplementation(() => undefined as never);
    answer({ outcome: 'done' });await new Promise(resolve => setTimeout(resolve));
    expect(component.busy()).toBe(false);
    expect(snack.mock.lastCall![0]).toContain('Password changed');
    expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
    TestBed.inject(HttpTestingController).expectNone(() => true);
  });

  it('shows a wrong password as such and keeps the dialog open', async () => {
    const { component } = submit();
    answer({ outcome: 'refused', status: 403, error: 'browser_password_incorrect' });await new Promise(resolve => setTimeout(resolve));
    expect(component.busy()).toBe(false);
    expect(component.error()).toContain('verification failed');
    expect(TestBed.inject(MatDialogRef).close).not.toHaveBeenCalled();
  });

  it('tells a refused request (CSRF) apart from a wrong password', async () => {
    const { component } = submit();
    answer({ outcome: 'refused', status: 403, error: 'browser_request_forbidden' });await new Promise(resolve => setTimeout(resolve));
    expect(component.error()).toContain('refused');
  });

  it('treats a lost answer as uncertain and leaves to sign-in without retrying', async () => {
    const { fixture } = submit();
    const snack = vi.spyOn(fixture.debugElement.injector.get(MatSnackBar), 'open').mockImplementation(() => undefined as never);
    answer({ outcome: 'uncertain' });await new Promise(resolve => setTimeout(resolve));
    expect(snack.mock.lastCall![0]).toContain('may have completed');
    expect(TestBed.inject(Router).navigateByUrl).toHaveBeenCalledWith('/', { replaceUrl: true });
    expect(operation).toHaveBeenCalledTimes(1);
  });

  it('reports password capacity as busy, not as an uncertain outcome', async () => {
    const { component } = submit();
    answer({ outcome: 'refused', status: 503, error: 'browser_password_busy' });await new Promise(resolve => setTimeout(resolve));
    expect(component.error()).toContain('busy');
    expect(TestBed.inject(Router).navigateByUrl).not.toHaveBeenCalled();
    expect(TestBed.inject(AuthService).signedIn()).toBe(true);
  });

  it('keeps waiting for the locked operation when the tab is hidden while busy', async () => {
    const { component } = submit();
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
    component.onVisibilityChange();
    expect(TestBed.inject(AuthService).signedIn()).toBe(true);
    expect(TestBed.inject(Router).navigateByUrl).not.toHaveBeenCalled();
    answer({ outcome: 'refused', status: 403, error: 'browser_password_incorrect' });await new Promise(resolve => setTimeout(resolve));
    expect(component.error()).toContain('verification failed');
  });
});
