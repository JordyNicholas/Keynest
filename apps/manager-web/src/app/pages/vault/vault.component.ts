import { DatePipe } from '@angular/common';
import { ChangeDetectorRef, Component, DestroyRef, effect, ElementRef, inject, OnDestroy, signal, viewChild } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { MatDialog, MatDialogRef } from '@angular/material/dialog';
import { VaultExportDialogComponent } from './vault-export-dialog.component';
import { BatchDeleteResult, VaultBatchDeleteDialogComponent } from './vault-batch-delete-dialog.component';
import { RestoreResult, VaultRestoreDialogComponent } from './vault-restore-dialog.component';
import { UnlockRevealsDialogComponent } from './unlock-reveals-dialog.component';
import { MatExpansionModule } from '@angular/material/expansion';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { finalize, Subscription } from 'rxjs';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { InlineErrorComponent } from '../inline-error.component';
import { SessionFailures } from '../session-failure';
import { confirmVaultChange } from '../confirm-vault-change';
import { IconComponent } from '../../ui/icon.component';
import { PaginationComponent } from '../../ui/pagination.component';
import { PreserveDisclosureSizeDirective } from '../../ui/preserve-disclosure-size.directive';
import { VaultItem } from './vault-item';
import { VaultItemDetailsComponent } from './vault-item-details.component';
import { SiteRulesLookup } from './site-rules';
import { RevealedGenerations } from './revealed-generations';
import { ExpiryCounts, ExpiryFilter, expiryFilters, expiryStatus, missingItemsMessage, SearchField, unavailableMessage, VaultOrder, VaultPage } from './vault-metadata';
import { CredentialKind, credentialKinds, kindOf, kindText } from './credential-kinds';

@Component({
  selector: 'kn-vault-page',
  imports: [InlineErrorComponent, DatePipe, RouterLink, FormsModule, MatButtonModule, MatExpansionModule, VaultItemDetailsComponent, IconComponent, PaginationComponent, PreserveDisclosureSizeDirective],
  templateUrl: './vault.component.html',
  styleUrls: ['../page-shared.css', './vault.component.css', './expiry-status.css', './vault-selection.css'],
})
export class VaultPageComponent implements OnDestroy {
  private readonly dialogs = inject(MatDialog);
  private exportDialog?: MatDialogRef<VaultExportDialogComponent>;
  private restoreDialog?: MatDialogRef<VaultRestoreDialogComponent, RestoreResult>;
  private deleteDialog?: MatDialogRef<VaultBatchDeleteDialogComponent, BatchDeleteResult>;
  readonly exportIds = signal<ReadonlySet<string>>(new Set());
  readonly selectionError = signal('');
  readonly restoreStatus = signal('');
  private readonly api = inject(API_BASE_URL);
  private readonly http = inject(HttpClient);
  private readonly destroyRef = inject(DestroyRef);
  private readonly changeDetector = inject(ChangeDetectorRef);
  readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly generations = inject(RevealedGenerations);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private pageRequest?: Subscription;
  private deleteRequest?: Subscription;
  private pageVersion = 0;
  private focusResults = false;
  private readonly resultsHeading = viewChild<ElementRef<HTMLElement>>('resultsHeading');
  private readonly selectionSummary = viewChild<ElementRef<HTMLElement>>('selectionSummary');
  private debounce?: ReturnType<typeof setTimeout>;
  private openRequestedItem = false;
  private readonly revealRequests = new Map<string, symbol>();
  private readonly revealSubscriptions = new Map<string, Subscription>();
  private readonly concealTimers = new Map<string, ReturnType<typeof setTimeout>>();
  private readonly countdownTimers = new Map<string, ReturnType<typeof setInterval>>();

