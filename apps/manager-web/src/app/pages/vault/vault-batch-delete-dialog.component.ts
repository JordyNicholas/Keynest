import { Component, DestroyRef, ElementRef, effect, inject, signal, viewChild } from '@angular/core';
import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { Subscription } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { SessionFailures } from '../session-failure';
import { InlineErrorComponent } from '../inline-error.component';

/**
 * What the Vault page learns when the dialog closes: how many items the server deleted, that the selection went stale
 * and nothing was deleted, or that the outcome is unknown and the Vault must be reread before the owner retries.
 */
export type BatchDeleteResult = { deletedCount: number } | { stale: true } | { uncertain: true };

/** {@code permanent}: the IDs are items in Recently deleted, to delete for good (ADR-0036 §3). */
export interface BatchDeleteData { ids: string[]; permanent?: boolean }

/** Every refusal the server documents, with the only status it is sent with; anything else leaves the outcome unknown. */
const REFUSALS: Readonly<Record<string, number>> = { DELETE_INVALID_REQUEST: 400, DELETE_REAUTH_FAILED: 403,
  DELETE_SELECTION_UNAVAILABLE: 404, DELETE_REQUEST_TOO_LARGE: 413, DELETE_LIMIT_EXCEEDED: 413, DELETE_FAILED: 503 };

/**
 * Deletes the selected items in one request (#468). The owner confirms by typing the item count and their account
 * password; the server deletes all of them or none.
 */
@Component({
  selector: 'kn-vault-batch-delete-dialog',
  imports: [MatDialogModule, MatButtonModule, InlineErrorComponent],
  templateUrl: './vault-batch-delete-dialog.component.html',
  styleUrls: ['../page-shared.css', './vault-batch-delete-dialog.component.css'],
})
export class VaultBatchDeleteDialogComponent {
  readonly dialog = inject<MatDialogRef<VaultBatchDeleteDialogComponent, BatchDeleteResult>>(MatDialogRef);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly destroyRef = inject(DestroyRef);
  private readonly session = this.auth.token();
  private readonly data = inject<BatchDeleteData>(MAT_DIALOG_DATA);
  readonly ids = Object.freeze([...this.data.ids]);
  /** ADR-0036 §3: deleting items in Recently deleted for good, rather than moving Vault items there. */
  readonly permanent = this.data.permanent === true;
  readonly busy = signal(false);
  readonly error = signal('');
  private request?: Subscription;
  private readonly account = viewChild<ElementRef<HTMLInputElement>>('account');
  private readonly count = viewChild<ElementRef<HTMLInputElement>>('count');

  constructor() {
    this.dialog.beforeClosed().pipe(takeUntilDestroyed()).subscribe(() => this.cancel());
    this.destroyRef.onDestroy(() => this.cancel());
    effect(() => { if (this.auth.token() !== this.session) { this.cancel();this.dialog.close(); } });
  }

  get label(): string { return this.ids.length === 1 ? '1 item' : `${this.ids.length} items`; }

  confirm(event: Event): void {
    event.preventDefault();
    const accountPassword = this.account()?.nativeElement.value ?? '';
    const typed = (this.count()?.nativeElement.value ?? '').trim();
    this.clearPassword();this.error.set('');
    if (this.busy() || !this.session || this.auth.token() !== this.session || !this.ids.length || this.ids.length > 500) return;
    if (typed !== String(this.ids.length)) { this.error.set(`Type ${this.ids.length} to confirm how many items to ${this.permanent ? 'delete for good' : 'delete'}.`);return; }
    if (!accountPassword || accountPassword.length > 32768) { this.error.set('Enter your account password to delete these items.');return; }
    this.busy.set(true);this.dialog.disableClose = true;
    const path = this.permanent ? '/vault/recently-deleted/delete-permanently' : '/vault/items/batch-delete';
    this.request = this.http.post<{ deletedCount: number }>(`${this.api}${path}`,
      { itemIds: [...this.ids], confirmCount: this.ids.length, accountPassword }, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
        next: result => {
          if (!this.current()) return;
          this.busy.set(false);this.dialog.disableClose = false;
          // The server deletes all or nothing, so any other count means the answer cannot be trusted.
          this.dialog.close(result?.deletedCount === this.ids.length ? { deletedCount: result.deletedCount } : { uncertain: true });
        },
        error: (response: HttpErrorResponse) => { if (this.current()) this.fail(response); },
      });
  }

  cancel(): void { this.request?.unsubscribe();this.request = undefined;this.busy.set(false);this.dialog.disableClose = false;this.clearPassword(); }

  private current(): boolean { return this.auth.token() === this.session && !this.destroyRef.destroyed; }
  private clearPassword(): void { const field = this.account();if (field) field.nativeElement.value = ''; }
  private fail(response: HttpErrorResponse): void {
    this.cancel();
    const status = response.status;
    if (status === 401) { this.auth.clearSession();this.dialog.close();return; }
    const stale = this.failures.stale(response);
    if (stale) { this.error.set(`${stale} Nothing was ${this.permanent ? 'deleted' : 'moved'}.`);return; }
    const code = response.error?.code;
    // A refusal is only trusted when the server documents its code with this status; the rate limiter sends a bare 429
    // before the request reaches the handler. A lost connection, a gateway error or an unknown code may come after the
    // delete committed, so the Vault is reread instead of telling the owner that nothing changed.
    const known = status === 429 || (typeof code === 'string' && Object.hasOwn(REFUSALS, code) && REFUSALS[code] === status);
    if (!known) { this.dialog.close({ uncertain: true });return; }
    if (status === 404) { this.dialog.close({ stale: true });return; }
    this.error.set(status === 403 ? `Account password verification failed. Nothing was ${this.permanent ? 'deleted' : 'moved'}.`
      : status === 413 ? `You can delete at most 500 items at once. Nothing was ${this.permanent ? 'deleted' : 'moved'}.`
      : status === 429 && code === 'RATE_LIMITED' ? `Too many wrong passwords. Nothing was ${this.permanent ? 'deleted' : 'moved'}. Wait a minute and try again.`
      : status === 429 || status === 503 ? `Deleting is busy or unavailable. Nothing was ${this.permanent ? 'deleted' : 'moved'}. Wait and try again.`
      : `The request could not be checked. Nothing was ${this.permanent ? 'deleted' : 'moved'}. Select the items again and try again.`);
  }
}
