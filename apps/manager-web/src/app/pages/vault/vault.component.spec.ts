import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { MatDialog } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { VaultPageComponent } from './vault.component';
import { VaultItem } from './vault-item';
import { VaultPage } from './vault-metadata';
import { RestoreResult } from './vault-restore-dialog.component';
import { BatchDeleteResult } from './vault-batch-delete-dialog.component';
import { REVEALED_GENERATIONS_KEY } from './revealed-generations';

const sample: VaultItem = { id: '00000000-0000-0000-0000-000000000001', label: 'Example account', username: 'demo-user', url: 'https://example.test/login', policyId: 'keynest.default.v1' };
const second: VaultItem = { ...sample, id: '00000000-0000-0000-0000-000000000002', label: 'Second account' };
const endpoint = '/api/v1/vault/items/search';
function page(items: VaultItem[] = [], options: Partial<VaultPage> = {}): VaultPage {
  const total = options.totalMatches ?? items.length;
  return { asOf: '2026-11-21T12:00:00Z', items, totalMatches: total, page: 0, size: 10, totalPages: Math.ceil(total / (options.size ?? 10)),
    counts: { total, expired: 0, soon: 0, upcoming: 0, later: 0, unset: total }, ...options };
}

describe('Bounded Vault browsing', () => {
  let fixture: ComponentFixture<VaultPageComponent>;
  let component: VaultPageComponent;
  let http: HttpTestingController;
  beforeEach(() => {
    sessionStorage.clear();localStorage.clear();sessionStorage.setItem('keynest.token', 'session-token');
    TestBed.configureTestingModule({ imports: [VaultPageComponent], providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(), { provide: API_BASE_URL, useValue: '/api/v1' }] });
    vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    fixture = TestBed.createComponent(VaultPageComponent);component = fixture.componentInstance;http = TestBed.inject(HttpTestingController);
    const request = http.expectOne(endpoint);expect(request.request.method).toBe('POST');
    expect(request.request.headers.get('Authorization')).toBe('Bearer session-token');
    expect(request.request.body).toEqual({ page: 0, size: 10, query: '', field: 'all', expiry: 'all', sort: 'label', itemId: null });
    request.flush(page());fixture.detectChanges();
  });
  afterEach(() => { http.match('/api/v1/vault/site-rules');fixture.destroy();http.verify();TestBed.inject(AuthService).clearSession();localStorage.clear(); });
  function load(items: VaultItem[] = [sample], options: Partial<VaultPage> = {}) {
    component.refreshVault();http.expectOne(endpoint).flush(page(items, options));fixture.detectChanges();
  }
  function open(index = 0) {
    fixture.nativeElement.querySelectorAll('mat-expansion-panel-header')[index].click();fixture.detectChanges();
  }
  function reveal(generation?: number) {
    component.reveal(sample.id);
    const request = http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`);expect(request.request.method).toBe('POST');
    request.flush(generation === undefined ? { password: 'synthetic secret' } : { password: 'synthetic secret', generation });fixture.detectChanges();
  }
  const recorded = () => JSON.parse(localStorage.getItem(REVEALED_GENERATIONS_KEY) ?? '{}') as Record<string, number>;

  it('retains only selected identities across pages and filters, and clears them on session change', () => {
    load([sample]);component.selectForExport(sample.id, true);
    load([second]);component.selectForExport(second.id, true);
    component.setExpiry('attention');http.expectOne(endpoint).flush(page());
    expect([...component.exportIds()]).toEqual([sample.id, second.id]);
    component.selectForExport('unavailable-id', true);expect(component.exportIds().size).toBe(2);
    TestBed.inject(AuthService).clearSession();fixture.detectChanges();expect(component.exportIds().size).toBe(0);
  });

  it('gives every browse and selection control an id or name for browser form tooling (#466)', () => {
    load([sample, second]);
    const controls = Array.from(fixture.nativeElement.querySelectorAll('input, select')) as (HTMLInputElement | HTMLSelectElement)[];
    expect(controls.length).toBeGreaterThan(4);
    for (const control of controls) expect(control.id || control.name, control.outerHTML).not.toBe('');
    expect(new Set(controls.map(control => control.id).filter(Boolean)).size).toBe(controls.filter(control => control.id).length);
  });

  it('conceals before restore, prevents overlapping dialogs and refreshes only after confirmed success for the same session', () => {
    load();open();reveal();let closed = new Subject<RestoreResult | undefined>();
    const dialog = { afterClosed: () => closed, close: vi.fn() };
    const launch = vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue(dialog as never);
    component.openRestore();expect(component.revealed()).toEqual({});expect(launch).toHaveBeenCalledTimes(1);
    const config = launch.mock.lastCall![1] as { autoFocus: string; ariaLabelledBy: string; restoreFocus: boolean };
    expect(config.autoFocus).toBe('first-heading');expect(config.ariaLabelledBy).toBe('restore-title');expect(config.restoreFocus).toBe(true);
    component.openRestore();component.openExport();expect(launch).toHaveBeenCalledTimes(1);http.expectNone(endpoint);
    closed.next(undefined);closed.complete();http.expectNone(endpoint);closed = new Subject<RestoreResult | undefined>();
    component.openRestore();closed.next({ restoredCount: 2, updatedCount: 0, skippedCount: 0, receivingPolicyUnchanged: true });http.expectOne(endpoint).flush(page([sample]));
    closed.complete();
  });

  it('closes restore on a session change and never refreshes another account from an old result', () => {
    const closed = new Subject<RestoreResult>();const dialog = { afterClosed: () => closed, close: vi.fn() };
    vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue(dialog as never);component.openRestore();
    TestBed.inject(AuthService).setSession('different-session', 'other@example.test');fixture.detectChanges();expect(dialog.close).toHaveBeenCalled();
    closed.next({ restoredCount: 2, updatedCount: 0, skippedCount: 0, receivingPolicyUnchanged: true });http.expectNone(endpoint);closed.complete();
  });

  it('selects through the badge inside the card without expanding it, with an independent keyboard focus target', () => {
    load();const host: HTMLElement = fixture.nativeElement;
    const card = host.querySelector<HTMLElement>('.export-item')!;
    const header = card.querySelector<HTMLElement>('mat-expansion-panel-header')!;
    const checkbox = card.querySelector<HTMLInputElement>('.selection-badge input')!;
    expect(header.querySelector('input, button, a')).toBeNull();
    expect(card.querySelectorAll('.badge-initial').length).toBe(1);expect(card.querySelector('.item-avatar')).toBeNull();
    expect(checkbox.getAttribute('aria-label')).toContain('Example account');
    checkbox.focus();expect(document.activeElement).toBe(checkbox);checkbox.click();fixture.detectChanges();
    expect(component.exportIds().has(sample.id)).toBe(true);expect(header.getAttribute('aria-expanded')).toBe('false');
    expect(card.classList.contains('is-selected')).toBe(true);expect(card.querySelector('.badge-check')?.textContent).toBe('✓');
    header.click();fixture.detectChanges();expect(header.getAttribute('aria-expanded')).toBe('true');expect(checkbox.checked).toBe(true);
    checkbox.click();fixture.detectChanges();expect(header.getAttribute('aria-expanded')).toBe('true');expect(component.exportIds().size).toBe(0);
  });

  it('shows a selection bar with the count, Export selected, Delete selected and Clear selection only while items are selected', () => {
    load([sample, second]);const host: HTMLElement = fixture.nativeElement;
    const bar = host.querySelector<HTMLElement>('section.selection-bar')!;const summary = bar.querySelector<HTMLElement>('[role=status]')!;
    expect(bar.getAttribute('aria-label')).toBe('Selected items');expect(bar.classList.contains('active')).toBe(false);
    expect(summary.textContent).toContain('Select items with the badge');expect(bar.querySelectorAll('button').length).toBe(0);
    host.querySelectorAll<HTMLInputElement>('.selection-badge input')[0].click();host.querySelectorAll<HTMLInputElement>('.selection-badge input')[1].click();fixture.detectChanges();
    expect(bar.classList.contains('active')).toBe(true);expect(bar.querySelector('[role=status]')).toBe(summary);
    expect(summary.textContent).toContain('2 selected');expect(summary.textContent).toContain('maximum 500');
    expect(Array.from(bar.querySelectorAll('button'), button => button.textContent?.trim())).toEqual(['Export selected', 'Delete selected', 'Clear selection']);
    load([]);expect(bar.classList.contains('active')).toBe(true);expect(summary.textContent).toContain('2 selected');
  });

  it('opens the existing export flow with the selection, conceals first and honors reduced motion', () => {
    load();open();reveal();component.selectForExport(sample.id, true);fixture.detectChanges();
    const closed = new Subject<void>();const dialog = { afterClosed: () => closed, close: vi.fn() };
    const launch = vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue(dialog as never);
    vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true, media: '(prefers-reduced-motion: reduce)', addEventListener: () => undefined, removeEventListener: () => undefined, addListener: () => undefined, removeListener: () => undefined } as unknown as MediaQueryList);
    const exportSelected = Array.from(fixture.nativeElement.querySelectorAll('.selection-bar button') as NodeListOf<HTMLButtonElement>).find(button => button.textContent?.trim() === 'Export selected')!;
    exportSelected.click();
    expect(launch).toHaveBeenCalledTimes(1);expect(component.revealed()).toEqual({});
    const config = launch.mock.lastCall![1] as { data: { ids: string[] }; enterAnimationDuration: number; exitAnimationDuration: number; restoreFocus: boolean; autoFocus: string; ariaLabelledBy: string };
    expect(config.autoFocus).toBe('first-heading');expect(config.ariaLabelledBy).toBe('export-title');
    expect(config.data.ids).toEqual([sample.id]);expect(config.enterAnimationDuration).toBe(0);expect(config.exitAnimationDuration).toBe(0);expect(config.restoreFocus).toBe(true);
    exportSelected.click();expect(launch).toHaveBeenCalledTimes(1);expect(component.exportIds().has(sample.id)).toBe(true);
    closed.next();closed.complete();http.expectNone(request => request.url.includes('/exports/'));
  });

  it('opens the batch delete confirmation with the selection, then clears it, reports the count and refreshes', () => {
    load([sample, second]);open();reveal();component.selectForExport(sample.id, true);component.selectForExport(second.id, true);fixture.detectChanges();
    let closed = new Subject<BatchDeleteResult | undefined>();const dialog = { afterClosed: () => closed, close: vi.fn() };
    const launch = vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue(dialog as never);
    const host: HTMLElement = fixture.nativeElement;
    const deleteSelected = Array.from(host.querySelectorAll<HTMLButtonElement>('.selection-bar button')).find(button => button.textContent?.trim() === 'Delete selected')!;
    deleteSelected.click();
    expect(launch).toHaveBeenCalledTimes(1);expect(component.revealed()).toEqual({});
    const config = launch.mock.lastCall![1] as { data: { ids: string[] }; restoreFocus: boolean; ariaLabelledBy: string };
    expect(config.data.ids).toEqual([sample.id, second.id]);expect(config.restoreFocus).toBe(true);expect(config.ariaLabelledBy).toBe('batch-delete-title');
    deleteSelected.click();component.openExport();component.openRestore();expect(launch).toHaveBeenCalledTimes(1);
    // Cancelling keeps the selection and changes nothing.
    closed.next(undefined);closed.complete();http.expectNone(endpoint);expect(component.exportIds().size).toBe(2);
    closed = new Subject<BatchDeleteResult | undefined>();component.openBatchDelete();expect(launch).toHaveBeenCalledTimes(2);
    closed.next({ deletedCount: 2 });http.expectOne(endpoint).flush(page([]));fixture.detectChanges();closed.complete();
    expect(component.exportIds().size).toBe(0);expect(component.restoreStatus()).toBe('Moved 2 items to Recently deleted.');
    expect(document.activeElement).toBe(host.querySelector('.selection-bar [role=status]'));
  });

  it('reports a stale selection without deleting anything and ignores results after a session change', () => {
    load([sample]);component.selectForExport(sample.id, true);fixture.detectChanges();
    let closed = new Subject<BatchDeleteResult | undefined>();const dialog = { afterClosed: () => closed, close: vi.fn() };
    vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue(dialog as never);
    component.openBatchDelete();closed.next({ stale: true });http.expectOne(endpoint).flush(page([sample]));closed.complete();
    expect(component.exportIds().size).toBe(0);expect(component.selectionError()).toContain('Nothing was moved');
    component.selectForExport(sample.id, true);closed = new Subject<BatchDeleteResult | undefined>();component.openBatchDelete();
    TestBed.inject(AuthService).setSession('different-session', 'other@example.test');fixture.detectChanges();expect(dialog.close).toHaveBeenCalled();
    http.match(endpoint).forEach(request => request.flush(page()));
    closed.next({ deletedCount: 1 });http.expectNone(endpoint);expect(component.restoreStatus()).toBe('');closed.complete();
  });

  it('reloads the Vault and asks the owner to check it when the delete outcome is unknown', () => {
    load([sample, second]);component.selectForExport(sample.id, true);fixture.detectChanges();
    const closed = new Subject<BatchDeleteResult | undefined>();const dialog = { afterClosed: () => closed, close: vi.fn() };
    vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue(dialog as never);
    component.openBatchDelete();closed.next({ uncertain: true });http.expectOne(endpoint).flush(page([second]));closed.complete();
    expect(component.exportIds().size).toBe(0);expect(component.restoreStatus()).toBe('');
    expect(component.selectionError()).toContain('could not confirm whether the items were moved to Recently deleted');
  });

  it('clears the selection from the bar and keeps keyboard focus on the bar summary', () => {
    load([sample, second]);component.selectForExport(sample.id, true);component.selectForExport(second.id, true);fixture.detectChanges();
    const host: HTMLElement = fixture.nativeElement;
    const clear = Array.from(host.querySelectorAll<HTMLButtonElement>('.selection-bar button')).find(button => button.textContent?.trim() === 'Clear selection')!;
    clear.focus();clear.click();fixture.detectChanges();
    expect(component.exportIds().size).toBe(0);expect(host.querySelectorAll('.selection-bar button').length).toBe(0);
    expect(document.activeElement).toBe(host.querySelector('.selection-bar [role=status]'));
    expect(host.querySelector('.selection-bar')?.classList.contains('active')).toBe(false);
    expect(Array.from(host.querySelectorAll<HTMLInputElement>('.selection-badge input'), input => input.checked)).toEqual([false, false]);
  });

  it('keeps collapsed metadata concise, expands explicit actions and never reveals on expansion', () => {
    load();const host: HTMLElement = fixture.nativeElement;
    const header = host.querySelector('mat-expansion-panel-header')!;
    expect(header.textContent).toContain('Example account');expect(header.textContent).toContain('example.test');
    expect(header.querySelector('button, a')).toBeNull();expect(host.querySelector('kn-vault-item-details')).toBeNull();
    open();expect(host.querySelector('.item-metadata')?.textContent).toContain('demo-user');
    expect(Array.from(host.querySelectorAll('.vault-actions a'), link => link.getAttribute('href'))).toEqual([`/vault/edit/${sample.id}`, `/vault/rotate/${sample.id}`]);
    expect(host.querySelector('output.secret')).toBeNull();http.expectNone(request => request.url.includes('/reveal'));
    expect(header.getAttribute('aria-expanded')).toBe('true');
  });

  it('debounces private search, cancels older reads and combines field/expiry scopes in the body', async () => {
    vi.useFakeTimers();
    component.search('literal%_');await vi.advanceTimersByTimeAsync(249);http.expectNone(endpoint);await vi.advanceTimersByTimeAsync(1);
    const first = http.expectOne(endpoint);expect(first.request.urlWithParams).toBe(endpoint);expect(first.request.body.query).toBe('literal%_');
    component.search('new query');expect(first.cancelled).toBe(true);await vi.advanceTimersByTimeAsync(250);
    const latest = http.expectOne(endpoint);latest.flush(page([sample]));
    component.setField('username');const field = http.expectOne(endpoint);expect(field.request.body.field).toBe('username');field.flush(page([sample]));
    component.setExpiry('attention');const expiry = http.expectOne(endpoint);expect(expiry.request.body.expiry).toBe('attention');expect(expiry.request.body.query).toBe('new query');expiry.flush(page());
    expect(TestBed.inject(Router).navigate).toHaveBeenCalledWith([], expect.objectContaining({ queryParams: { expiry: 'attention', item: null } }));
    expect(JSON.stringify(history.state)).not.toContain('new query');
  });

  it('honors page sizes, sorting and returned last-page clamping', () => {
    for (const size of [10, 25, 30, 50]) { component.setSize(size);const request = http.expectOne(endpoint);expect(request.request.body.size).toBe(size);request.flush(page([sample], { size, totalMatches: 100 })); }
    component.setSize(10);http.expectOne(endpoint).flush(page([sample], { totalMatches: 21 }));
    component.goToPage(2);const request = http.expectOne(endpoint);expect(request.request.body.page).toBe(2);
    request.flush(page([sample], { page: 1, totalPages: 2, totalMatches: 11, size: 10 }));expect(component.page()).toBe(1);
    component.setOrder('expiry');const sorted = http.expectOne(endpoint);expect(sorted.request.body.sort).toBe('expiry');expect(sorted.request.body.page).toBe(0);sorted.flush(page());
  });

  it('keeps labeled semantic filters and returns focus to results after numbered page navigation', () => {
    load([sample], { totalMatches: 30, totalPages: 3 });
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('.expiry-filters button[data-tone=healthy]')?.textContent).toContain('30+ days');
    expect(host.querySelectorAll('.expiry-filters button[data-tone=urgent]').length).toBe(3);
    const focus = vi.spyOn(host.querySelector<HTMLElement>('#vault-heading')!, 'focus').mockImplementation(() => undefined as never);
    host.querySelector<HTMLButtonElement>('kn-pagination [aria-label="Page 2"]')!.click();
    const request = http.expectOne(endpoint);expect(request.request.body.page).toBe(1);
    request.flush(page([sample], { page: 1, totalMatches: 30, totalPages: 3 }));fixture.detectChanges();
    expect(focus).toHaveBeenCalledTimes(1);
    expect(host.querySelector('kn-pagination [aria-current=page]')?.textContent?.trim()).toBe('2');
    host.querySelector<HTMLButtonElement>('kn-pagination [aria-label="Page 2"]')!.click();http.expectNone(endpoint);
  });

  it('clears search while retaining the expiry filter and restoring input focus', async () => {
    vi.useFakeTimers();
    component.setExpiry('later');http.expectOne(endpoint).flush(page());component.search('label');await vi.advanceTimersByTimeAsync(250);http.expectOne(endpoint).flush(page());
    fixture.detectChanges();const input = fixture.nativeElement.querySelector('#vault-search');vi.spyOn(input, 'focus').mockImplementation(() => undefined as never);
    component.clearSearch(input);const request = http.expectOne(endpoint);expect(request.request.body.expiry).toBe('later');expect(request.request.body.query).toBe('');request.flush(page());expect(input.focus).toHaveBeenCalled();
  });

  it('marks an item that differs from the rollback anchor unavailable, with no details or actions, and counts missing items', () => {
    const gone: VaultItem = { id: '00000000-0000-0000-0000-000000000009', label: '', policyId: '', unavailable: true };
    load([sample, gone], { missingItems: 2 });const host: HTMLElement = fixture.nativeElement;
    const marked = host.querySelector('.unavailable-item')!;
    expect(marked.textContent).toContain('Unavailable item');expect(marked.textContent).toContain('doesn\'t match the vault\'s records');
    expect(marked.querySelector('button, a, input, mat-expansion-panel-header')).toBeNull();
    expect(host.querySelectorAll('mat-expansion-panel-header').length).toBe(1);
    expect(host.textContent).toContain('2 saved items are missing from the vault');
    load([sample]);expect(host.querySelector('.unavailable-item')).toBeNull();expect(host.textContent).not.toContain('missing from the vault');
  });

  it('distinguishes loading, first-use, filtered-empty and persistent failure/recovery states', () => {
    expect(fixture.nativeElement.textContent).toContain('first item');
    component.refreshVault();fixture.detectChanges();expect(fixture.nativeElement.textContent).toContain('Loading your Vault');
    http.expectOne(endpoint).flush({}, { status: 0, statusText: 'Offline' });fixture.detectChanges();
    component.error.set('');fixture.detectChanges();expect(fixture.nativeElement.querySelector('.browse-state.failure')?.textContent).toContain('Could not reach the API');
    component.refreshVault();http.expectOne(endpoint).flush(page([], { counts: { total: 4, expired: 0, soon: 0, upcoming: 0, later: 4, unset: 0 } }));fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('No matching items');expect(fixture.nativeElement.querySelector('.browse-state.failure')).toBeNull();
  });

  it('keeps one panel open and cancels pending reveals when another item opens', () => {
    load([sample, second]);open();component.reveal(sample.id);const request = http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`);
    open(1);expect(request.cancelled).toBe(true);expect(component.expandedId()).toBe(second.id);
    expect(component.revealed()).toEqual({});
    expect(fixture.nativeElement.querySelectorAll('mat-expansion-panel-header[aria-expanded=true]').length).toBe(1);
  });

  it('uses POST, counts down and conceals at fifteen seconds', async () => {
    vi.useFakeTimers();
    load();open();reveal();expect(component.remainingSeconds()[sample.id]).toBe(15);
    await vi.advanceTimersByTimeAsync(1000);expect(component.remainingSeconds()[sample.id]).toBe(14);await vi.advanceTimersByTimeAsync(13999);expect(component.revealed()[sample.id]).toBe('synthetic secret');
    await vi.advanceTimersByTimeAsync(1);expect(component.revealed()[sample.id]).toBeUndefined();expect(component.remainingSeconds()[sample.id]).toBeUndefined();
  });

  it('conceals immediately on collapse, refresh and scope changes and never reveals an absent/collapsed row', () => {
    component.reveal(sample.id);http.expectNone(request => request.url.endsWith('/reveal'));
    load();open();reveal();open();expect(component.revealed()).toEqual({});
    open();reveal();component.refreshVault();expect(component.revealed()).toEqual({});http.expectOne(endpoint).flush(page([sample]));fixture.detectChanges();
    open();reveal();component.setSize(25);expect(component.revealed()).toEqual({});http.expectOne(endpoint).flush(page());
  });

  it('ignores responses after an immediate session change and clears all account metadata', () => {
    load();open();component.reveal(sample.id);const request = http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`);
    TestBed.inject(AuthService).setSession('new-session', 'other@example.test');request.flush({ password: 'late secret' });expect(component.revealed()).toEqual({});
    fixture.detectChanges();expect(component.items()).toEqual([]);expect(component.counts()).toBeNull();expect(component.query()).toBe('');
    expect(component.loadFailure()).toContain('session changed');
  });

  it('cancels obsolete page responses and discards a response after sign-out before its effect runs', () => {
    component.refreshVault();const first = http.expectOne(endpoint);component.refreshVault();expect(first.cancelled).toBe(true);
    const second = http.expectOne(endpoint);TestBed.inject(AuthService).clearSession();second.flush(page([sample]));
    expect(component.items()).toEqual([]);expect(component.vaultLoaded()).toBe(false);
  });

  it('confirms deletion once, then refreshes bounded counts and reconciles the page', () => {
    load();const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);component.remove(sample.id);http.expectNone(request => request.method === 'DELETE');
    confirm.mockReturnValue(true);component.remove(sample.id);component.remove(sample.id);const request = http.expectOne(`/api/v1/vault/items/${sample.id}`);
    expect(request.request.method).toBe('DELETE');request.flush(null, { status: 204, statusText: 'No Content' });
    http.expectOne(endpoint).flush(page());expect(component.items()).toEqual([]);expect(component.counts()?.total).toBe(0);expect(component.pending()).toBe(false);
  });

  it('asks for the password in a cookie build after the reveal budget, then reveals again (ADR-0033 §2)', () => {
    Object.defineProperty(TestBed.inject(AuthService), 'browserCookie', { value: true });
    const closed = new Subject<boolean>();const close = vi.fn();
    const dialogs = vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue({ afterClosed: () => closed, close } as never);
    load();open();component.reveal(sample.id);
    http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`)
      .flush({ error: 'reveal_unlock_required' }, { status: 403, statusText: 'Forbidden' });
    expect(dialogs).toHaveBeenCalledTimes(1);expect(component.error()).toBe('');
    closed.next(true);closed.complete();
    http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`).flush({ password: 'synthetic secret' });fixture.detectChanges();
    expect(component.revealed()[sample.id]).toBe('synthetic secret');
  });

  it('closes an open unlock prompt when the Vault page goes away (ADR-0033 §2)', () => {
    Object.defineProperty(TestBed.inject(AuthService), 'browserCookie', { value: true });
    const close = vi.fn();
    vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue({ afterClosed: () => new Subject<boolean>(), close } as never);
    load();open();component.reveal(sample.id);
    http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`)
      .flush({ error: 'reveal_unlock_required' }, { status: 403, statusText: 'Forbidden' });
    fixture.destroy();expect(close).toHaveBeenCalled();
  });

  it('shows an unlock refusal as an error in a bearer build, without asking for the password (ADR-0033)', () => {
    const dialogs = vi.spyOn(TestBed.inject(MatDialog), 'open');
    load();open();component.reveal(sample.id);
    http.expectOne(`/api/v1/vault/items/${sample.id}/reveal`)
      .flush({ error: 'reveal_unlock_required' }, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expect(dialogs).not.toHaveBeenCalled();expect(component.error()).not.toBe('');
    expect(component.revealed()[sample.id]).toBeUndefined();
  });

  it('warns when a reveal comes back older than this browser revealed, without repairing or hiding it (ADR-0025 §3)', () => {
    load();open();reveal(3);expect(component.rollbackWarning()).toBe('');expect(recorded()).toEqual({ [sample.id]: 3 });
    // Only item IDs and generations reach storage: no label, account or secret.
    expect(Object.keys(localStorage)).toEqual([REVEALED_GENERATIONS_KEY]);
    const kept = JSON.stringify({ ...localStorage });
    for (const text of ['synthetic secret', 'Example account', 'demo-user', 'example.test', 'session-token']) expect(kept).not.toContain(text);
    component.conceal(sample.id);reveal(4);expect(component.rollbackWarning()).toBe('');
    component.conceal(sample.id);reveal(2);
    expect(component.revealed()[sample.id]).toBe('synthetic secret');expect(recorded()).toEqual({ [sample.id]: 4 });
    const host: HTMLElement = fixture.nativeElement;const warning = host.querySelector<HTMLElement>('.rollback-warning[role=alert]')!;
    expect(warning.textContent).toContain('“Example account” came back older than the version this browser revealed before');
    expect(warning.textContent).not.toContain('synthetic secret');
    // It stays through a refresh, unlike a passing error, and goes when dismissed.
    component.refreshVault();http.expectOne(endpoint).flush(page([sample]));fixture.detectChanges();
    expect(host.querySelector('.rollback-warning')).not.toBeNull();
    host.querySelector<HTMLButtonElement>('.rollback-warning button')!.click();fixture.detectChanges();
    expect(host.querySelector('.rollback-warning')).toBeNull();expect(recorded()).toEqual({ [sample.id]: 4 });
    // Dismissing keeps the higher record, so the next reveal warns again; accepting keeps the checked version.
    open();component.conceal(sample.id);reveal(2);fixture.detectChanges();expect(component.rollbackWarning()).not.toBe('');
    const accept = Array.from(host.querySelectorAll<HTMLButtonElement>('.rollback-warning button')).find(button => button.textContent?.includes('keep this version'))!;
    accept.click();fixture.detectChanges();
    expect(host.querySelector('.rollback-warning')).toBeNull();expect(recorded()).toEqual({ [sample.id]: 2 });
    component.conceal(sample.id);reveal(2);expect(component.rollbackWarning()).toBe('');
  });

  it('warns when a reveal of an item this browser saw before comes back with no generation', () => {
    load();open();reveal(3);component.conceal(sample.id);reveal();
    expect(component.rollbackWarning()).toContain('came back older');expect(recorded()).toEqual({ [sample.id]: 3 });
  });

  it('checks nothing for a reveal without a generation and clears the warning on a session change', () => {
    load();open();reveal();expect(localStorage.getItem(REVEALED_GENERATIONS_KEY)).toBeNull();
    component.conceal(sample.id);reveal(5);component.conceal(sample.id);reveal(1);expect(component.rollbackWarning()).not.toBe('');
    TestBed.inject(AuthService).setSession('different-session', 'other@example.test');fixture.detectChanges();
    expect(component.rollbackWarning()).toBe('');expect(recorded()).toEqual({ [sample.id]: 5 });
  });

  it('forgets the generations of items the owner deletes here, and keeps them when the outcome is unknown', () => {
    localStorage.setItem(REVEALED_GENERATIONS_KEY, JSON.stringify({ [sample.id]: 4, [second.id]: 2 }));
    load([sample, second]);component.selectForExport(second.id, true);fixture.detectChanges();
    let closed = new Subject<BatchDeleteResult | undefined>();const dialog = { afterClosed: () => closed, close: vi.fn() };
    vi.spyOn(TestBed.inject(MatDialog), 'open').mockReturnValue(dialog as never);
    component.openBatchDelete();closed.next({ uncertain: true });http.expectOne(endpoint).flush(page([sample, second]));closed.complete();
    expect(recorded()).toEqual({ [sample.id]: 4, [second.id]: 2 });
    component.selectForExport(second.id, true);closed = new Subject<BatchDeleteResult | undefined>();component.openBatchDelete();
    closed.next({ deletedCount: 1 });http.expectOne(endpoint).flush(page([sample]));closed.complete();
    expect(recorded()).toEqual({ [sample.id]: 4 });
    vi.spyOn(window, 'confirm').mockReturnValue(true);component.remove(sample.id);
    http.expectOne(`/api/v1/vault/items/${sample.id}`).flush(null, { status: 204, statusText: 'No Content' });http.expectOne(endpoint).flush(page());
    expect(localStorage.getItem(REVEALED_GENERATIONS_KEY)).toBeNull();
  });
});