  readonly filters = expiryFilters;
  readonly query = signal('');
  readonly field = signal<SearchField>('all');
  readonly expiry = signal<ExpiryFilter>('all');
  readonly order = signal<VaultOrder>('label');
  readonly size = signal(10);
  readonly page = signal(0);
  readonly totalPages = signal(0);
  readonly totalMatches = signal(0);
  readonly counts = signal<ExpiryCounts | null>(null);
  /** ADR-0025: saved items gone from the vault that its rollback record still holds; never hidden. */
  readonly missingMessage = signal('');
  /** ADR-0025 §3 browser check: a reveal came back older than this browser saw it. Stays on this page until dismissed. */
  readonly rollbackWarning = signal('');
  private rollbackItem: { id: string; generation: number | null } | null = null;
  readonly unavailableMessage = unavailableMessage;
  /** ADR-0031 §6: the kind filter; `all` sends no filter. */
  readonly kind = signal<CredentialKind | 'all'>('all');
  readonly kinds = credentialKinds;
  readonly kindText = kindText;
  readonly kindOf = kindOf;
  /** The generation each revealed list came back at, for marking a recovery code used (ADR-0031 §5). */
  readonly revealedGenerations = signal<Partial<Record<string, number | null>>>({});
  readonly asOf = signal<string | null>(null);
  readonly selectedItem = signal<string | null>(null);
  readonly expandedId = signal<string | null>(null);
  readonly items = signal<VaultItem[]>([]);
  readonly vaultLoaded = signal(false);
  readonly loading = signal(false);
  readonly loadFailure = signal('');
  readonly pending = signal(false);
  readonly error = signal('');
  readonly revealed = signal<Partial<Record<string, string>>>({});
  readonly revealingId = signal<string | null>(null);
  readonly remainingSeconds = signal<Partial<Record<string, number>>>({});
  readonly revealDurationSeconds = 15;
  /** ADR-0030 §4: each opened item's change-password link, looked up once per page load. */
  readonly changeLinks = signal<Partial<Record<string, string | null>>>({});
  private readonly linkRequests = new Map<string, Subscription>();

  constructor() {
    let session = this.auth.token();
    effect(() => {
      const token = this.auth.token();
      if (session !== token) {
        session = token;this.dismissRollback();this.exportIds.set(new Set());this.selectionError.set('');this.restoreStatus.set('');this.exportDialog?.close();this.restoreDialog?.close();this.deleteDialog?.close();this.cancelPage();this.deleteRequest?.unsubscribe();this.clearPage();this.query.set('');this.selectedItem.set(null);
        this.expiry.set('all');this.kind.set('all');this.page.set(0);this.loading.set(false);
        this.loadFailure.set(token ? 'Your session changed. Refresh to load this account’s Vault.' : 'Your session ended. Sign in to load your Vault.');
      }
    });
    let initialized = false;
    this.route.queryParamMap.pipe(takeUntilDestroyed(this.destroyRef)).subscribe(params => {
      const filter = this.filters.find(filter => filter.id === params.get('expiry'))?.id ?? 'all';
      const item = params.get('item');
      if (initialized && filter === this.expiry() && item === this.selectedItem()) return;
      initialized = true;
      // A selected item is shown whatever its kind, so a kind filter never hides it (ADR-0031).
      this.expiry.set(filter);this.selectedItem.set(item);this.query.set('');this.page.set(0);if (item) this.kind.set('all');
      if (item && !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(item)) {
        this.cancelPage();this.clearPage();this.loading.set(false);this.loadFailure.set('This selected-item link is invalid. Clear the selection to browse your Vault.');return;
      }
      this.openRequestedItem = !!item;this.refreshVault();
    });
  }

  selectForExport(id: string, checked: boolean): void {
    if (!this.auth.signedIn() || !this.items().some(item => item.id === id)) return;
    const ids = new Set(this.exportIds());this.selectionError.set('');
    if (checked && ids.size >= 500 && !ids.has(id)) { this.selectionError.set('Select at most 500 items at once.');return; }
    if (checked) ids.add(id);else ids.delete(id);
    this.exportIds.set(ids);
  }

  clearExportSelection(): void { this.exportIds.set(new Set());this.selectionError.set(''); }

  /** Clears the selection from the bar, renders the updated summary, then moves focus to it, since the bar's buttons disappear. */
  clearSelection(): void { this.clearExportSelection();this.changeDetector.detectChanges();this.selectionSummary()?.nativeElement.focus(); }

  openExport(): void {
    if (!this.auth.signedIn() || this.exportDialog || this.restoreDialog || this.deleteDialog) return;
    this.concealAll();
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const dialog = this.dialogs.open(VaultExportDialogComponent, {
      data: { ids: [...this.exportIds()] }, width: '40rem', maxWidth: 'calc(100vw - 2rem)', maxHeight: 'calc(100dvh - 2rem)',
      ariaLabelledBy: 'export-title', autoFocus: 'first-heading', restoreFocus: true,
      enterAnimationDuration: reduced ? 0 : 180, exitAnimationDuration: reduced ? 0 : 160,
    });
    this.exportDialog = dialog;
    dialog.afterClosed().pipe(takeUntilDestroyed(this.destroyRef)).subscribe(() => { if (this.exportDialog === dialog) this.exportDialog = undefined; });
  }

