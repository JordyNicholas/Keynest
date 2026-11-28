import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed, fakeAsync, tick } from '@angular/core/testing';
import { MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { RequestVerificationDialogComponent } from './request-verification-dialog.component';

describe('Owner email verification request', () => {
  let closing: Subject<void>;
  beforeEach(() => {
    sessionStorage.clear();closing = new Subject<void>();
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' },
      { provide: MatDialogRef, useValue: { beforeClosed: () => closing, close: jasmine.createSpy('close') } },
    ] });
    TestBed.inject(AuthService).setSession('synthetic-initiating-session', 'owner@example.invalid');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });
  function open() {
    const fixture = TestBed.createComponent(RequestVerificationDialogComponent);fixture.detectChanges();
    const input: HTMLInputElement = fixture.nativeElement.querySelector('input');
    return { fixture, input, component: fixture.componentInstance, http: TestBed.inject(HttpTestingController),
      submit: () => { input.value = 'Synthetic current credential';fixture.componentInstance.submit(new Event('submit')); } };
  }
  it('requires explicit fresh proof, sends no identity fields, clears the form and retains the session', () => {
    const { fixture, input, component, http, submit } = open();http.expectNone(() => true);
    expect(fixture.nativeElement.querySelector('label').htmlFor).toBe(input.id);
    submit();component.submit(new Event('submit'));expect(input.value).toBe('');
    const request = http.expectOne('/api/v1/account/email-verification/request');
    expect(Object.keys(request.request.body)).toEqual(['currentPassword']);
    expect(request.request.headers.get('Authorization')).toBe('Bearer synthetic-initiating-session');
    request.flush({}, { status: 202, statusText: 'Accepted' });
    expect(component.notice()).toContain('same tab/session');expect(TestBed.inject(AuthService).signedIn()).toBeTrue();
    component.submit(new Event('submit'));http.expectNone(() => true);
  });
  for (const status of [403, 422, 429, 503]) {
    it(`retains existing access after a ${status} refusal and never automatically retries`, () => {
      const { component, http, submit } = open();submit();
      http.expectOne('/api/v1/account/email-verification/request').flush({}, { status, statusText: 'Refused' });
      expect(component.error()).not.toBe('');expect(component.busy()).toBeFalse();
      expect(TestBed.inject(AuthService).signedIn()).toBeTrue();http.expectNone(() => true);
    });
  }
  it('cancels pending transport and clears idle credentials when closed or the session changes', () => {
    const { fixture, input, component, http, submit } = open();
    input.value = 'Idle credential';component.visible.set(true);component.conceal();
    expect(input.value).toBe('');expect(component.visible()).toBeFalse();
    submit();const request = http.expectOne('/api/v1/account/email-verification/request');
    TestBed.inject(AuthService).setSession('replacement-session', 'other@example.invalid');fixture.detectChanges();
    expect(request.cancelled).toBeTrue();expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
    closing.next();fixture.destroy();
  });
  it('reports uncertainty after a bounded timeout and never retries', fakeAsync(() => {
    const { fixture, component, http, submit } = open();submit();
    const request = http.expectOne('/api/v1/account/email-verification/request');tick(20001);
    expect(request.cancelled).toBeTrue();expect(component.error()).toContain('may have been accepted');
    tick(20000);http.expectNone(() => true);fixture.destroy();
  }));
});
