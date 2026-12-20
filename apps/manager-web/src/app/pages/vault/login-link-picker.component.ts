import { HttpClient } from '@angular/common/http';
import { Component, computed, DestroyRef, inject, input, model, signal } from '@angular/core';
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop';
import { FormsModule } from '@angular/forms';
import { catchError, debounceTime, distinctUntilChanged, map, of, switchMap } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { VaultPage } from './vault-metadata';

type LoginChoice = { id: string; label: string; host: string };

/**
 * The optional For link of an authenticator key or recovery codes (ADR-0031 §3): picks one of the owner's login items
 * by label. Only labels and websites are fetched, through the metadata search; nothing is opened.
 */
@Component({
  selector: 'kn-login-link-picker',
  imports: [FormsModule],
  template: `
    <label>Search your logins
      <input type="search" name="for-item-search" autocomplete="off" maxlength="200" [ngModel]="query()" (ngModelChange)="query.set($event)"
             [ngModelOptions]="{standalone: true}" [disabled]="disabled()" placeholder="Label of the login" />
    </label>
    <label>For (optional)
      <select name="for-item" [ngModel]="value() ?? ''" (ngModelChange)="value.set($event || null)" [ngModelOptions]="{standalone: true}" [disabled]="disabled()">
        <option value="">Not linked to a login</option>
        @if (keptChoice(); as kept) { <option [value]="kept">The login it is linked to now</option> }
        @for (choice of choices(); track choice.id) {
          <option [value]="choice.id">{{ choice.label }}{{ choice.host ? ' (' + choice.host + ')' : '' }}</option>
        }
      </select>
    </label>
    @if (failed()) { <p role="status">Could not load your logins. You can save without a link and add it later.</p> }
    <p>The link only shows them side by side in your Vault. It opens nothing and shares no password.</p>
  `,
})
export class LoginLinkPickerComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly destroyRef = inject(DestroyRef);
  /** The linked login's ID, or null for no link. */
  readonly value = model<string | null>(null);
  readonly disabled = input(false);
  readonly query = signal('');
  readonly choices = signal<LoginChoice[]>([]);
  readonly failed = signal(false);
  /** A link that is not among the loaded choices, kept so an edit does not drop it unasked. */
  readonly keptChoice = computed(() => {
    const value = this.value();
    return value && !this.choices().some((choice) => choice.id === value) ? value : null;
  });

  constructor() {
    toObservable(this.query).pipe(
      map((query) => query.trim()),
      debounceTime(250),
      distinctUntilChanged(),
      switchMap((query) => {
        this.failed.set(false);
        if (!this.auth.token()) return of([] as LoginChoice[]);
        return this.http.post<VaultPage>(`${this.apiBaseUrl}/vault/items/search`,
          { page: 0, size: 50, query, field: 'label', sort: 'label', kind: 'login' }, { headers: this.auth.authHeaders() })
          .pipe(
            map((page) => page.items.filter((item) => !item.unavailable)
              .map((item) => ({ id: item.id, label: item.label, host: hostOf(item.url) }))),
            catchError(() => {
              this.failed.set(true);
              return of([] as LoginChoice[]);
            }),
          );
      }),
      takeUntilDestroyed(this.destroyRef),
    ).subscribe((choices) => this.choices.set(choices));
  }
}

function hostOf(url: string | undefined): string {
  if (!url) return '';
  try { return new URL(url).hostname || url; } catch { return url; }
}
