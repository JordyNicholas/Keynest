import { Component, DestroyRef, ElementRef, HostListener, effect, inject, signal, viewChild } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { MatButtonModule } from '@angular/material/button';
import { MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { Subscription, timeout } from 'rxjs';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { SessionFailures } from '../session-failure';
import { InlineErrorComponent } from '../inline-error.component';

@Component({
  selector: 'kn-request-verification-dialog',
  imports: [MatButtonModule, MatDialogModule, InlineErrorComponent],
  template: `<h2 mat-dialog-title>Verify your email</h2><mat-dialog-content>
    <p>We use the email already stored on your account. {{ auth.browserCookie ? 'Open the link in this browser while this session is signed in.' : 'Return to this same tab and session to open the link.' }} Your account and Vault remain available.</p>
    <kn-inline-error [(message)]="error" />
    @if (notice()) { <p role="status">{{ notice() }}</p> }
    <form id="owner-verification-form" autocomplete="off" (submit)="submit($event)" [attr.aria-busy]="busy()">
      <label for="owner-verification-password">Current Keynest password</label>
      <input #password id="owner-verification-password" [type]="visible() ? 'text' : 'password'" autocomplete="current-password"
        required maxlength="32768" [disabled]="busy()" />
      <button mat-stroked-button type="button" [disabled]="busy()" [attr.aria-pressed]="visible()" aria-controls="owner-verification-password"
        (click)="visible.set(!visible())">{{ visible() ? 'Hide password' : 'Show password' }}</button>
    </form></mat-dialog-content><mat-dialog-actions align="end">
      <button mat-stroked-button type="button" mat-dialog-close>Close</button>
      <button mat-flat-button type="submit" form="owner-verification-form" [disabled]="busy()">{{ busy() ? 'Requesting…' : 'Email verification link' }}</button>
    </mat-dialog-actions>`,
  styleUrls: ['../page-shared.css', './sign-out-devices-dialog.component.css'],
})
export class RequestVerificationDialogComponent {
  readonly dialog = inject<MatDialogRef<RequestVerificationDialogComponent>>(MatDialogRef);
  readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly session = this.auth.token();
  private readonly password = viewChild<ElementRef<HTMLInputElement>>('password');
  private request?: Subscription;
  private attempt = 0;
  readonly visible = signal(false);readonly busy = signal(false);readonly error = signal('');readonly notice = signal('');
  constructor() {
    this.dialog.beforeClosed().pipe(takeUntilDestroyed()).subscribe(() => this.cancel());
    inject(DestroyRef).onDestroy(() => this.cancel());
    effect(() => { if (this.auth.token() !== this.session) { this.cancel();this.dialog.close(); } });
  }
  submit(event: Event): void {
    event.preventDefault();if (this.busy()) return;
    const currentPassword = this.password()?.nativeElement.value ?? '';this.clear();this.error.set('');this.notice.set('');
    if (!this.session || this.auth.token() !== this.session) return;
    if (!currentPassword || currentPassword.length > 32768) { this.error.set('Enter your current Keynest password.');return; }
    const attempt = ++this.attempt;this.busy.set(true);
    this.request = this.http.post(`${this.api}/account/email-verification/request`, { currentPassword }, { headers: this.auth.authHeaders() })
      .pipe(timeout(20000)).subscribe({
        next: () => {
          if (attempt !== this.attempt || this.auth.token() !== this.session) return;
          this.busy.set(false);this.notice.set('If verification can be requested, a link will arrive. Open it ' + (this.auth.browserCookie ? 'in this browser while signed in' : 'in this same tab/session') + '. Check your inbox before explicitly resending; requests are limited.');
        },
        error: (failure) => {
          const { status, error } = failure;
          if (attempt !== this.attempt || this.auth.token() !== this.session) return;
          const stale = this.failures.stale(failure);
          if (stale) { this.busy.set(false);this.error.set(stale);return; }
          // A browser-session CSRF/Origin refusal is also a 403, but it never checked the password.
          this.busy.set(false);this.error.set(status === 403 && error?.code !== 'PASSWORD_VERIFICATION_FAILED' && this.auth.browserCookie
            ? 'This request was refused. Reload the page and try again.'
            : status === 403 ? 'The current password could not be verified.'
            : status === 401 ? 'This session is unavailable. Sign in and request a new link.'
            : status === 422 ? 'Verification is unavailable for the stored address. You can keep using your account; the address has not been changed.'
            : status === 429 ? 'Too many requests. Wait before explicitly requesting another link.'
            : status === 503 ? 'Email verification is unavailable on this instance. Your existing account and Vault remain available.'
            : 'The request may have been accepted. Check your inbox before explicitly resending. It will not be retried automatically.');
        },
      });
  }
  @HostListener('document:visibilitychange') conceal(): void { this.clear(); }
  private clear(): void { if (this.password()) this.password()!.nativeElement.value = '';this.visible.set(false); }
  private cancel(): void { ++this.attempt;this.request?.unsubscribe();this.request = undefined;this.clear();this.busy.set(false); }
}
