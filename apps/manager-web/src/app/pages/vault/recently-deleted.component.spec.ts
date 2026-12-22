import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MatDialog } from '@angular/material/dialog';
import { provideRouter } from '@angular/router';
import { Subject } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { PERMANENT_DELETE_LIMIT, RecentlyDeletedPageComponent } from './recently-deleted.component';
import { BatchDeleteResult } from './vault-batch-delete-dialog.component';

const listing = {
  asOf: '2026-12-22T12:00:00Z', retentionDays: 30, items: [
    { id: '00000000-0000-0000-0000-00000000000a', label: 'Bank', kind: 'login', deletedAt: '2026-12-20T12:00:00Z',
      purgeAt: '2027-01-19T12:00:00Z', unavailable: false, unavailableReason: null },
    { id: '00000000-0000-0000-0000-00000000000b', label: null, kind: null, deletedAt: '2026-12-21T12:00:00Z',
      purgeAt: '2027-01-20T12:00:00Z', unavailable: true, unavailableReason: 'rollback_anchor' },
  ],
};

describe('Recently deleted page (ADR-0036)', () => {
  beforeEach(() => {
    sessionStorage.clear();
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
      { provide: API_BASE_URL, useValue: '/api/v1' }] });
    TestBed.inject(AuthService).setSession('synthetic-session', 'sample@example.test');
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify();TestBed.inject(AuthService).clearSession(); });

  function open() {
    const fixture = TestBed.createComponent(RecentlyDeletedPageComponent);fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/vault/recently-deleted').flush(listing);fixture.detectChanges();
    return { fixture, http, host: fixture.nativeElement as HTMLElement, component: fixture.componentInstance };
  }

  it('lists each item with its purge date and offers recovery only for readable items', () => {
    const { host } = open();
    expect(host.textContent).toContain('stay here for 30 days');
    expect(host.textContent).toContain('Bank');
    expect(host.textContent).toContain('Unavailable item');
    expect(host.querySelectorAll('button[aria-label^="Recover"]').length).toBe(1);
    expect(host.querySelectorAll('button[aria-label$="for good"]').length).toBe(2);
  });

  it('recovers an item without a password and reloads the list', () => {
    const { fixture, http, component } = open();
    component.recover(listing.items[0] as never);
    const request = http.expectOne('/api/v1/vault/recently-deleted/00000000-0000-0000-0000-00000000000a/recover');
    expect(request.request.method).toBe('POST');expect(request.request.body).toBeNull();
    request.flush({ id: listing.items[0].id });
    http.expectOne('/api/v1/vault/recently-deleted').flush({ ...listing, items: [listing.items[1]] });fixture.detectChanges();
    expect(component.status()).toContain('Recovered “Bank”');
  });

  it('explains a duplicate instead of recovering it', () => {
    const { http, component } = open();
    component.recover(listing.items[0] as never);
    http.expectOne('/api/v1/vault/recently-deleted/00000000-0000-0000-0000-00000000000a/recover')
      .flush({ code: 'VAULT_ITEM_DUPLICATE' }, { status: 409, statusText: 'Conflict' });
    http.expectOne('/api/v1/vault/recently-deleted').flush(listing);
    expect(component.error()).toContain('already has the same item');
  });

  it('deletes at most 500 items at a time and says so', () => {
    const fixture = TestBed.createComponent(RecentlyDeletedPageComponent);fixture.detectChanges();
    const many = Array.from({ length: PERMANENT_DELETE_LIMIT + 1 }, (_, index) =>
      ({ ...listing.items[0], id: `00000000-0000-0000-0000-${String(index).padStart(12, '0')}` }));
    TestBed.inject(HttpTestingController).expectOne('/api/v1/vault/recently-deleted').flush({ ...listing, items: many });
    fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    expect(host.textContent).toContain('Delete the first 500 for good');
    expect(fixture.componentInstance.everyId().length).toBe(PERMANENT_DELETE_LIMIT);
  });

  it('reports what the delete-for-good dialog did and reloads the list', () => {
    const { http, component } = open();
    let closed = new Subject<BatchDeleteResult | undefined>();
    const launch = vi.spyOn(TestBed.inject(MatDialog), 'open').mockImplementation(() => ({ afterClosed: () => closed, close: vi.fn() }) as never);
    component.deleteForGood([listing.items[0].id]);
    expect((launch.mock.lastCall![1] as { data: { ids: string[]; permanent: boolean } }).data)
      .toEqual({ ids: [listing.items[0].id], permanent: true });
    closed.next({ deletedCount: 1 });closed.complete();http.expectOne('/api/v1/vault/recently-deleted').flush(listing);
    expect(component.status()).toBe('Deleted 1 item for good.');
    closed = new Subject<BatchDeleteResult | undefined>();component.deleteForGood([listing.items[0].id]);
    closed.next({ stale: true });closed.complete();http.expectOne('/api/v1/vault/recently-deleted').flush(listing);
    expect(component.error()).toContain('no longer in Recently deleted');
    closed = new Subject<BatchDeleteResult | undefined>();component.deleteForGood([listing.items[0].id]);
    closed.next(undefined);closed.complete();http.expectNone('/api/v1/vault/recently-deleted');
  });

  it('offers to try again when the list cannot load', () => {
    const fixture = TestBed.createComponent(RecentlyDeletedPageComponent);fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/vault/recently-deleted').flush(null, { status: 503, statusText: 'Unavailable' });fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    expect(host.textContent).not.toContain('Loading Recently deleted');
    (Array.from(host.querySelectorAll('button')).find(button => button.textContent?.includes('Try again')) as HTMLButtonElement).click();
    http.expectOne('/api/v1/vault/recently-deleted').flush(listing);fixture.detectChanges();
    expect(host.textContent).toContain('Bank');
  });

  it('drops the previous account’s items when the session changes', () => {
    const { fixture, http, host } = open();
    TestBed.inject(AuthService).setSession('another-synthetic-session', 'other@example.test');fixture.detectChanges();
    expect(host.textContent).not.toContain('Bank');
    http.expectOne('/api/v1/vault/recently-deleted').flush({ ...listing, items: [] });fixture.detectChanges();
    expect(host.textContent).toContain('Nothing is in Recently deleted');
  });
});