  /** Opens the count and password confirmation for deleting every selected item; the server deletes all or none. */
  openBatchDelete(): void {
    const ids = [...this.exportIds()];
    if (!this.auth.signedIn() || !ids.length || ids.length > 500 || this.deleteDialog || this.exportDialog || this.restoreDialog || this.pending()) return;
    this.concealAll();this.restoreStatus.set('');this.selectionError.set('');const token = this.auth.token();
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const dialog = this.dialogs.open<VaultBatchDeleteDialogComponent, { ids: string[] }, BatchDeleteResult>(VaultBatchDeleteDialogComponent, {
      data: { ids }, width: '36rem', maxWidth: 'calc(100vw - 2rem)', maxHeight: 'calc(100dvh - 2rem)',
      ariaLabelledBy: 'batch-delete-title', autoFocus: 'first-header', restoreFocus: true,
      enterAnimationDuration: reduced ? 0 : 180, exitAnimationDuration: reduced ? 0 : 160,
    });
    this.deleteDialog = dialog;
    dialog.afterClosed().pipe(takeUntilDestroyed(this.destroyRef)).subscribe(result => {
      if (this.deleteDialog === dialog) this.deleteDialog = undefined;
      // A confirmed delete drops the items from the browser check even if the session changed meanwhile.
      if (result && 'deletedCount' in result) this.generations.forget(ids);
      if (this.destroyRef.destroyed || this.auth.token() !== token || !result) return;
      if ('stale' in result) {
        this.clearExportSelection();
        this.selectionError.set('Nothing was moved because some selected items are no longer in your Vault. Select the items again.');
      } else if ('uncertain' in result) {
        this.clearExportSelection();if (ids.includes(this.selectedItem() ?? '')) this.clearSelectedItem();
        this.selectionError.set('Keynest could not confirm whether the items were moved to Recently deleted. Your Vault was reloaded, so check it before trying again.');
      } else {
        const deleted = result.deletedCount;
        this.clearExportSelection();if (ids.includes(this.selectedItem() ?? '')) this.clearSelectedItem();
        this.restoreStatus.set(deleted === 1 ? 'Moved 1 item to Recently deleted.' : `Moved ${deleted} items to Recently deleted.`);
      }
      this.refreshVault();this.changeDetector.detectChanges();this.selectionSummary()?.nativeElement.focus();
    });
  }

  openRestore(): void {
    if (!this.auth.signedIn() || this.restoreDialog || this.exportDialog || this.deleteDialog || this.pending()) return;
    this.concealAll();this.restoreStatus.set('');const token = this.auth.token();
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const dialog = this.dialogs.open<VaultRestoreDialogComponent, undefined, RestoreResult>(VaultRestoreDialogComponent, {
      width: '40rem', maxWidth: 'calc(100vw - 2rem)', maxHeight: 'calc(100dvh - 2rem)',
      ariaLabelledBy: 'restore-title', autoFocus: 'first-heading', restoreFocus: true,
      enterAnimationDuration: reduced ? 0 : 180, exitAnimationDuration: reduced ? 0 : 160,
    });
    this.restoreDialog = dialog;
    dialog.afterClosed().pipe(takeUntilDestroyed(this.destroyRef)).subscribe(result => {
      if (this.restoreDialog === dialog) this.restoreDialog = undefined;
      if (!this.destroyRef.destroyed && this.auth.token() === token && result?.receivingPolicyUnchanged === true
        && Number.isInteger(result.restoredCount) && result.restoredCount >= 0 && result.restoredCount <= 500 && Number.isInteger(result.skippedCount) && result.skippedCount >= 0
        && Number.isInteger(result.updatedCount) && result.updatedCount >= 0 && result.restoredCount + result.updatedCount + result.skippedCount > 0 && result.restoredCount + result.updatedCount + result.skippedCount <= 500) {
        this.restoreStatus.set(`Added ${result.restoredCount} item(s); updated ${result.updatedCount}; ignored ${result.skippedCount}. Your current filters still apply.`);this.refreshVault();
      }
    });
  }

