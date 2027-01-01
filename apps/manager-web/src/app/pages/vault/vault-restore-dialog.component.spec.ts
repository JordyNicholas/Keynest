import type { Mock } from 'vitest';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { MatDialogRef } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { VaultRestoreDialogComponent } from './vault-restore-dialog.component';
import { watchStorageWrites } from '../../../testing/storage-writes';

const previewUrl = '/api/v1/vault/restores/preview', applyUrl = '/api/v1/vault/restores/apply';
const phrase = 'Synthetic separate backup passphrase', account = 'Synthetic current account credential';
function frame(length = 128): Uint8Array {
  const bytes = new Uint8Array(length);bytes.set([75, 69, 89, 78, 69, 83, 84, 66, 1, 1]);new DataView(bytes.buffer).setUint32(26, length - 30);return bytes;
}
function entry(index: number) { return { sourceIndex: index, label: 'Synthetic entry ' + index, url: 'https://example.invalid', username: 'synthetic', matchKind: 'new', repeatedOf: null, matches: [] as ReturnType<typeof match>[] }; }
function match(index: number, fields: string[] = []) { return { targetId: '00000000-0000-0000-0000-' + String(index + 1).padStart(12, '0'), label: 'Synthetic entry ' + index, createdAt: '2026-11-20T00:00:00Z', updatedAt: '2026-11-20T00:00:00Z', changedFields: fields }; }
function ticket() { return { planId: 'a'.repeat(43), expiresAt: new Date(Date.now() + 300_000).toISOString(), itemCount: 2, newItemCount: 2, updatedItemCount: 0, skippedCount: 0, entries: [entry(0), entry(1)], receivingPolicyUnchanged: true }; }

