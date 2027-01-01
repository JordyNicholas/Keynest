import { InlineErrorComponent } from '../inline-error.component';
import { Component, computed, DestroyRef, inject, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router } from '@angular/router';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { RequestVerificationDialogComponent } from './request-verification-dialog.component';
import { ChangePasswordDialogComponent } from './change-password-dialog.component';
import { SignOutDevicesDialogComponent } from './sign-out-devices-dialog.component';
import { MatButtonModule } from '@angular/material/button';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { PreserveDisclosureSizeDirective } from '../../ui/preserve-disclosure-size.directive';
import { ConnectedAgentsComponent } from '../agents/connected-agents.component';
import { SavedAiKeysComponent } from '../ai-keys/saved-ai-keys.component';
import { RunTokensComponent } from '../run-tokens/run-tokens.component';
import { PolicyExplanationComponent } from '../policy-explanation/policy-explanation.component';
import { PasswordPolicySettingsComponent } from './password-policy-settings.component';
import { TwoStepSignInComponent } from './two-step-sign-in.component';

import { ApiHealthPageComponent } from '../tools/api-health.component';

import { logoutSession } from '../../auth/logout-session';
import { BROWSER_SIGN_OUT_UNCERTAIN, BrowserSessionService } from '../../auth/browser-session.service';
import { RecentActivityComponent } from './recent-activity.component';
@Component({
  selector: 'kn-account-page',
  imports: [InlineErrorComponent, MatButtonModule, MatDialogModule, PreserveDisclosureSizeDirective, PolicyExplanationComponent, SavedAiKeysComponent, RunTokensComponent, ConnectedAgentsComponent, PasswordPolicySettingsComponent, TwoStepSignInComponent, ApiHealthPageComponent, RecentActivityComponent],
  templateUrl: './account.component.html',
  styleUrls: ['../page-shared.css', './account.component.css'],
})
export class AccountPageComponent {
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly http = inject(HttpClient);
  private readonly dialogs = inject(MatDialog);
  private readonly router = inject(Router);
  private readonly destroyRef = inject(DestroyRef);
  readonly auth = inject(AuthService);
  private readonly browserSessions = inject(BrowserSessionService);

  private readonly route = inject(ActivatedRoute);
  /** Browser-cookie builds (#413): the mailbox state comes from the session presentation, not /auth/me. */
  readonly browserCookie = this.auth.browserCookie;
  readonly policyOpen = signal(false);
  readonly activityOpen = signal(false);
  readonly savedKeysOpen = signal(false);
  readonly runTokensOpen = signal(false);
  readonly healthOpen = signal(false);
  readonly error = signal('');
  readonly loggingOut = signal(false);
  private readonly verificationSession = this.auth.token();
  readonly emailVerified = signal<boolean | null>(null);
  readonly verificationPending = computed(() => this.auth.token() === this.verificationSession
    && (this.browserCookie ? this.auth.emailVerified() : this.emailVerified()) === false);
  readonly aiSetupRequested = this.route.snapshot.queryParamMap.get('ai') === 'policy-explanation';
  readonly aiSetupOpen = signal(this.aiSetupRequested);

  constructor() {
    this.route.fragment.pipe(takeUntilDestroyed(this.destroyRef)).subscribe(fragment => {
      if (fragment === 'diagnostics-heading') this.healthOpen.set(true);
    });
    const token = this.auth.token();
    // /auth routes refuse browser cookies; the cookie session already supplied the identity shown here.
    if (!token || this.browserCookie) return;
    this.http.post<{ email: string; emailVerified?: boolean }>(`${this.apiBaseUrl}/auth/me`, {}, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ email, emailVerified }) => {
          if (this.auth.token() === token) {
            this.auth.email.set(email);
            this.emailVerified.set(typeof emailVerified === 'boolean' ? emailVerified : null);
          }
        },
        error: (response) => {
          if (this.auth.token() !== token) return;
          if (response.status === 401) {
            this.auth.clearSession();
            void this.router.navigateByUrl('/', { replaceUrl: true });
          } else {
            this.error.set('Could not verify account details.');
          }
        },
      });
  }

  changePassword(): void {
    if (!this.auth.signedIn() || this.loggingOut() || this.dialogs.getDialogById('change-password')) return;
    this.dialogs.open(ChangePasswordDialogComponent, {
      id: 'change-password', width: 'min(36rem, 94vw)', maxWidth: '94vw',
      ariaLabelledBy: 'change-password-title', autoFocus: 'first-tabbable', restoreFocus: true,
    });
  }

  signOutDevices(): void {
    if (!this.auth.signedIn() || this.loggingOut() || this.dialogs.getDialogById('sign-out-devices')) return;
    this.dialogs.open(SignOutDevicesDialogComponent, {
      id: 'sign-out-devices', width: 'min(36rem, 94vw)', maxWidth: '94vw',
      ariaLabelledBy: 'sign-out-devices-title', autoFocus: 'first-tabbable', restoreFocus: true,
    });
  }

  requestVerification(): void {
    if (this.loggingOut() || !this.verificationPending() || this.dialogs.getDialogById('request-email-verification')) return;
    this.dialogs.open(RequestVerificationDialogComponent, {
      id: 'request-email-verification', width: '32rem', maxWidth: 'calc(100vw - 2rem)', ariaLabel: 'Verify your email', autoFocus: 'first-tabbable', restoreFocus: true,
    });
  }

  logout(): void {
    if (this.loggingOut()) return;
    this.loggingOut.set(true);
    logoutSession(this.http, this.apiBaseUrl, this.auth, this.browserSessions).subscribe(() => {
      if (this.destroyRef.destroyed) return;
      this.loggingOut.set(false);
      if (!this.auth.signedIn()) {
        this.aiSetupOpen.set(false);this.savedKeysOpen.set(false);this.runTokensOpen.set(false);this.error.set('');void this.router.navigateByUrl('/');
      } else if (this.browserCookie) {
        this.error.set(BROWSER_SIGN_OUT_UNCERTAIN);
      }
    });
  }
}