  expiryStatus(expiresAt: VaultItem['expiresAt']) {
    return expiryStatus(expiresAt, this.asOf() ? Date.parse(this.asOf()!) : Date.now());
  }

  displayHost(url: string | undefined): string {
    if (!url) return '';
    try { return new URL(url).hostname || url; } catch { return url; }
  }

  search(value: string): void {
    this.query.set(value.slice(0, 200));this.page.set(0);this.clearSelectedItem();
    this.cancelPage();this.clearPage();this.loading.set(true);
    this.debounce = setTimeout(() => this.refreshVault(), 250);
  }

  clearSearch(input: HTMLElement): void {
    this.query.set('');this.page.set(0);this.clearSelectedItem();this.refreshVault();input.focus();
  }

  setField(value: string): void {
    this.field.set(['label', 'url', 'username'].includes(value) ? value as SearchField : 'all');this.page.set(0);this.refreshVault();
  }

  setKind(value: string): void {
    this.kind.set(credentialKinds.includes(value as CredentialKind) ? value as CredentialKind : 'all');this.page.set(0);this.clearSelectedItem();this.refreshVault();
  }

  setOrder(value: string): void { this.order.set(value === 'expiry' ? 'expiry' : 'label');this.page.set(0);this.refreshVault(); }
  setSize(value: number): void { this.size.set([10, 25, 30, 50].includes(value) ? value : 10);this.page.set(0);this.refreshVault(); }
  goToPage(value: number): void {
    if (this.loading() || this.pending() || !Number.isInteger(value) || this.totalPages() < 1) return;
    const target = Math.min(Math.max(0, value), Math.min(100_000, this.totalPages() - 1));
    if (target === this.page()) return;
    this.focusResults = true;this.page.set(target);this.refreshVault();
  }

  setExpiry(value: ExpiryFilter): void {
    this.expiry.set(value);this.page.set(0);this.clearSelectedItem();this.syncRoute();this.refreshVault();
  }

  clearFilters(): void {
    this.query.set('');this.field.set('all');this.expiry.set('all');this.kind.set('all');this.selectedItem.set(null);this.page.set(0);
    this.syncRoute();this.refreshVault();
  }

  refreshVault(): void {
    this.cancelPage();this.clearPage();this.loadFailure.set('');
    const token = this.auth.token();
    if (!token) { this.loading.set(false);this.loadFailure.set('Sign in to load your Vault.');return; }
    const version = this.pageVersion;
    const expand = this.openRequestedItem;this.openRequestedItem = false;
    this.loading.set(true);
    this.pageRequest = this.http.post<VaultPage>(`${this.api}/vault/items/search`, {
      page: this.page(), size: this.size(), query: this.query(), field: this.field(), expiry: this.expiry(), sort: this.order(), itemId: this.selectedItem(),
      ...(this.kind() === 'all' ? {} : { kind: this.kind() }),
    }, { headers: this.auth.authHeaders() }).pipe(takeUntilDestroyed(this.destroyRef), finalize(() => {
      if (version === this.pageVersion) this.loading.set(false);
    })).subscribe({
      next: body => {
        if (version !== this.pageVersion || this.auth.token() !== token) return;
        this.items.set(body.items);this.counts.set(body.counts);this.missingMessage.set(missingItemsMessage(body.missingItems));this.asOf.set(body.asOf);this.totalMatches.set(body.totalMatches);
        this.page.set(body.page);this.totalPages.set(body.totalPages);this.vaultLoaded.set(true);this.error.set('');
        if (this.focusResults) { this.focusResults = false;this.resultsHeading()?.nativeElement.focus(); }
        if (expand && body.items.some(item => item.id === this.selectedItem() && !item.unavailable)) this.expandedId.set(this.selectedItem());
      },
      error: failure => {
        if (version !== this.pageVersion || this.auth.token() !== token) return;
        this.focusResults = false;
        this.loadFailure.set(this.failures.message(failure, 'load Vault'));this.error.set(this.loadFailure());
      },
    });
  }

