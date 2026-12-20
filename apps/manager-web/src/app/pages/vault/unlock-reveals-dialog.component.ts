import { Component, DestroyRef, ElementRef, HostListener, effect, inject, signal, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { InlineErrorComponent } from '../inline-error.component';

/**
 * ADR-0033 §2: after 10 reveals in five minutes, this session asks for the account password again (and the code from the
 * authenticator app when two-step sign-in is on). Closes with `true` once the server confirmed it.
 */
@Component({
  selector: 'kn-unlock-reveals-dialog',
  imports: [MatButtonModule, MatDialogModule, InlineErrorComponent],
  template: `<h2 mat-dialog-title id="unlock-reveals-title">Confirm it's you</h2><mat-dialog-content>
    <p>You revealed several passwords in a few minutes. To reveal more, enter your Keynest password again.</p>
    <kn-inline-error [(message)]="error" />
    <form id="unlock-reveals-form" (submit)="submit($event)" [attr.aria-busy]="busy()">
      <label for="unlock-reveals-password">Current Keynest password</label>
      <input #password id="unlock-reveals-password" [type]="visible() ? 'text' : 'password'" autocomplete="current-password"
        required maxlength="32768" [disabled]="busy()" />
      <button mat-stroked-button type="button" [disabled]="busy()" [attr.aria-pressed]="visible()" aria-controls="unlock-reveals-password"
        (click)="visible.set(!visible())">{{ visible() ? 'Hide password' : 'Show password' }}</button>
      <label for="unlock-reveals-code">Code from your authenticator app (only if two-step sign-in is on)</label>
      <input #code id="unlock-reveals-code" inputmode="numeric" autocomplete="one-time-code" maxlength="8" [disabled]="busy()" />
    </form></mat-dialog-content><mat-dialog-actions align="end">
      <button mat-stroked-button type="button" mat-dialog-close>Cancel</button>
      <button mat-flat-button type="submit" form="unlock-reveals-form" [disabled]="busy()">{{ busy() ? 'Checking…' : 'Continue' }}</button>
    </mat-dialog-actions>`,
  styleUrls: ['../page-shared.css', '../account/sign-out-devices-dialog.component.css'],
})
export class UnlockRevealsDialogComponent {
  readonly dialog = inject<MatDialogRef<UnlockRevealsDialogComponent, boolean>>(MatDialogRef);
  private readonly auth = inject(AuthService);
  private readonly browser = inject(BrowserSessionService);
  private readonly session = this.auth.token();
  private readonly password = viewChild<ElementRef<HTMLInputElement>>('password');
  private readonly code = viewChild<ElementRef<HTMLInputElement>>('code');
  private attempt = 0;
  readonly visible = signal(false);readonly busy = signal(false);readonly error = signal('');
  constructor() {
    this.dialog.beforeClosed().pipe(takeUntilDestroyed()).subscribe(() => this.cancel());
    inject(DestroyRef).onDestroy(() => this.cancel());
    effect(() => { if (this.auth.token() !== this.session) { this.cancel();this.dialog.close(false); } });
  }
  async submit(event: Event): Promise<void> {
    event.preventDefault();if (this.busy()) return;
    const currentPassword = this.password()?.nativeElement.value ?? '';
    const code = (this.code()?.nativeElement.value ?? '').replace(/\s+/g, '');
    this.clear();this.error.set('');
    if (!this.session || this.auth.token() !== this.session) return;
    if (!currentPassword || currentPassword.length > 32768) { this.error.set('Enter your current Keynest password.');return; }
    if (code && !/^[0-9]{6}$/.test(code)) { this.error.set('The code has six digits.');return; }
    const attempt = ++this.attempt;this.busy.set(true);
    const result = await this.browser.unlockReveals(currentPassword, code || undefined);
    if (attempt !== this.attempt || this.auth.token() !== this.session) return;
    this.busy.set(false);
    if (result.outcome === 'done') { this.dialog.close(true);return; }
    if (result.outcome === 'uncertain') { this.error.set('Keynest did not answer. Try again.');return; }
    this.error.set(result.error === 'browser_password_incorrect' ? 'The current password could not be verified.'
      : result.error === 'browser_code_incorrect' ? 'Enter the current code from your authenticator app.'
      : result.error === 'browser_password_busy' || result.status === 429 ? 'Keynest is busy. Wait a moment and try again.'
      : result.status === 400 ? 'Leave the code empty if two-step sign-in is off.'
      : result.status === 401 ? 'This session ended. Sign in again.'
      : 'This request was refused. Reload the page and try again.');
  }
  @HostListener('document:visibilitychange') conceal(): void { this.clear(); }
  private clear(): void {
    if (this.password()) this.password()!.nativeElement.value = '';
    if (this.code()) this.code()!.nativeElement.value = '';
    this.visible.set(false);
  }
  private cancel(): void { ++this.attempt;this.clear();this.busy.set(false); }
}
