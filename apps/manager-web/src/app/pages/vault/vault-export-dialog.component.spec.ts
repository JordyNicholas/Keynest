import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { VaultExportDialogComponent } from './vault-export-dialog.component';
import { watchStorageWrites } from '../../../testing/storage-writes';

const id = '00000000-0000-0000-0000-000000000001';
const preview = { destination: 'keynest', encrypted: true, version: 1, itemCount: 1, snapshot: 'a'.repeat(64), asOf: '2026-11-22T00:00:00Z' };

describe('Vault encrypted export dialog', () => {
  let closing: Subject<void>;
  beforeEach(() => {
    sessionStorage.clear();closing = new Subject<void>();
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: MAT_DIALOG_DATA, useValue: { ids: [id] } },
      { provide: MatDialogRef, useValue: { beforeClosed: () => closing, close: vi.fn() } },
    ] });
    TestBed.inject(AuthService).setSession('synthetic-session', 'sample@example.test');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  function open() {
    const fixture = TestBed.createComponent(VaultExportDialogComponent);fixture.detectChanges();
    const component = fixture.componentInstance, http = TestBed.inject(HttpTestingController);
    const review = () => { component.review();const request = http.expectOne('/api/v1/vault/exports/preview');request.flush(preview);fixture.detectChanges();return request; };
    const fill = () => {
      const host: HTMLElement = fixture.nativeElement;
      const account = host.querySelector<HTMLInputElement>('#export-account-password')!;
      const phrase = host.querySelector<HTMLInputElement>('#export-passphrase')!;
      const confirm = host.querySelector<HTMLInputElement>('#export-passphrase-confirmation')!;
      account.value = 'Synthetic current credential';phrase.value = confirm.value = 'Synthetic separate export phrase';
      return { account, phrase, confirm };
    };
    return { fixture, component, http, review, fill };
  }

  it('previews exact selected identities without sending credentials or revealing secrets', () => {
    const { fixture, component, http, review } = open();http.expectNone(() => true);
    const request = review();expect(request.request.headers.get('Authorization')).toBe('Bearer synthetic-session');
    expect(request.request.body).toEqual({ destination: 'keynest', scope: 'selected', itemIds: [id] });
    expect(fixture.nativeElement.textContent).toContain('Use Restore in your Vault');
    expect(fixture.nativeElement.querySelector('#export-account-password')).not.toBeNull();
    component.changeScope('all');expect(component.preview()).toBeNull();
    component.review();const all = http.expectOne('/api/v1/vault/exports/preview');
    expect(all.request.body).toEqual({ destination: 'keynest', scope: 'all' });all.flush(preview);
  });

  it('clears credentials immediately and downloads only encrypted bytes under a generic filename', async () => {
    vi.useFakeTimers();
    const { fixture, component, http, review, fill } = open();review();const fields = fill();
    const writes = watchStorageWrites(), storage = [writes.local, writes.session];
    const create = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:synthetic-export');
    const revoke = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined as never);
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function(this: HTMLAnchorElement) {
      expect(this.download).toBe('keynest-vault.keynest');expect(this.href).toBe('blob:synthetic-export');
    });
    component.download(new Event('submit'));
    for (const field of Object.values(fields)) expect(field.value).toBe('');
    const request = http.expectOne('/api/v1/vault/exports/download');
    expect(request.request.responseType).toBe('blob');expect(request.request.headers.get('Authorization')).toBe('Bearer synthetic-session');
    expect(request.request.body).toEqual({ destination: 'keynest', scope: 'selected', itemIds: [id], snapshot: preview.snapshot,
      accountPassword: 'Synthetic current credential', backupPassphrase: 'Synthetic separate export phrase' });
    request.flush(new Blob(['synthetic encrypted bytes'], { type: 'application/octet-stream' }));
    expect(create).toHaveBeenCalled();expect(click).toHaveBeenCalled();expect(component.preview()).toBeNull();
    expect(component.status()).toContain('download started');await vi.advanceTimersByTimeAsync(1000);expect(revoke).toHaveBeenCalledWith('blob:synthetic-export');
    storage.forEach(spy => expect(spy).not.toHaveBeenCalled());fixture.destroy();
  });

  it('keeps export passphrases out of password fields so browsers do not save them (#466)', () => {
    const { fixture, review } = open();review();const host: HTMLElement = fixture.nativeElement;
    const account = host.querySelector<HTMLInputElement>('#export-account-password')!;
    expect(account.type).toBe('password');expect(account.autocomplete).toBe('current-password');
    for (const id of ['export-passphrase', 'export-passphrase-confirmation']) {
      const field = host.querySelector<HTMLInputElement>('#' + id)!;
      expect(field.type).toBe('text');expect(getComputedStyle(field).getPropertyValue('-webkit-text-security')).toBe('disc');
      expect(field.getAttribute('autocomplete')).toBe('one-time-code');expect(field.getAttribute('spellcheck')).toBe('false');
      expect(field.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write it to their session files
      expect(field.required).toBe(true);expect(field.maxLength).toBe(1024);
      expect(field.name).toBe('');expect(field.hasAttribute('data-1p-ignore')).toBe(true);expect(field.getAttribute('data-lpignore')).toBe('true');
      expect(host.querySelector(`label[for="${id}"]`)).not.toBeNull();
    }
    for (const field of Array.from(host.querySelectorAll<HTMLInputElement | HTMLSelectElement>('input, select'))) {
      expect(field.id, field.outerHTML).not.toBe('');
    }
  });

  it('explains offline guessing and storing the passphrase apart, tied to its field (ADR-0033, T18)', () => {
    const { fixture, review } = open();review();const host: HTMLElement = fixture.nativeElement;
    const field = host.querySelector<HTMLInputElement>('#export-passphrase')!;
    const hint = host.querySelector<HTMLElement>('#' + field.getAttribute('aria-describedby'))!;
    expect(hint).not.toBeNull();
    const text = hint.textContent!.replace(/\s+/g, ' ');
    expect(text).toContain('try passphrases offline, as fast as their hardware allows');
    expect(text).toContain('five or more random words');
    expect(text).toContain('Store it apart from the file');
  });

  it('cancels native submission so unnamed secret fields are never serialised by the browser', () => {
    const { fixture, http, review, fill } = open();review();fill();
    const submit = new Event('submit', { cancelable: true });fixture.nativeElement.querySelector('form').dispatchEvent(submit);
    expect(submit.defaultPrevented).toBe(true);http.expectOne('/api/v1/vault/exports/download');
  });

  it('rejects mismatched passphrases without a download request', () => {
    const { component, http, review, fill } = open();review();const fields = fill();fields.confirm.value = 'Different synthetic phrase';
    component.download(new Event('submit'));http.expectNone('/api/v1/vault/exports/download');
    expect(component.error()).toContain('matching export passphrases');
    for (const field of Object.values(fields)) expect(field.value).toBe('');
  });

  it('invalidates a changed preview and requires explicit review before another download', () => {
    const { component, http, review, fill } = open();review();fill();component.download(new Event('submit'));
    http.expectOne('/api/v1/vault/exports/download').flush(new Blob(), { status: 409, statusText: 'Changed' });
    expect(component.preview()).toBeNull();expect(component.error()).toContain('changed');
    component.download(new Event('submit'));http.expectNone('/api/v1/vault/exports/download');
  });

  it('cancels download work on closing and clears credential inputs before the closing animation', () => {
    const { component, http, review, fill } = open();review();const fields = fill();component.download(new Event('submit'));
    const request = http.expectOne('/api/v1/vault/exports/download');closing.next();
    expect(request.cancelled).toBe(true);expect(component.preview()).toBeNull();
    for (const field of Object.values(fields)) expect(field.value).toBe('');
  });

  it('rejects non-binary responses and never creates a download URL for them', () => {
    const { component, http, review, fill } = open();review();fill();
    const create = vi.spyOn(URL, 'createObjectURL').mockImplementation(() => undefined as never);component.download(new Event('submit'));
    http.expectOne('/api/v1/vault/exports/download').flush(new Blob(['{}'], { type: 'application/json' }));
    expect(create).not.toHaveBeenCalled();expect(component.preview()).toBeNull();expect(component.error()).toContain('unavailable');
  });

  it('clears the session after an unauthenticated export response', () => {
    const { component, http } = open();component.review();
    http.expectOne('/api/v1/vault/exports/preview').flush({}, { status: 401, statusText: 'Unauthorized' });
    expect(TestBed.inject(AuthService).signedIn()).toBe(false);expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
  });

  it('cancels pending previews and closes when the account session changes', () => {
    const { fixture, component, http } = open();component.review();const request = http.expectOne('/api/v1/vault/exports/preview');
    TestBed.inject(AuthService).setSession('different-session', 'other@example.test');fixture.detectChanges();
    expect(request.cancelled).toBe(true);expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
  });
});

