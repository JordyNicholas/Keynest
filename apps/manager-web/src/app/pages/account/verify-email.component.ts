import { Component, DestroyRef, ElementRef, HostListener, NgZone, effect, inject, signal, untracked, viewChild } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { RouterLink } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { Subscription, timeout } from 'rxjs';
import { anonymousRequest } from '../../auth/anonymous-request';
import { AuthService } from '../../auth/auth.service';
import { onVerificationLink, takeVerificationLink } from '../../auth/verification-fragment';
import { API_BASE_URL } from '../../injectionTokens';
import { InlineErrorComponent } from '../inline-error.component';

const ACTIVATION_UNCERTAIN = 'Activation may have completed. Try ordinary sign-in with your chosen password before requesting another link. It will not be retried automatically.';

@Component({
  selector: 'kn-verify-email',
  imports: [RouterLink, MatButtonModule, InlineErrorComponent],
  templateUrl: './verify-email.component.html',
  styleUrls: ['../page-shared.css', './verify-email.component.css'],
})
export class VerifyEmailComponent {
  readonly auth = inject(AuthService);
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  /** The session this page's link was opened in; a browser session can end or change in another tab. */
  private session = '';
  private readonly next = viewChild<ElementRef<HTMLInputElement>>('next');
  private readonly confirmation = viewChild<ElementRef<HTMLInputElement>>('confirmation');
  private request?: Subscription;
  private token = '';
  private attempt = 0;
  private expiry?: ReturnType<typeof setTimeout>;
  readonly purpose = signal<'NEW_ACCOUNT' | 'EXISTING_OWNER' | null>(null);
  readonly available = signal(false);
  readonly busy = signal(false);
  readonly visible = signal(false);
  readonly error = signal('');
  readonly notice = signal('Open a verification link from your mailbox. Links can expire or be replaced; request another link if needed.');

  constructor() {
    this.acceptLink();
    const zone = inject(NgZone);
    const unsubscribe = onVerificationLink(() => zone.run(() => this.acceptLink()));
    effect(() => {
      if (this.auth.token() === this.session) return;
      untracked(() => {
        // Without a held link there is nothing to drop, and the outcome already shown stays true.
        if (!this.token) return;
        this.discard(this.purpose() === 'EXISTING_OWNER' ? 'Your session changed. Request a new verification link from the current session.'
          : this.busy() ? ACTIVATION_UNCERTAIN
          : 'The sign-in in this browser changed. Open the link from your mailbox again to activate the account.');
      });
    });
    inject(DestroyRef).onDestroy(() => { unsubscribe();this.discard(); });
  }

  private acceptLink(): void {
    this.discard();this.session = this.auth.token();this.purpose.set(null);this.error.set('');
    this.notice.set('Open a verification link from your mailbox. Links can expire or be replaced; request another link if needed.');
    const link = takeVerificationLink();
    if (link) {
      this.purpose.set(link.purpose);
      if (link.purpose === 'EXISTING_OWNER' && !this.session && this.auth.browserCookie) {
        // #413 slice 8b: the proof is bound to the browser session that requested it, which every tab shares.
        this.notice.set('Sign in to Keynest in this browser with the session that requested this link, then open the link again. If that session is gone, request a new link from Account settings.');
      } else if (link.purpose === 'EXISTING_OWNER' && !this.session) {
        this.notice.set('Return to the same tab and session that requested this link. If that session is gone, sign in and request a new link from Account settings.');
      } else {
        this.token = link.token;this.available.set(true);this.notice.set('');
        this.expiry = setTimeout(() => this.discard('This link is no longer kept in this tab. Request a new link.'),
          Math.max(0, 10 * 60 * 1000 - (Date.now() - link.capturedAt)));
      }
    }
  }

  submit(event: Event): void {
    event.preventDefault();if (this.busy() || !this.available() || !this.token) return;
    this.error.set('');
    const owner = this.purpose() === 'EXISTING_OWNER';
    const newPassword = this.next()?.nativeElement.value ?? '';
    const confirmation = this.confirmation()?.nativeElement.value ?? '';
    this.clearPasswords();
    if (owner && (!this.session || this.auth.token() !== this.session)) { this.discard('Return to the initiating session and request a new link.');return; }
    if (!owner && (newPassword.length > 32768 || Array.from(newPassword).length < 15 || !newPassword.trim() || newPassword !== confirmation)) {
      this.error.set('Choose matching, nonblank passwords of at least 15 characters.');return;
    }
    const attempt = ++this.attempt;this.busy.set(true);
    this.request = this.http.post<void>(`${this.api}${owner ? '/account/email-verification/confirm' : '/auth/registrations/activate'}`,
      owner ? { token: this.token } : { token: this.token, newPassword }, owner ? { headers: this.auth.authHeaders() } : anonymousRequest(this.auth.browserCookie))
      .pipe(timeout(20000)).subscribe({
        next: () => {
          if (attempt !== this.attempt || this.auth.token() !== this.session) return;
          if (owner && this.auth.browserCookie) this.auth.emailVerified.set(true);
          this.discard(owner ? 'Your email is verified. Return to Account settings.'
            : this.auth.browserCookie && this.session
              // Every tab shares the browser session, and the API refuses a sign-in over it.
              ? 'The new account is activated. If this browser is still signed in to another account, sign out first. Then sign in with the password you chose.'
            : 'Your account is activated. Sign in normally with the password you chose.');
        },
        error: ({ status, error }) => {
          if (attempt !== this.attempt || this.auth.token() !== this.session) return;
          this.busy.set(false);this.clearPasswords();
          if (!owner && status === 400 && error?.code === 'INVALID_REQUEST') {
            this.error.set('Check the password requirements and enter matching passwords again.');return;
          }
          if (owner && status === 403 && this.auth.browserCookie) {
            // Refused before the proof was looked at (CSRF/Origin); the mailed link still works after a reload.
            this.discard('This request was refused before the link was used. Reload the page and open the link again.');return;
          }
          this.discard(status === 400 || status === 401 ? 'This link cannot confirm this request. It may be expired, used, replaced or bound to another session. Request a new link.'
            : owner ? 'Confirmation may have completed. Check Account settings before requesting another link. It will not be retried automatically.'
            : ACTIVATION_UNCERTAIN);
        },
      });
  }

  cancel(): void {
    this.discard(this.busy() ? 'The request may have completed. Check Account settings or try ordinary sign-in. It will not be retried automatically.' : 'Verification cancelled. Request a new link when you are ready.');
  }
  @HostListener('window:pagehide') leave(): void { this.discard(); }
  @HostListener('document:visibilitychange') conceal(): void {
    this.clearPasswords();if (document.hidden && this.busy()) this.cancel();
  }
  private clearPasswords(): void {
    for (const field of [this.next(), this.confirmation()]) if (field) field.nativeElement.value = '';
    this.visible.set(false);
  }
  private discard(message = ''): void {
    ++this.attempt;this.request?.unsubscribe();this.request = undefined;this.token = '';
    if (this.expiry) clearTimeout(this.expiry);this.expiry = undefined;
    this.available.set(false);this.busy.set(false);this.clearPasswords();this.error.set('');
    if (message) this.notice.set(message);
  }
}
