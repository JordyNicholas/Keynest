import { httpErrorMessage } from '../http-error-message';
import { HttpClient } from '@angular/common/http';
import { afterNextRender, Component, computed, DestroyRef, effect, ElementRef, inject, Injector, input, OnDestroy, signal, viewChild } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { Router, RouterLink } from '@angular/router';
import { finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { SessionFailures } from '../session-failure';
import { InlineErrorComponent } from '../inline-error.component';
import { BuiltInPolicy } from './built-in-policy';
import { confirmBuiltInPolicy, PolicyCheck, previewBuiltInPolicy } from './password-policy-checks';

@Component({
  selector: 'kn-check-password-page',
  imports: [InlineErrorComponent, MatButtonModule, RouterLink],
  templateUrl: './check-password.component.html',
  styleUrls: ['../page-shared.css', './check-password.component.css'],
})
export class CheckPasswordPageComponent implements OnDestroy {
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly http = inject(HttpClient);
  private readonly destroyRef = inject(DestroyRef);
  private readonly assessment = signal<PolicyCheck[] | null>(null);

  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);

  readonly signedIn = this.auth.signedIn;
  private readonly navigationInfo = inject(Router).currentNavigation()?.extras.info as { policyExplanation?: unknown } | undefined;
  readonly explanation = input(typeof this.navigationInfo?.policyExplanation === 'string' ? this.navigationInfo.policyExplanation : '');
  private readonly sample = viewChild<ElementRef<HTMLInputElement>>('sample');
  private readonly answer = viewChild<ElementRef<HTMLElement>>('answer');
  private readonly injector = inject(Injector);
  private answerShown = false;
  readonly policy = signal<BuiltInPolicy | null>(null);
  readonly policyError = signal('');
  readonly validating = signal(false);
  readonly validationError = signal('');
  readonly submitted = signal(false);

  readonly rules = computed(() => this.assessment() ?? this.evaluate(''));
  readonly meter = computed(() => {
    if (this.validating()) return { tone: 'partial', label: 'Checking policy…' };
    const checks = this.assessment();
    if (!checks) return { tone: 'neutral', label: 'Enter a sample password' };
    if (checks[0].met === false) return { tone: 'weak', label: 'Outside the allowed length' };
    if (checks.some(({ met }) => met === false)) return { tone: 'partial', label: 'Some rules unmet' };
    if (checks.some(({ met }) => met === null)) {
      return { tone: 'partial', label: this.submitted() ? 'Final check incomplete' : 'Ready for final check' };
    }
    return { tone: 'strong', label: 'Meets policy' };
  });

  constructor() {
    this.loadPolicy();
    // The rules load after the router has scrolled to the answer and push it down, so go to it once they are in place.
    effect(() => {
      if (this.answerShown || !this.answer() || (!this.policy() && !this.policyError())) return;
      this.answerShown = true;
      afterNextRender(() => this.showAnswer(), { injector: this.injector });
    });
  }

  /** Moves the page and the focus to a new AI explanation, unless the owner has already gone to another control. */
  private showAnswer(): void {
    const answer = this.answer()?.nativeElement;
    if (!answer || !document.activeElement?.contains(answer)) return;
    answer.scrollIntoView({ block: 'start' });
    answer.focus({ preventScroll: true });
  }

  loadPolicy(): void {
    this.policyError.set('');
    this.http.get<BuiltInPolicy>(`${this.apiBaseUrl}/tools/policy`, {
      headers: this.auth.authHeaders(),
    })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (policy) => this.policy.set(policy),
        error: ({ status }) => this.policyError.set(httpErrorMessage(status, 'load the selected password rules')),
      });
  }

  updatePreview(input: HTMLInputElement): void {
    this.submitted.set(false);
    this.validationError.set('');
    this.assessment.set(input.value ? this.evaluate(input.value) : null);
  }

  validateSample(event: Event, input: HTMLInputElement): void {
    event.preventDefault();
    const policy = this.policy();
    if (this.validating() || !policy || !input.value) return;

    const password = input.value;
    input.value = '';
    this.validationError.set('');
    this.submitted.set(true);
    const checks = previewBuiltInPolicy(password, policy.rules);
    this.assessment.set(checks);
    this.validating.set(true);
    this.http.post<{ valid: boolean; violations: string[]; policyId: string }>(
      `${this.apiBaseUrl}/tools/validate?operation=update`, { password, policyId: policy.id },
      { headers: this.auth.authHeaders() },
    ).pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.validating.set(false)))
      .subscribe({
        next: ({ valid, violations, policyId }) => {
          if (policyId === policy.id) {
            this.assessment.set(confirmBuiltInPolicy(checks, valid, violations));
          } else {
            this.validationError.set('The Manager API checked a different policy. Reload this page and try again.');
          }
        },
        error: (failure) => this.validationError.set(this.failures.stale(failure) ?? this.checkErrorMessage(failure.status)),
      });
  }

  /**
   * ADR-0033 T10: an installation can keep the check for signed-in owners (KEYNEST_PUBLIC_TOOLS=signed-in, 401 to
   * anyone else) or turn it off (404). Typing still shows the rules here, in this browser.
   */
  private checkErrorMessage(status: number): string {
    if (status === 401 && !this.signedIn()) return 'This Manager checks samples for signed-in owners only. Sign in to check one.';
    if (status === 404) return 'This Manager has the password check turned off. The rules above still show as you type.';
    return httpErrorMessage(status, 'check this sample password');
  }

  ngOnDestroy(): void {
    const sample = this.sample();
    if (sample) sample.nativeElement.value = '';
    this.assessment.set(null);
  }

  private evaluate(sample: string): PolicyCheck[] | null {
    const rules = this.policy()?.rules;
    return rules ? previewBuiltInPolicy(sample, rules) : null;
  }
}