/** #413 slice 7: browser-cookie builds export with the CSRF header and never a bearer. */
describe('Vault encrypted export dialog in browser-cookie builds', () => {
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: MAT_DIALOG_DATA, useValue: { ids: [] } },
      { provide: MatDialogRef, useValue: { beforeClosed: () => new Subject<void>(), close: vi.fn() } },
    ] });
    TestBed.inject(AuthService).setBrowserSession('sample@example.test', 'session-csrf');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  it('previews and downloads with the CSRF header', async () => {
    vi.useFakeTimers();
    const fixture = TestBed.createComponent(VaultExportDialogComponent);fixture.detectChanges();
    const component = fixture.componentInstance, http = TestBed.inject(HttpTestingController);
    component.review();
    const review = http.expectOne('/api/v1/vault/exports/preview');
    expect(review.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(review.request.headers.has('Authorization')).toBe(false);
    review.flush(preview);fixture.detectChanges();
    const host: HTMLElement = fixture.nativeElement;
    host.querySelector<HTMLInputElement>('#export-account-password')!.value = 'Synthetic current credential';
    for (const id of ['#export-passphrase', '#export-passphrase-confirmation'])
      host.querySelector<HTMLInputElement>(id)!.value = 'Synthetic separate export phrase';
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:synthetic-export');vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined as never);
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined as never);
    component.download(new Event('submit'));
    const download = http.expectOne('/api/v1/vault/exports/download');
    expect(download.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(download.request.headers.has('Authorization')).toBe(false);
    download.flush(new Blob(['synthetic encrypted bytes'], { type: 'application/octet-stream' }));await vi.advanceTimersByTimeAsync(1000);
  });

  it('cancels the preview and closes when the browser session marker changes (cross-tab sign-in)', () => {
    const fixture = TestBed.createComponent(VaultExportDialogComponent);fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    fixture.componentInstance.review();
    const pending = http.expectOne('/api/v1/vault/exports/preview');
    TestBed.inject(AuthService).setBrowserSession('other@example.test', 'other-csrf');TestBed.tick();
    expect(pending.cancelled).toBe(true);
    expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
  });
});
