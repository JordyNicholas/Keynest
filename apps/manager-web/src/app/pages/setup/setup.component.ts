import { Component, DestroyRef, ElementRef, HostListener, Injector, afterNextRender, inject, signal, viewChild } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Router, RouterLink } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { from, map, Observable, Subscription, switchMap, timeout } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { API_BASE_URL } from '../../injectionTokens';
import { InlineErrorComponent } from '../inline-error.component';

interface AuthResponse { token: string; email: string }

/** First-owner setup for an empty installation (ADR-0023, #399). Submits once and never retries automatically. */
@Component({
  selector: 'kn-setup',
  imports: [RouterLink, MatButtonModule, InlineErrorComponent],
  templateUrl: './setup.component.html',
  styleUrls: ['../page-shared.css', './setup.component.css'],
})
export class SetupComponent {
  readonly auth = inject(AuthService);
  private readonly browserSessions = inject(BrowserSessionService);
  private readonly destroyRef = inject(DestroyRef);
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly router = inject(Router);
  private readonly injector = inject(Injector);
  private readonly heading = viewChild<ElementRef<HTMLElement>>('setupHeading');
  private readonly tokenField = viewChild<ElementRef<HTMLInputElement>>('setupToken');
  private readonly emailField = viewChild<ElementRef<HTMLInputElement>>('setupEmail');
  private readonly passwordField = viewChild<ElementRef<HTMLInputElement>>('setupPassword');
  private readonly confirmationField = viewChild<ElementRef<HTMLInputElement>>('setupConfirmation');
  private request?: Subscription;
  readonly state = signal<'checking' | 'open' | 'closed' | 'unreachable' | 'browser-cookie' | 'done'>('checking');
  readonly busy = signal(false);
  readonly visible = signal(false);
  readonly error = signal('');
  readonly notice = signal('');

  constructor() {
    this.check();
    this.destroyRef.onDestroy(() => this.discard());
  }

  private check(): void {
    this.request?.unsubscribe();
    this.request = this.http.get<{ open: boolean }>(`${this.api}/auth/bootstrap`).pipe(timeout(20000)).subscribe({
      next: (body) => this.state.set(body?.open === true ? 'open' : 'closed'),
      // Browser-cookie builds: /auth routes refuse any Keynest browser cookie (400 ambiguous_credentials).
      error: ({ status, error }) => this.state.set(this.refusedCookie(status, error) ? 'browser-cookie' : 'unreachable'),
    });
  }

  /** Browser-cookie builds: expire this browser's Keynest cookies, then check setup again. Never signs anyone out. */
  clearCookies(): void {
    if (this.busy()) return;
    this.busy.set(true);this.error.set('');
    void this.browserSessions.clearCookies().then(status => {
      if (this.destroyRef.destroyed) return;
      this.busy.set(false);
      if (status === 204) { this.state.set('checking');this.check();return; }
      this.error.set(status === 409
        ? 'This browser is signed in to Keynest, so this installation already has an owner. Sign out instead.'
        : 'Could not clear the sign-in cookies. Reload this page and try again.');
    });
  }

  submit(event: Event): void {
    event.preventDefault();
    if (this.busy() || this.state() !== 'open') return;
    this.error.set('');
    const token = (this.tokenField()?.nativeElement.value ?? '').trim();
    const email = (this.emailField()?.nativeElement.value ?? '').trim();
    const password = this.passwordField()?.nativeElement.value ?? '';
    const confirmation = this.confirmationField()?.nativeElement.value ?? '';
    this.clearSecrets();
    if (!/^[A-Za-z0-9_-]{43}$/.test(token)) {
      this.focusAfterRender('token');
      this.error.set('Paste the 43-character setup token from the line starting "KEYNEST SETUP TOKEN:" in the API log.');
      return;
    }
    if (!email || email.length > 320 || email.lastIndexOf('@') < 1 || email.endsWith('@') || /[\r\n\0]/.test(email)) {
      this.focusAfterRender('token');
      this.error.set('Enter a valid email address, such as name@example.com.');
      return;
    }
    if (password.length > 32768 || Array.from(password).length < 15 || !password.trim() || password !== confirmation) {
      this.focusAfterRender('token');
      this.error.set('Choose matching, nonblank passwords of at least 15 characters.');
      return;
    }
    this.busy.set(true);
    let created = false;
    this.request = this.http.post<{ code: string }>(`${this.api}/auth/bootstrap`, { token, email, password }).pipe(
      timeout(20000),
      switchMap(() => {
        created = true;
        return this.signIn(email, password);
      }),
    ).subscribe({
      next: (signedIn) => {
        this.busy.set(false);
        this.state.set('done');
        if (signedIn) { void this.router.navigateByUrl('/overview');return; }
        this.notice.set('Your owner account was created. Sign in with the email and password you chose.');
        this.focusAfterRender('heading');
      },
      error: ({ status, error }) => {
        this.busy.set(false);
        if (created) {
          this.state.set('done');
          this.notice.set('Your owner account was created. Sign in with the email and password you chose.');
          this.focusAfterRender('heading');
          return;
        }
        const code = error?.code;
        if (status === 403 && code === 'BOOTSTRAP_TOKEN_INVALID') {
          this.error.set('That setup token is not valid. Copy it again from the API log; it works only on the API process that logged it.');
        } else if (this.refusedCookie(status, error)) {
          this.state.set('browser-cookie');
        } else if (status === 400) {
          this.error.set('Check the email address and password requirements.');
        } else if (status === 410) {
          this.state.set('closed');
        } else if (status === 429) {
          this.error.set('Too many attempts. Wait a minute and try again.');
        } else if (status === 503) {
          this.error.set('Password operations are busy. Wait a moment and try again.');
        } else {
          this.state.set('done');
          this.notice.set('Setup may have completed. Try signing in before trying again. It will not be retried automatically.');
        }
        this.focusAfterRender(this.state() === 'open' ? 'token' : 'heading');
      },
    });
  }

  private refusedCookie(status: number, error: { error?: unknown } | null): boolean {
    return this.browserSessions.enabled && status === 400 && error?.error === 'ambiguous_credentials';
  }

  /** Bearer builds sign in through /auth/login; browser-cookie builds use the cookie session once, without retry. */
  private signIn(email: string, password: string): Observable<boolean> {
    if (this.browserSessions.enabled)
      return from(this.browserSessions.signIn(email, password)).pipe(map(result => result.outcome === 'signed-in'));
    return this.http.post<AuthResponse>(`${this.api}/auth/login`, { email, password }).pipe(timeout(20000), map(body => {
      this.auth.setSession(body.token, body.email);
      return true;
    }));
  }

  @HostListener('window:pagehide') leave(): void { this.clearSecrets(); }

  /** Keeps keyboard and screen-reader users in place when the submit button is disabled or removed. */
  private focusAfterRender(target: 'token' | 'heading'): void {
    afterNextRender(() => {
      const field = this.tokenField()?.nativeElement;
      (target === 'token' && field && !field.disabled ? field : this.heading()?.nativeElement)?.focus();
    }, { injector: this.injector });
  }

  private clearSecrets(): void {
    for (const field of [this.tokenField(), this.passwordField(), this.confirmationField()])
      if (field) field.nativeElement.value = '';
    this.visible.set(false);
  }

  private discard(): void {
    this.request?.unsubscribe();
    this.request = undefined;
    this.clearSecrets();
  }
}