describe('Vault encrypted restore dialog', () => {
  let fixture: ComponentFixture<VaultRestoreDialogComponent>, component: VaultRestoreDialogComponent, http: HttpTestingController;
  let closing: Subject<void>, readers: FileReader[];
  let nativeRead: FileReader['readAsArrayBuffer'];
  beforeEach(() => {
    sessionStorage.clear();closing = new Subject<void>();readers = [];
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' },
      { provide: MatDialogRef, useValue: { beforeClosed: () => closing, close: vi.fn() } },
    ] });
    TestBed.inject(AuthService).setSession('synthetic-session', 'sample@example.test');
    nativeRead = FileReader.prototype.readAsArrayBuffer;
    vi.spyOn(FileReader.prototype, 'readAsArrayBuffer').mockImplementation(function(this: FileReader) {
      Object.defineProperty(this, 'readyState', { configurable: true, value: FileReader.LOADING });readers.push(this);
    });
    vi.spyOn(FileReader.prototype, 'abort').mockImplementation(() => undefined as never);
    fixture = TestBed.createComponent(VaultRestoreDialogComponent);component = fixture.componentInstance;http = TestBed.inject(HttpTestingController);fixture.detectChanges();
  });
  afterEach(() => { fixture.destroy();http.verify();TestBed.inject(AuthService).clearSession(); });
  function field(id: string): HTMLInputElement { return fixture.nativeElement.querySelector('#restore-' + id); }
  function choose(file = new File([frame() as BlobPart], 'synthetic.keynest')) {
    const transfer = new DataTransfer();transfer.items.add(file);field('file').files = transfer.files;
    field('file').dispatchEvent(new Event('change'));fixture.detectChanges();field('passphrase').value = phrase;
  }
  function finishRead(bytes = frame()) {
    const reader = readers.at(-1)!;Object.defineProperty(reader, 'readyState', { configurable: true, value: FileReader.DONE });
    Object.defineProperty(reader, 'result', { configurable: true, value: bytes.buffer });reader.onload?.(new ProgressEvent('load') as ProgressEvent<FileReader>);return bytes;
  }
  function review() {
    choose();component.review(new Event('submit'));finishRead();const request = http.expectOne(previewUrl);request.flush(ticket());fixture.detectChanges();return request;
  }
  function apply() {
    field('account-password').value = account;component.apply(new Event('submit'));finishRead();return http.expectOne(applyUrl);
  }

  it('checks framing before upload, previews without account credentials and clears the owned read buffer', () => {
    const bytes = frame(24_576 + 128), encoded = btoa(String.fromCharCode(...bytes));
    choose(new File([bytes as BlobPart], 'synthetic.keynest'));component.review(new Event('submit'));http.expectNone(() => true);
    finishRead(bytes);expect(bytes.every(byte => byte === 0)).toBe(true);
    const request = http.expectOne(previewUrl);expect(request.request.headers.get('Authorization')).toBe('Bearer synthetic-session');
    expect(request.request.body).toEqual({ file: encoded, backupPassphrase: phrase });request.flush(ticket());fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('2 to add; 0 to update; 0 to ignore');expect(fixture.nativeElement.textContent).toContain('No items have been written');
    expect(field('passphrase').value).toBe(phrase);http.expectNone(applyUrl);
  });

  it('reads a real browser File after clearing the picker and uploads its exact canonical bytes', async () => {
    let finished!: Promise<void>, reader!: FileReader;
    (FileReader.prototype.readAsArrayBuffer as Mock).mockImplementation(function(this: FileReader, file: Blob) {
      reader = this;finished = new Promise(resolve => this.addEventListener('loadend', () => resolve(), { once: true }));nativeRead.call(this, file);
    });
    const bytes = frame(24_576 + 128);choose(new File([bytes as BlobPart], 'synthetic.keynest'));expect(field('file').value).toBe('');
    component.review(new Event('submit'));await finished;
    const request = http.expectOne(previewUrl);expect(request.request.body.file).toBe(btoa(String.fromCharCode(...bytes)));
    expect(new Uint8Array(reader.result as ArrayBuffer).every(byte => byte === 0)).toBe(true);request.flush(ticket());
  });

  it('applies once with fresh credentials and the exact reviewed file, clears inputs immediately and never persists payloads', () => {
    review();const writes = watchStorageWrites(), storage = [writes.local, writes.session];
    field('account-password').value = account;component.apply(new Event('submit'));
    expect(field('account-password').value).toBe('');expect(field('passphrase').value).toBe('');
    component.apply(new Event('submit'));expect(readers.length).toBe(2);finishRead();
    const request = http.expectOne(applyUrl);
    expect(request.request.headers.get('Authorization')).toBe('Bearer synthetic-session');
    expect(request.request.body).toEqual({ file: btoa(String.fromCharCode(...frame())), backupPassphrase: phrase, accountPassword: account, planId: 'a'.repeat(43) });
    request.flush({ restoredCount: 2, updatedCount: 0, skippedCount: 0, receivingPolicyUnchanged: true });
    expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalledWith({ restoredCount: 2, updatedCount: 0, skippedCount: 0, receivingPolicyUnchanged: true });
    expect(component.preview()).toBeNull();expect(component.filename()).toBe('');expect(field('file').value).toBe('');
    component.apply(new Event('submit'));http.expectNone(applyUrl);storage.forEach(spy => expect(spy).not.toHaveBeenCalled());
  });

  it('rejects wrong framing and oversized files locally without uploading them', () => {
    choose();component.review(new Event('submit'));const bytes = frame();bytes[0] = 0;finishRead(bytes);
    expect(component.error()).toContain('not a supported Keynest');http.expectNone(() => true);expect(component.filename()).toBe('');expect(field('passphrase').value).toBe('');
    const large = new File(['synthetic'], 'too-large.keynest');Object.defineProperty(large, 'size', { value: 8 * 1024 * 1024 + 80 });
    choose(large);component.review(new Event('submit'));expect(readers.length).toBe(1);http.expectNone(() => true);
  });

  it('invalidates edits and clears all file/credential/plan state on expiry', async () => {
    vi.useFakeTimers();
    review();field('account-password').value = account;field('passphrase').value = 'Different synthetic backup passphrase';field('passphrase').dispatchEvent(new Event('input'));
    expect(component.preview()).toBeNull();expect(field('account-password').value).toBe('');component.apply(new Event('submit'));http.expectNone(applyUrl);
    review();field('account-password').value = account;await vi.advanceTimersByTimeAsync(300_000);
    expect(component.preview()).toBeNull();expect(component.filename()).toBe('');expect(field('passphrase').value).toBe('');expect(field('account-password').value).toBe('');
    expect(component.status()).toContain('expired');component.apply(new Event('submit'));http.expectNone(applyUrl);
  });

  it('aborts pending reads and cancels previews with immediate cleanup before closing', () => {
    choose();component.review(new Event('submit'));closing.next();expect(FileReader.prototype.abort).toHaveBeenCalled();expect(readers.at(-1)!.onload).toBeNull();
    expect(field('passphrase').value).toBe('');expect(component.filename()).toBe('');http.expectNone(() => true);
    choose();component.review(new Event('submit'));finishRead();const request = http.expectOne(previewUrl);closing.next();
    expect(request.cancelled).toBe(true);expect(component.preview()).toBeNull();expect(field('passphrase').value).toBe('');
  });

  it('requires explicit new review after a fixed reauthentication refusal and never retries apply', () => {
    review();apply().flush({ code: 'RESTORE_REAUTH_FAILED' }, { status: 403, statusText: 'Forbidden' });
    expect(component.blocked()).toBe(false);expect(component.error()).toContain('Account password verification failed');expect(component.preview()).toBeNull();
    component.apply(new Event('submit'));http.expectNone(applyUrl);expect(component.filename()).toBe('');
  });

  it('says nothing was restored after too many wrong passwords', () => {
    review();apply().flush({ code: 'RATE_LIMITED' }, { status: 429, statusText: 'Too Many Requests' });
    expect(component.blocked()).toBe(false);expect(component.error()).toContain('Nothing was restored');
  });

  it('does not interrupt an already-sent apply when the idle review deadline passes', async () => {
    vi.useFakeTimers();
    review();const request = apply();await vi.advanceTimersByTimeAsync(300_001);expect(request.cancelled).toBe(false);expect(component.applying()).toBe(true);
    request.flush({ restoredCount: 2, updatedCount: 0, skippedCount: 0, receivingPolicyUnchanged: true });expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
  });

  it('treats a generic transaction failure as uncertain rather than assuming the commit was rolled back', () => {
    review();apply().flush({ code: 'RESTORE_FAILED' }, { status: 503, statusText: 'Unavailable' });
    expect(component.blocked()).toBe(true);component.review(new Event('submit'));http.expectNone(previewUrl);
  });

  it('does not report success for an unrecognized successful apply response', () => {
    review();apply().flush({ restoredCount: 1, updatedCount: 0, skippedCount: 0, receivingPolicyUnchanged: true });
    expect(component.blocked()).toBe(true);expect(TestBed.inject(MatDialogRef).close).not.toHaveBeenCalled();
  });

  it('keeps unknown apply outcomes blocked even after the transient error is dismissed', () => {
    review();apply().error(new ProgressEvent('error'));
    expect(component.blocked()).toBe(true);expect(component.preview()).toBeNull();expect(component.filename()).toBe('');
    component.error.set('');fixture.detectChanges();expect(fixture.nativeElement.textContent).toContain('may have finished');
    expect(fixture.nativeElement.querySelector('form')).toBeNull();component.review(new Event('submit'));component.apply(new Event('submit'));http.expectNone(() => true);
  });

  it('clears on page hide, treating an already-sent apply as uncertain rather than a rollback', () => {
    review();const request = apply();window.dispatchEvent(new Event('pagehide'));
    expect(request.cancelled).toBe(true);expect(component.blocked()).toBe(true);expect(component.filename()).toBe('');expect(field('passphrase').value).toBe('');
  });

  it('treats a late input event that interrupts a sent apply as uncertain', () => {
    review();const request = apply();field('passphrase').dispatchEvent(new Event('input'));
    expect(request.cancelled).toBe(true);expect(component.blocked()).toBe(true);expect(component.preview()).toBeNull();expect(component.filename()).toBe('');
  });

  it('discards late responses after a session change and clears expired authentication', () => {
    review();const request = apply();TestBed.inject(AuthService).setSession('other-session', 'other@example.test');
    request.flush({ restoredCount: 2, updatedCount: 0, skippedCount: 0, receivingPolicyUnchanged: true });expect(TestBed.inject(MatDialogRef).close).not.toHaveBeenCalled();
    fixture.detectChanges();expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalledWith();expect(component.filename()).toBe('');
  });

  it('clears the session and credentials on an unauthenticated response', () => {
    choose();component.review(new Event('submit'));finishRead();http.expectOne(previewUrl).flush({ code: 'RESTORE_SESSION_REQUIRED' }, { status: 401, statusText: 'Unauthorized' });
    expect(TestBed.inject(AuthService).signedIn()).toBe(false);expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();expect(field('passphrase').value).toBe('');
  });

  it('refuses malformed or expired preview responses without enabling apply', () => {
    choose();component.review(new Event('submit'));finishRead();http.expectOne(previewUrl).flush({ ...ticket(), expiresAt: new Date(Date.now() - 1).toISOString() });
    expect(component.preview()).toBeNull();expect(component.filename()).toBe('');component.apply(new Event('submit'));http.expectNone(applyUrl);
  });

  it('reviews partial duplicate counts and accepts only the matching committed add/skip result', () => {
    choose();component.review(new Event('submit'));finishRead();
    http.expectOne(previewUrl).flush({ ...ticket(), newItemCount: 1, skippedCount: 1, entries: [entry(0), { ...entry(1), matchKind: 'identical', matches: [match(1)] }] });fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('1 to add; 0 to update; 1 to ignore');
    apply().flush({ restoredCount: 1, updatedCount: 0, skippedCount: 1, receivingPolicyUnchanged: true });
    expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalledWith({ restoredCount: 1, updatedCount: 0, skippedCount: 1, receivingPolicyUnchanged: true });
  });

  it('shows an all-duplicate no-op without asking for an account password or sending apply', () => {
    choose();component.review(new Event('submit'));finishRead();
    http.expectOne(previewUrl).flush({ ...ticket(), newItemCount: 0, skippedCount: 2, entries: [0, 1].map(index => ({ ...entry(index), matchKind: 'identical', matches: [match(index)] })) });fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('All items already exist');expect(fixture.nativeElement.querySelector('#restore-account-password')).toBeNull();
    component.apply(new Event('submit'));http.expectNone(applyUrl);
  });

  it('rejects inconsistent count summaries and mismatched skip results', () => {
    choose();component.review(new Event('submit'));finishRead();http.expectOne(previewUrl).flush({ ...ticket(), newItemCount: 2, skippedCount: 1 });
    expect(component.preview()).toBeNull();component.apply(new Event('submit'));http.expectNone(applyUrl);
    review();apply().flush({ restoredCount: 2, updatedCount: 0, skippedCount: 1, receivingPolicyUnchanged: true });expect(component.blocked()).toBe(true);
  });

  it('binds explicit update/keep-both choices to a new review and requires replacement confirmation', () => {
    choose();component.review(new Event('submit'));finishRead();
    const entries = [{ ...entry(0), matchKind: 'conflict', matches: [match(0, ['password', 'expiresAt'])] }, { ...entry(1), matchKind: 'identical', matches: [match(1)] }];
    http.expectOne(previewUrl).flush({ ...ticket(), newItemCount: 0, skippedCount: 2, entries });fixture.detectChanges();
    expect(component.decisions().every(choice => choice.action === 'ignore')).toBe(true);
    component.chooseAction(0, 'update');component.chooseAction(1, 'add');fixture.detectChanges();
    expect(component.selectionDirty()).toBe(true);expect(component.preview()?.planId).toBe('');expect(component.selectedMatch(0)?.changedFields).toContain('password');
    component.apply(new Event('submit'));http.expectNone(applyUrl);
    component.review(new Event('submit'));finishRead();const review = http.expectOne(previewUrl);
    expect(review.request.body.decisions).toEqual([{ sourceIndex: 0, action: 'update', targetId: match(0).targetId }, { sourceIndex: 1, action: 'add', targetId: null }]);
    review.flush({ ...ticket(), planId: 'b'.repeat(43), newItemCount: 1, updatedItemCount: 1, skippedCount: 0, entries });fixture.detectChanges();
    expect(component.selectionDirty()).toBe(false);field('account-password').value = account;field('update-confirmation').checked = true;
    component.apply(new Event('submit'));expect(field('update-confirmation').checked).toBe(false);finishRead();
    const request = http.expectOne(applyUrl);expect(request.request.body.confirmUpdates).toBe(true);expect(request.request.body.planId).toBe('b'.repeat(43));expect(request.request.body.decisions).toBeUndefined();
    request.flush({ restoredCount: 1, updatedCount: 1, skippedCount: 0, receivingPolicyUnchanged: true });
    expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalledWith({ restoredCount: 1, updatedCount: 1, skippedCount: 0, receivingPolicyUnchanged: true });
  });

  it('keeps the backup passphrase out of password fields and names every restore field (#466)', () => {
    const host: HTMLElement = fixture.nativeElement, named = () => {
      for (const control of Array.from(host.querySelectorAll<HTMLInputElement | HTMLSelectElement>('input, select'))) {
        expect(control.id, control.outerHTML).not.toBe('');
      }
    };
    expect(field('passphrase').type).toBe('text');expect(getComputedStyle(field('passphrase')).getPropertyValue('-webkit-text-security')).toBe('disc');
    expect(field('passphrase').getAttribute('autocomplete')).toBe('one-time-code');expect(field('passphrase').getAttribute('spellcheck')).toBe('false');
    expect(field('passphrase').form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write it to their session files
    expect(field('passphrase').required).toBe(true);expect(field('passphrase').maxLength).toBe(1024);
    expect(field('passphrase').name).toBe('');expect(field('passphrase').hasAttribute('data-1p-ignore')).toBe(true);
    expect(host.querySelector('label[for="restore-passphrase"]')?.textContent).toContain('Backup passphrase');named();
    choose();component.review(new Event('submit'));finishRead();
    const entries = [{ ...entry(0), matchKind: 'conflict', matches: [match(0, ['password'])] }, { ...entry(1), matchKind: 'identical', matches: [match(1)] }];
    http.expectOne(previewUrl).flush({ ...ticket(), newItemCount: 0, skippedCount: 2, entries });fixture.detectChanges();
    component.chooseAction(0, 'update');fixture.detectChanges();named();
    component.review(new Event('submit'));finishRead();
    http.expectOne(previewUrl).flush({ ...ticket(), planId: 'b'.repeat(43), newItemCount: 0, updatedItemCount: 1, skippedCount: 1, entries });fixture.detectChanges();
    expect(field('account-password').type).toBe('password');expect(field('account-password').autocomplete).toBe('current-password');
    expect(field('update-confirmation')).not.toBeNull();named();
    field('account-password').value = account;field('update-confirmation').checked = true;
    const submit = new Event('submit', { cancelable: true });host.querySelector('form')!.dispatchEvent(submit);
    expect(submit.defaultPrevented).toBe(true);finishRead();http.expectOne(applyUrl);
  });

  it('requires choosing an ambiguous target and rejects using one target for two updates', () => {
    choose();component.review(new Event('submit'));finishRead();
    const matches = [match(0, ['password']), match(1, ['label'])];
    http.expectOne(previewUrl).flush({ ...ticket(), newItemCount: 0, skippedCount: 2, entries: [0, 1].map(index => ({ ...entry(index), matchKind: 'conflict', matches })) });fixture.detectChanges();
    component.chooseAction(0, 'update');expect(component.selectionValid()).toBe(false);component.chooseTarget(0, matches[0].targetId);expect(component.selectionValid()).toBe(true);
    component.chooseAction(1, 'update');component.chooseTarget(1, matches[0].targetId);expect(component.selectionValid()).toBe(false);
    component.review(new Event('submit'));http.expectNone(previewUrl);expect(component.error()).toContain('using each target only once');
    component.chooseTarget(1, matches[1].targetId);expect(component.selectionValid()).toBe(true);
  });

  it('immediately clears an entered account password when a reviewed choice changes', () => {
    review();const accountInput = field('account-password');accountInput.value = account;
    component.chooseAction(0, 'ignore');expect(accountInput.value).toBe('');expect(component.preview()?.planId).toBe('');
    component.apply(new Event('submit'));http.expectNone(applyUrl);fixture.detectChanges();expect(fixture.nativeElement.querySelector('#restore-account-password')).toBeNull();
  });

  it('keeps native code-point limits for Unicode review labels rather than rejecting valid surrogate pairs', () => {
    choose();component.review(new Event('submit'));finishRead();
    http.expectOne(previewUrl).flush({ ...ticket(), entries: [{ ...entry(0), label: '🔑'.repeat(200) }, entry(1)] });
    expect(component.preview()?.entries[0].label).toBe('🔑'.repeat(200));
    choose();component.review(new Event('submit'));finishRead();http.expectOne(previewUrl).flush({ ...ticket(), entries: [{ ...entry(0), label: '🔑'.repeat(201) }, entry(1)] });
    expect(component.preview()).toBeNull();
  });
});

