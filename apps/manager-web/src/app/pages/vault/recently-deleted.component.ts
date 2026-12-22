import { Component, DestroyRef, OnDestroy, OnInit, effect, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { RouterLink } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatDialog, MatDialogRef } from '@angular/material/dialog';
import { Subscription, finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { InlineErrorComponent } from '../inline-error.component';
import { SessionFailures } from '../session-failure';
import { BatchDeleteData, BatchDeleteResult, VaultBatchDeleteDialogComponent } from './vault-batch-delete-dialog.component';

/** One item in Recently deleted (ADR-0036 §3); the label is absent when the item can't be read. */
export interface DeletedItem {
  id: string;
  label: string | null;
  kind: string | null;
  deletedAt: string;
  purgeAt: string;
  unavailable: boolean;
  unavailableReason: string | null;
}

export interface DeletedListing { asOf: string; retentionDays: number; items: DeletedItem[] }

/** The most items one request deletes for good; with more, Delete all for good deletes the first 500 and is pressed again. */
export const PERMANENT_DELETE_LIMIT = 500;

/**
 * Recently deleted (ADR-0036): items the owner deleted, with the date each is deleted for good. Recovering needs no
 * password; deleting for good, one item or all of them, asks for the item count and the account password.
 */
@Component({
  selector: 'kn-recently-deleted',
  imports: [DatePipe, RouterLink, MatButtonModule, InlineErrorComponent],
  styleUrls: ['../page-shared.css'],
  styles: [`
    :host { display: block; }
    .page-heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 1rem; margin-block-end: 2rem; }
    .page-heading .page-title { font-family: var(--kn-font-display); font-size: clamp(2rem, 4vw, 3rem); }
    .page-heading .page-lede { margin: 0; font-size: 1rem; }
    .muted { color: var(--kn-color-muted); }
    .deleted-list { list-style: none; padding: 0; margin: 1rem 0 0; display: grid; gap: 1rem; }
    .deleted-list li { border-block-end: 1px solid color-mix(in srgb, var(--kn-color-muted) 30%, transparent); padding-block-end: 1rem; }
    .danger-action {
      --mat-button-outlined-label-text-color: var(--kn-color-danger);
      --mat-button-outlined-state-layer-color: var(--kn-color-danger);
      border-color: color-mix(in srgb, var(--kn-color-danger) 65%, transparent);
      background: var(--kn-color-danger-surface);
    }
  `],
  template: `
<div class="page-heading">
  <div>
    <h1 class="page-title">Recently deleted</h1>
    @if (loaded()) {
      <p class="page-lede">Items you deleted stay here for {{ retentionDays() }} days, then Keynest deletes them for good. Recover an item to put it back in your Vault.</p>
    }
  </div>
  <div class="row"><a mat-stroked-button routerLink="/vault">Back to your Vault</a></div>
</div>
<kn-inline-error [(message)]="error" />
@if (status()) { <p role="status">{{ status() }}</p> }
@if (loadFailed()) {
  <div class="row"><button mat-stroked-button type="button" (click)="load()">Try again</button></div>
} @else if (!auth.token()) {
  <p>Your session ended. Sign in to see Recently deleted.</p>
} @else if (!loaded()) {
  <p role="status">Loading Recently deleted…</p>
} @else if (!items().length) {
  <p>Nothing is in Recently deleted.</p>
} @else {
  <div class="row"><button mat-stroked-button class="danger-action" type="button" [disabled]="pending()" (click)="deleteForGood(everyId())">{{ items().length > limit ? 'Delete the first ' + limit + ' for good' : 'Delete all for good' }}</button></div>
  @if (items().length > limit) { <p class="muted">Keynest deletes up to {{ limit }} items at a time. Press the button again for the rest.</p> }
  <ul class="deleted-list" aria-label="Items in Recently deleted">
    @for (item of items(); track item.id) {
      <li>
        <p>
          <strong>{{ item.unavailable ? 'Unavailable item' : item.label }}</strong>
          @if (item.unavailable) { <span> (its details can't be read; you can still delete it for good)</span> }
          <br /><span class="muted">Deleted {{ item.deletedAt | date: 'mediumDate' }}. Deleted for good on or after {{ item.purgeAt | date: 'mediumDate' }}.</span>
        </p>
        <div class="row">
          @if (!item.unavailable) {
            <button mat-stroked-button type="button" [disabled]="pending()" [attr.aria-label]="'Recover ' + item.label" (click)="recover(item)">Recover</button>
          }
          <button mat-stroked-button class="danger-action" type="button" [disabled]="pending()" [attr.aria-label]="'Delete ' + (item.label ?? 'this unavailable item') + ' for good'" (click)="deleteForGood([item.id])">Delete for good</button>
        </div>
      </li>
    }
  </ul>
}
`,
})
export class RecentlyDeletedPageComponent implements OnInit, OnDestroy {
  readonly auth = inject(AuthService);
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly dialogs = inject(MatDialog);
  private readonly failures = inject(SessionFailures);
  private readonly destroyRef = inject(DestroyRef);
  readonly limit = PERMANENT_DELETE_LIMIT;
  readonly items = signal<DeletedItem[]>([]);
  readonly retentionDays = signal(30);
  readonly loaded = signal(false);
  readonly loadFailed = signal(false);
  readonly pending = signal(false);
  readonly error = signal('');
  readonly status = signal('');
  private request?: Subscription;
  private dialog?: MatDialogRef<VaultBatchDeleteDialogComponent, BatchDeleteResult>;

  constructor() {
    let session = this.auth.token();
    effect(() => {
      const token = this.auth.token();
      if (session === token) return;
      session = token;this.request?.unsubscribe();this.dialog?.close();
      this.items.set([]);this.status.set('');this.error.set('');this.loaded.set(false);this.loadFailed.set(false);
      this.load();
    });
  }

  ngOnInit(): void { this.load(); }

  ngOnDestroy(): void { this.request?.unsubscribe();this.dialog?.close(); }

  everyId(): string[] { return this.items().map(item => item.id).slice(0, PERMANENT_DELETE_LIMIT); }

  load(): void {
    const token = this.auth.token();if (!token) return;
    this.request?.unsubscribe();this.loadFailed.set(false);
    this.request = this.http.get<DeletedListing>(`${this.api}/vault/recently-deleted`, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
        next: listing => {
          if (this.auth.token() !== token) return;
          this.items.set(Array.isArray(listing?.items) ? listing.items : []);
          if (Number.isInteger(listing?.retentionDays)) this.retentionDays.set(listing.retentionDays);
          this.loaded.set(true);
        },
        error: failure => {
          if (this.auth.token() !== token) return;
          this.error.set(this.failures.message(failure, 'load Recently deleted'));if (!this.loaded()) this.loadFailed.set(true);
        },
      });
  }

  recover(item: DeletedItem): void {
    const token = this.auth.token();if (!token || this.pending()) return;
    this.pending.set(true);this.error.set('');this.status.set('');
    this.http.post(`${this.api}/vault/recently-deleted/${item.id}/recover`, null, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.pending.set(false))).subscribe({
        next: () => { if (this.auth.token() !== token) return;this.status.set(`Recovered “${item.label}” to your Vault.`);this.load(); },
        error: (failure: HttpErrorResponse) => {
          if (this.auth.token() !== token) return;
          if (failure.status === 409 && failure.error?.code === 'VAULT_ITEM_DUPLICATE')
            this.error.set(`“${item.label}” can't be recovered because your Vault already has the same item. Delete one of them first.`);
          else this.error.set(this.failures.message(failure, 'recover this item'));
          this.load();
        },
      });
  }

  /** Asks for the count and the account password, then deletes these items for good; the server deletes all or none. */
  deleteForGood(ids: string[]): void {
    if (!this.auth.signedIn() || !ids.length || ids.length > PERMANENT_DELETE_LIMIT || this.dialog || this.pending()) return;
    this.error.set('');this.status.set('');const token = this.auth.token();
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const dialog = this.dialogs.open<VaultBatchDeleteDialogComponent, BatchDeleteData, BatchDeleteResult>(VaultBatchDeleteDialogComponent, {
      data: { ids, permanent: true }, width: '36rem', maxWidth: 'calc(100vw - 2rem)', maxHeight: 'calc(100dvh - 2rem)',
      ariaLabelledBy: 'batch-delete-title', autoFocus: 'first-header', restoreFocus: true,
      enterAnimationDuration: reduced ? 0 : 180, exitAnimationDuration: reduced ? 0 : 160,
    });
    this.dialog = dialog;
    dialog.afterClosed().pipe(takeUntilDestroyed(this.destroyRef)).subscribe(result => {
      if (this.dialog === dialog) this.dialog = undefined;
      if (this.destroyRef.destroyed || this.auth.token() !== token || !result) return;
      if ('stale' in result) this.error.set('Nothing was deleted because some items are no longer in Recently deleted.');
      else if ('uncertain' in result) this.error.set('Keynest could not confirm whether the items were deleted. The list was reloaded, so check it before trying again.');
      else this.status.set(result.deletedCount === 1 ? 'Deleted 1 item for good.' : `Deleted ${result.deletedCount} items for good.`);
      this.load();
    });
  }
}
