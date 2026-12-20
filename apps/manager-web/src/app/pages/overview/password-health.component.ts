import { Component, DestroyRef, effect, inject, OnDestroy, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { RouterLink } from '@angular/router';
import { ChangePasswordLinkComponent } from '../vault/change-password-link.component';
import { Subscription } from 'rxjs';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { httpErrorMessage } from '../http-error-message';
import { passwordViolationMessages } from '../password-violation-messages';
import { ITEM_KIND_MISMATCH, ITEM_UNAVAILABLE } from '../vault/vault-metadata';
import { healthErrorMessage, HealthUnchecked, VaultHealthReport } from './password-health';

/**
 * ADR-0028 §5: the Overview's Password health card. The check runs only when the owner asks; its result lives in this
 * component's memory and is dropped on sign-out, a session change and navigation away, like a revealed password.
 */
@Component({
  selector: 'kn-password-health',
  imports: [ChangePasswordLinkComponent, DatePipe, MatButtonModule, RouterLink],
  templateUrl: './password-health.component.html',
  styleUrls: ['./overview.component.css', './password-health.component.css'],
})
export class PasswordHealthComponent implements OnDestroy {
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly destroyRef = inject(DestroyRef);
  private readonly auth = inject(AuthService);
  private request?: Subscription;
  private version = 0;
  readonly report = signal<VaultHealthReport | null>(null);
  readonly checking = signal(false);
  readonly error = signal('');
  readonly itemUnavailable = ITEM_UNAVAILABLE;

  constructor() {
    let session = this.auth.token();
    effect(() => {
      const token = this.auth.token();
      if (session !== token) { session = token;this.clear(); }
    });
  }

  check(): void {
    this.clear();
    const token = this.auth.token();
    if (!token) { this.error.set('Sign in to check your passwords.');return; }
    const version = this.version;this.checking.set(true);
    this.request = this.http.post<VaultHealthReport>(`${this.api}/vault/health`, {}, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
        next: body => {
          if (version !== this.version || this.auth.token() !== token) return;
          this.checking.set(false);this.report.set(body);
        },
        error: ({ status, error }) => {
          if (version !== this.version || this.auth.token() !== token) return;
          this.checking.set(false);
          const code = error && typeof error === 'object' ? (error as { code?: unknown }).code : undefined;
          this.error.set(healthErrorMessage(status, code) || httpErrorMessage(status, 'check your passwords'));
          if (status === 401) this.auth.clearSession();
        },
      });
  }

  violations(codes: string[]): string {
    return passwordViolationMessages(codes).join(' ') || 'It does not meet your current password rules.';
  }

  /** IDEA-007: the policy in force when the item was saved, beside the verdict, only where it differs from today's. */
  savedUnder(savedUnderPolicyId: string | null, checkedAgainstPolicyId: string, accountPolicyId = checkedAgainstPolicyId): string {
    if (!savedUnderPolicyId || savedUnderPolicyId === checkedAgainstPolicyId) return '';
    if (savedUnderPolicyId === accountPolicyId) return 'Saved under your current account rules.';
    if (savedUnderPolicyId === 'keynest.default.v1') return 'Saved under the Keynest built-in policy.';
    if (savedUnderPolicyId.startsWith('keynest.account.')) return 'Saved under an earlier custom account policy.';
    if (savedUnderPolicyId.startsWith('keynest.site.')) return 'Saved under the site’s published rules.';
    if (savedUnderPolicyId.startsWith('keynest.kind.')) return 'Saved under the rules for its kind.';
    if (savedUnderPolicyId.startsWith('keynest.page.')) return 'Saved under the website’s rules you confirmed for it.';
    return 'Saved under an earlier policy.';
  }

  /** ADR-0030 §3: say when a listed site's own rules, not the account rules, were used for this item. */
  checkedAgainst(checkedAgainstPolicyId: string | undefined, accountPolicyId: string): string {
    if (!checkedAgainstPolicyId || checkedAgainstPolicyId === accountPolicyId) return '';
    if (checkedAgainstPolicyId.startsWith('keynest.kind.')) return 'Checked against the rules for its kind of item.';
    if (checkedAgainstPolicyId.startsWith('keynest.page.')) return 'Checked against the website’s rules you confirmed for it.';
    return checkedAgainstPolicyId.startsWith('keynest.site.') ? 'Checked against the rules the site publishes.' : '';
  }

  uncheckedText(item: HealthUnchecked): string {
    if (item.reason === 'VAULT_ITEM_KIND_MISMATCH') return ITEM_KIND_MISMATCH;
    return item.reason === 'VAULT_ITEM_UNAVAILABLE' ? this.itemUnavailable
      : 'Keynest could not open this item to check it. Ask whoever runs Keynest to check the vault.';
  }

  ngOnDestroy(): void { this.clear(); }

  private clear(): void {
    ++this.version;this.request?.unsubscribe();this.request = undefined;
    this.report.set(null);this.checking.set(false);this.error.set('');
  }
}