/** #413 slice 7: browser-cookie builds restore with the CSRF header and never a bearer. */
describe('Vault encrypted restore dialog in browser-cookie builds', () => {
  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: MatDialogRef, useValue: { beforeClosed: () => new Subject<void>(), close: vi.fn() } },
    ] });
    TestBed.inject(AuthService).setBrowserSession('sample@example.test', 'session-csrf');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  it('previews and applies with the CSRF header', async () => {
    const fixture = TestBed.createComponent(VaultRestoreDialogComponent);fixture.detectChanges();
    const component = fixture.componentInstance, http = TestBed.inject(HttpTestingController);
    const field = (id: string) => fixture.nativeElement.querySelector('#restore-' + id) as HTMLInputElement;
    const choose = () => {
      const transfer = new DataTransfer();transfer.items.add(new File([frame() as BlobPart], 'synthetic.keynest'));
      field('file').files = transfer.files;field('file').dispatchEvent(new Event('change'));fixture.detectChanges();
      field('passphrase').value = phrase;
    };
    const settle = () => new Promise(resolve => setTimeout(resolve, 50));
    choose();component.review(new Event('submit'));await settle();
    const preview = http.expectOne(previewUrl);
    expect(preview.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(preview.request.headers.has('Authorization')).toBe(false);
    preview.flush(ticket());fixture.detectChanges();
    field('account-password').value = account;component.apply(new Event('submit'));await settle();
    const apply = http.expectOne(applyUrl);
    expect(apply.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
    expect(apply.request.headers.has('Authorization')).toBe(false);
    apply.flush({ created: 2, updated: 0, skipped: 0 });fixture.destroy();
  });

  it('closes and resets when the browser session marker changes (cross-tab sign-out)', () => {
    const fixture = TestBed.createComponent(VaultRestoreDialogComponent);fixture.detectChanges();
    TestBed.inject(AuthService).clearSession();TestBed.tick();
    expect(TestBed.inject(MatDialogRef).close).toHaveBeenCalled();
    fixture.destroy();
  });
});