  /** Looks up the opened item's change-password link; a failed lookup only leaves the link out. */
  openItem(id: string): void {
    this.expandedId.set(id);
    const item = this.items().find(candidate => candidate.id === id);
    // Change-password links are for logins only (ADR-0031 §6).
    if (!item?.url || item.unavailable || kindOf(item.kind) !== 'login' || id in this.changeLinks() || this.linkRequests.has(id) || !this.auth.token()) return;
    const request = this.http.post<SiteRulesLookup>(`${this.api}/vault/site-rules`, { url: item.url }, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.linkRequests.delete(id)))
      .subscribe({
        next: lookup => this.changeLinks.update(links => ({ ...links, [id]: lookup.changePasswordUrl })),
        error: () => undefined,
      });
    if (!request.closed) this.linkRequests.set(id, request);
  }

  closeItem(id: string): void {
    this.conceal(id);if (this.expandedId() === id) this.expandedId.set(null);
  }

  reveal(id: string): void {
    const token = this.auth.token();
    if (!token || this.expandedId() !== id || !this.items().some(item => item.id === id) || this.revealRequests.has(id)) return;
    const request = Symbol();this.revealRequests.set(id, request);this.revealingId.set(id);
    const subscription = this.http.post<{ password: string; generation?: number | null }>(`${this.api}/vault/items/${id}/reveal`, {}, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => {
        if (this.revealRequests.get(id) === request) {
          this.revealRequests.delete(id);this.revealSubscriptions.delete(id);
          if (this.revealingId() === id) this.revealingId.set(null);
        }
      })).subscribe({
        next: body => {
          if (this.revealRequests.get(id) !== request || this.auth.token() !== token || this.expandedId() !== id) return;
          this.conceal(id);this.revealed.update(current => ({ ...current, [id]: body.password }));
          this.revealedGenerations.update(current => ({ ...current, [id]: typeof body.generation === 'number' ? body.generation : null }));
          const deadline = Date.now() + this.revealDurationSeconds * 1000;
          this.remainingSeconds.update(current => ({ ...current, [id]: this.revealDurationSeconds }));
          this.countdownTimers.set(id, setInterval(() => {
            const remaining = Math.max(0, Math.ceil((deadline - Date.now()) / 1000));
            if (!remaining) this.conceal(id);else this.remainingSeconds.update(current => ({ ...current, [id]: remaining }));
          }, 1000));
          this.concealTimers.set(id, setTimeout(() => this.conceal(id), this.revealDurationSeconds * 1000));this.error.set('');
          if (this.generations.check(id, body.generation) === 'older') {
            this.rollbackItem = { id, generation: typeof body.generation === 'number' ? body.generation : null };
            this.rollbackWarning.set(rollbackMessage(this.items().find(item => item.id === id)?.label));
          }
        },
        error: failure => {
          if (this.revealRequests.get(id) !== request || this.auth.token() !== token) return;
          // ADR-0033 §2: this session used its reveals; the owner confirms the password, then the reveal runs again.
          if (failure?.status === 403 && failure.error?.error === 'reveal_unlock_required' && this.auth.browserCookie) { this.askToUnlock(id, token);return; }
          this.error.set(this.failures.message(failure, 'reveal this password'));
        },
      });
    this.revealSubscriptions.set(id, subscription);
  }

  private unlockDialog?: MatDialogRef<UnlockRevealsDialogComponent, boolean>;

  private askToUnlock(id: string, token: string | null): void {
    if (this.unlockDialog) return;
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const dialog = this.dialogs.open(UnlockRevealsDialogComponent, {
      width: '32rem', maxWidth: 'calc(100vw - 2rem)', ariaLabelledBy: 'unlock-reveals-title', restoreFocus: true,
      enterAnimationDuration: reduced ? 0 : 180, exitAnimationDuration: reduced ? 0 : 160,
    });
    this.unlockDialog = dialog;
    dialog.afterClosed().pipe(takeUntilDestroyed(this.destroyRef)).subscribe(confirmed => {
      if (this.unlockDialog === dialog) this.unlockDialog = undefined;
      if (confirmed === true && !this.destroyRef.destroyed && this.auth.token() === token && this.expandedId() === id) this.reveal(id);
    });
  }

  /** Hides the browser check's warning; the record keeps the higher version, so the next reveal warns again. */
  dismissRollback(): void { this.rollbackItem = null;this.rollbackWarning.set(''); }

  /** The owner checked the older version and keeps it (for example after restoring a database backup). */
  acceptRollback(): void {
    if (this.rollbackItem) this.generations.accept(this.rollbackItem.id, this.rollbackItem.generation);
    this.dismissRollback();
  }

  conceal(id: string): void {
    this.revealRequests.delete(id);this.revealSubscriptions.get(id)?.unsubscribe();this.revealSubscriptions.delete(id);
    if (this.revealingId() === id) this.revealingId.set(null);
    clearInterval(this.countdownTimers.get(id));this.countdownTimers.delete(id);
    clearTimeout(this.concealTimers.get(id));this.concealTimers.delete(id);
    this.remainingSeconds.update(current => { const next = { ...current };delete next[id];return next; });
    this.revealed.update(current => { const next = { ...current };delete next[id];return next; });
    this.revealedGenerations.update(current => { const next = { ...current };delete next[id];return next; });
  }

  /**
   * ADR-0031 §5: removes one recovery code, named by its position in the list as revealed and that reveal's generation.
   * The list is concealed first; a list that changed since the reveal is refused, so the owner reveals it again.
   */
  useRecoveryCode(id: string, index: number): void {
    const generation = this.revealedGenerations()[id];
    const token = this.auth.token();
    if (this.pending() || !token || typeof generation !== 'number' || !Number.isInteger(index) || index < 0 || !confirmVaultChange('use-code')) return;
    this.pending.set(true);this.error.set('');this.restoreStatus.set('');this.conceal(id);
    this.deleteRequest = this.http.post<VaultItem>(`${this.api}/vault/items/${id}/recovery-codes/use`, { index, generation }, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.pending.set(false))).subscribe({
        next: item => {
          if (this.auth.token() !== token) return;
          this.items.update(items => items.map(current => current.id === id ? { ...current, ...item } : current));
          const left = item.codesLeft;
          this.restoreStatus.set(typeof left === 'number' ? `Marked the code used. ${left === 1 ? '1 code is' : `${left} codes are`} left.` : 'Marked the code used.');
        },
        error: failure => {
          if (this.auth.token() !== token) return;
          if (failure.status === 409 && failure.error?.code === 'VAULT_ITEM_CHANGED') this.error.set('The list changed since you revealed it, so nothing was marked. Reveal it again and choose the code.');
          else this.error.set(this.failures.message(failure, 'mark this code used'));
        },
      });
  }

  remove(id: string): void {
    if (this.pending() || !confirmVaultChange('delete')) return;
    const token = this.auth.token();if (!token) return;
    this.pending.set(true);this.error.set('');this.conceal(id);
    this.deleteRequest = this.http.delete(`${this.api}/vault/items/${id}`, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.pending.set(false))).subscribe({
        next: () => { this.generations.forget([id]);if (this.auth.token() === token) this.refreshVault(); },
        error: failure => { if (this.auth.token() === token) this.error.set(this.failures.message(failure, 'delete this item')); },
      });
  }

  ngOnDestroy(): void { this.unlockDialog?.close();this.exportDialog?.close();this.restoreDialog?.close();this.deleteDialog?.close();this.exportIds.set(new Set());this.cancelPage();this.deleteRequest?.unsubscribe();this.concealAll(); }

  private syncRoute(): void {
    void this.router.navigate([], { relativeTo: this.route, queryParams: { expiry: this.expiry() === 'all' ? null : this.expiry(), item: this.selectedItem() }, queryParamsHandling: 'merge', replaceUrl: true });
  }
  private clearSelectedItem(): void { if (this.selectedItem()) { this.selectedItem.set(null);this.syncRoute(); } }
  private cancelPage(): void { clearTimeout(this.debounce);++this.pageVersion;this.pageRequest?.unsubscribe(); }
  private clearPage(): void {
    this.concealAll();this.expandedId.set(null);this.items.set([]);
    for (const request of this.linkRequests.values()) request.unsubscribe();
    this.linkRequests.clear();this.changeLinks.set({});this.counts.set(null);this.asOf.set(null);
    this.totalMatches.set(0);this.missingMessage.set('');this.totalPages.set(0);this.vaultLoaded.set(false);this.loadFailure.set('');this.error.set('');
  }
  private concealAll(): void {
    for (const id of new Set([...this.revealRequests.keys(), ...this.concealTimers.keys(), ...Object.keys(this.revealed())])) this.conceal(id);
    this.remainingSeconds.set({});this.revealed.set({});
  }
}

/** The browser check's warning (ADR-0025 §3): plain words, the item's label only, never the password. */
export function rollbackMessage(label: string | undefined): string {
  const item = label ? `“${label}”` : 'This item';
  return `${item} came back older than the version this browser revealed before. Keynest’s server data may have been rolled back, so don’t rely on this password. Ask whoever runs your Keynest server to check it before you change anything.`;
}
